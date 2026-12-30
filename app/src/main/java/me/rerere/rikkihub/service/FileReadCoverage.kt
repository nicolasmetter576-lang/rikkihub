package me.rerere.rikkihub.service

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.WorkspaceTextWindow
import me.rerere.rikkihub.utils.JsonInstant
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
internal data class ResultRange(val start: Long, val endExclusive: Long)

@Serializable
internal data class ResultCoverage(
    val version: String,
    val complete: Boolean,
    val lines: List<ResultRange>,
    val partial: List<ResultRange>,
    val gaps: List<ResultRange>,
    val bytes: Long,
    val total: Long?,
    val nextOffset: Long?,
    val unit: String,
)

internal object FileReadCoverage {
    private val header = Regex("""Showing lines (\d+)-(\d+) of (\d+)""")
    private val window = Regex(
        """Partial read \(lines (\d+)-(\d+) of (\d+)\)\. Showing bytes (\d+)-(\d+) of (\d+) in this line range""" +
            """(?:, truncated at the \d+-byte limit\. To read the rest of this line range, call this tool again with the same StartLine and EndLine and ByteOffset=(\d+))?\.""",
    )
    private const val endNote = "\n(no newline at end of file)"
    private const val stride = 256

    data class Page(
        val first: Int, val last: Int, val lines: Int, val start: Long, val end: Long?,
        val size: Long?, val next: Long?, val body: String,
    ) {
        val wholeLines = end == null && body.count { it == '\n' }.let { separators ->
            separators == last - first || separators == last - first + 1 && body.endsWith(endNote)
        }
    }

    fun page(args: JsonObject, result: String): Page? {
        val title = result.substringBefore('\n')
        val match = window.matchEntire(title) ?: header.matchEntire(title) ?: return null
        val fields = match.groupValues
        val first = fields[1].toIntOrNull() ?: return null
        val last = fields[2].toIntOrNull() ?: return null
        val lines = fields[3].toIntOrNull() ?: return null
        if (first < 1 || last !in first..lines || title.length == result.length) return null
        if ("StartLine" in args && (args["StartLine"] as? JsonPrimitive)?.intOrNull != first) return null
        if ("EndLine" in args && (args["EndLine"] as? JsonPrimitive)?.intOrNull?.coerceAtMost(lines) != last) return null
        val partial = fields.size > 4
        val start = if (partial) fields[4].toLongOrNull() ?: return null else 0L
        val end = if (partial) fields[5].toLongOrNull() ?: return null else null
        val size = if (partial) fields[6].toLongOrNull() ?: return null else null
        if (("ByteOffset" in args || start != 0L) && (args["ByteOffset"] as? JsonPrimitive)?.longOrNull != start) return null
        if (end != null && size != null && (end <= start || end > size)) return null
        val next = fields.getOrNull(7)?.toLongOrNull()
        if (next != null && (next != end || next == size)) return null
        return Page(first, last, lines, start, end, size, next, result.substring(title.length + 1))
    }

    /** raw excludes omitted formatting. covered includes only separators proved by the source. */
    data class Slice(
        val start: Long, val end: Long, val rawStart: Long, val rawEnd: Long,
        val first: Int, val last: Int, val head: Boolean, val tail: Boolean, val total: Long,
    ) {
        fun receipt(id: Uuid, version: String, next: Long?, unit: String = "utf8") = buildJsonObject {
            put("v", 1)
            put("receiptId", id.toString())
            put("kind", "read")
            put("version", version)
            put("verified", true)
            put("unit", unit)
            if (next != null) put("nextOffset", next)
            put("complete", start == 0L && end == total)
            put("bytes", rawEnd - rawStart)
            put("span", buildJsonObject {
                put("start", start)
                put("end", end)
                put("rawStart", rawStart)
                put("rawEnd", rawEnd)
                put("first", first)
                put("last", last)
                put("head", head)
                put("tail", tail)
                put("total", total)
            })
            val a = if (head) first else first + 1
            val b = if (tail) last else last - 1
            if (a in 1..b) {
                put("firstLine", a)
                put("lastLine", b)
            }
        }
    }

    fun reported(id: Uuid, page: Page?) = buildJsonObject {
        put("v", 1)
        put("receiptId", id.toString())
        put("kind", "read")
        put("verified", false)
        put("unit", "utf8")
        if (page != null) {
            page.next?.let { put("nextOffset", it) }
            if (page.wholeLines && page.body.isNotEmpty()) {
                put("firstLine", page.first)
                put("lastLine", page.last)
            }
        }
    }

    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

    private fun JsonObject.slice(): Slice? {
        val s = obj("span") ?: return null
        val start = s.number("start") ?: return null
        val end = s.number("end") ?: return null
        val rawStart = s.number("rawStart") ?: return null
        val rawEnd = s.number("rawEnd") ?: return null
        val first = (s["first"] as? JsonPrimitive)?.intOrNull ?: return null
        val last = (s["last"] as? JsonPrimitive)?.intOrNull ?: return null
        val total = s.number("total") ?: return null
        if (start !in 0L..rawStart || rawStart > rawEnd || rawEnd > end || end > total ||
            first < 0 || last < first || total > 0 && first == 0
        ) return null
        return Slice(start, end, rawStart, rawEnd, first, last, s["head"] == JsonPrimitive(true), s["tail"] == JsonPrimitive(true), total)
    }

    private fun union(ranges: List<ResultRange>): List<ResultRange> {
        val result = mutableListOf<ResultRange>()
        for (item in ranges.sortedBy { it.start }) {
            if (item.endExclusive <= item.start) continue
            val last = result.lastOrNull()
            if (last == null || last.endExclusive < item.start) result += item
            else if (item.endExclusive > last.endExclusive) result[result.lastIndex] = last.copy(endExclusive = item.endExclusive)
        }
        return result
    }

    fun merge(current: JsonObject, selected: List<JsonObject>): ResultCoverage? {
        val version = current.str("version") ?: return null
        val slices = selected.filter { it.str("version") == version && it.str("kind") == "read" }
            .mapNotNull { it.slice() }.sortedBy { it.start }
        val total = slices.firstOrNull()?.total ?: current.number("total") ?: return null
        if (slices.any { it.total != total }) return null
        val spans = mutableListOf<Slice>()
        for (s in slices) {
            val prev = spans.lastOrNull()
            if (prev == null || prev.end < s.start) spans += s
            else if (prev.end < s.end || prev.end == s.end && s.tail) {
                spans[spans.lastIndex] = prev.copy(end = s.end, last = s.last, tail = s.tail)
            }
        }
        val lines = mutableListOf<ResultRange>()
        val partial = mutableSetOf<Long>()
        val gaps = mutableListOf<ResultRange>()
        var cursor = 0L
        for (s in spans) {
            if (cursor < s.start) gaps += ResultRange(cursor, s.start)
            cursor = s.end
            if (s.first == 0) continue
            if (!s.head) partial += s.first.toLong()
            if (!s.tail) partial += s.last.toLong()
            val first = s.first.toLong() + if (s.head) 0 else 1
            val last = s.last.toLong() + if (s.tail) 1 else 0
            if (first < last) lines += ResultRange(first, last)
        }
        if (cursor < total) gaps += ResultRange(cursor, total)
        val raw = union(slices.map { ResultRange(it.rawStart, it.rawEnd) })
        val complete = slices.isNotEmpty() && gaps.isEmpty() && partial.isEmpty()
        val end = current.slice()?.end
        val next = current.number("nextOffset")?.takeIf { !complete && gaps.any { it.start == end } }
        return ResultCoverage(
            version, complete, union(lines),
            union(partial.map { ResultRange(it, it + 1) }), gaps, raw.sumOf { it.endExclusive - it.start },
            total, next, current.str("unit") ?: "utf8",
        )
    }

    /** A single sequential pass builds a sparse index. Page offsets are local to the selected, formatted lines. */
    class Source(private val bytes: ByteArray) {
        val sha256 by lazy(LazyThreadSafetyMode.NONE) { MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() }
        private val bom = if (bytes.size >= 3 && bytes[0] == 0xef.toByte() && bytes[1] == 0xbb.toByte() &&
            bytes[2] == 0xbf.toByte()) 3 else 0
        private val offsets = arrayListOf(bom)
        private val lf = 10.toByte()
        private val lines: Int

        init {
            var count = 0
            for (i in bom until bytes.size) if (bytes[i] == lf) {
                count++
                if (count % stride == 0) offsets += i + 1
            }
            lines = count + if (bytes.lastOrNull() == lf) 0 else 1
        }

        private fun start(line: Int): Int {
            if (line > lines) return bytes.size
            val block = (line - 1) / stride
            var pos = offsets[block]
            var remaining = (line - 1) % stride
            while (remaining > 0) if (bytes[pos++] == lf) remaining--
            return pos
        }

        fun match(page: Page): Slice? {
            if (page.lines != lines) return null
            val begin = start(page.first)
            val after = start(page.last + 1)
            val lastEnd = if (after > begin && bytes[after - 1] == lf) after - 1 else after
            val plainLength = (lastEnd - begin).toLong()
            var numberedLength = plainLength
            var n = page.first.toLong()
            while (n <= page.last) {
                val digits = n.toString().length
                var limit = 10L
                repeat(digits - 1) { limit *= 10 }
                limit = minOf(page.last + 1L, limit)
                numberedLength += (digits + 2) * (limit - n)
                n = limit
            }
            val body = page.body.toByteArray()
            val withoutNote = if (after == bytes.size && lastEnd == after && page.body.endsWith(endNote)) {
                body.size - endNote.length
            } else null

            fun compare(numbered: Boolean, length: Long): Slice? {
                if (page.size != null && page.size != length) return null
                val until = page.end ?: length
                val count = until - page.start
                var adjustment = 0
                var wire = 0L
                var from = -1
                var to = -1
                var first = 0
                var last = 0
                var head = false
                var tail = false
                var pos = begin
                for (line in page.first..page.last) {
                    if (wire >= until && length > 0 && !(wire == length && pos == lastEnd)) break
                    val prefix = if (numbered) "$line: ".toByteArray() else null
                    if (prefix != null) {
                        for (byte in prefix) {
                            if (wire >= page.start && wire < until &&
                                byte != body.getOrNull((wire - page.start + adjustment).toInt())
                            ) return null
                            wire++
                        }
                    }
                    var end = if (line == page.last) lastEnd else pos
                    while (end < lastEnd && bytes[end] != lf) end++
                    val stop = if (line == page.last) end else end + 1
                    var a = pos + (page.start - wire).coerceIn(0, (stop - pos).toLong()).toInt()
                    val b = pos + (until - wire).coerceIn(0, (stop - pos).toLong()).toInt()
                    // A page may start inside one UTF-8 character. Only that incomplete code point is lost.
                    if (a < b && wire + a - pos == page.start && bytes[a].toInt() and 0xc0 == 0x80) {
                        val broken = a
                        while (a < b && bytes[a].toInt() and 0xc0 == 0x80) a++
                        if (a - broken !in 1..3 || !page.body.startsWith('\uFFFD')) return null
                        adjustment = 3 - (a - broken)
                    }
                    val emptyLine = end == pos && wire in page.start..until &&
                        (line == page.last && until == length || b > a)
                    if (b > a || emptyLine) {
                        val index = (wire + a - pos - page.start + adjustment).toInt()
                        if (index < 0 || b - a > body.size - index) return null
                        for (i in a until b) if (bytes[i] != body[index + i - a]) return null
                        if (from < 0) {
                            from = a
                            first = line
                            head = a == pos
                        }
                        to = b
                        last = line
                        tail = b >= end
                    }
                    wire += stop - pos
                    pos = stop
                }
                if (from < 0 || count + adjustment != body.size.toLong() &&
                    (until != length || count + adjustment != withoutNote?.toLong())
                ) return null
                val restoredStart = if (from == bom && page.first == 1) 0 else from
                val restoredEnd = if (until == length && to == lastEnd) after else to
                return Slice(restoredStart.toLong(), restoredEnd.toLong(), from.toLong(), to.toLong(),
                    if (bytes.isEmpty()) 0 else first, if (bytes.isEmpty()) 0 else last, head, tail, bytes.size.toLong())
            }
            val plain = compare(false, plainLength)
            val numbered = compare(true, numberedLength)
            return if (plain != null && numbered != null && plain != numbered) null else plain ?: numbered
        }
    }

    fun mightCover(pages: Collection<Page>): Boolean {
        val count = pages.firstOrNull()?.lines ?: return false
        val complete = pages.groupBy { Triple(it.first, it.last, it.size) }.mapNotNull { (key, group) ->
            val (first, last, length) = key
            val whole = if (length == null) group.any { it.wholeLines }
                else union(group.map { ResultRange(it.start, checkNotNull(it.end)) }) == listOf(ResultRange(0L, length))
            if (whole) ResultRange(first.toLong(), last + 1L) else null
        }
        return union(complete) == listOf(ResultRange(1, count + 1L))
    }

    suspend fun identity(
        repository: WorkspaceRepository, workspace: WorkspaceEntity, path: String, scope: String?, chat: String?,
    ): String? {
        val target: Any? = try {
            when {
                workspace.isSsh -> repository.remoteSubagentTarget(workspace.id)
                workspace.isSandbox -> repository.sandboxIdentityFingerprint(workspace.id)
                else -> repository.approvalFile(workspace, path, scope)?.canonicalFile?.let(::stamp)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return null
        return listOf(workspace.id, workspace.createdAt, workspace.root, workspace.backendKind.dbCode, workspace.linuxRuntimeId,
            scope, path, target, chat,
            repository.runtimeGate.currentToolEpoch(workspace.id, BuiltinToolIds.WORKSPACE_READ_FILE),
        ).joinToString("\u0000")
    }

    /** The repository already visits the whole stream. Track the requested boundary before the JSON page is clipped. */
    class TextRead(private val offset: Int) {
        private val decoded = MessageDigest.getInstance("SHA-256")
        private var pending: Char? = null
        private var chars = 0
        private var bytes = 0L
        private var line = 1
        private var atStart = true
        private var first = 1
        private var head = true
        private var start = 0L

        fun observe(buffer: CharArray, count: Int) {
            val carry = pending
            val limit = if (count > 0 && buffer[count - 1].isHighSurrogate()) count - 1 else count
            pending = if (limit == count) null else buffer[limit]
            val chunk = if (carry == null) String(buffer, 0, limit) else carry + String(buffer, 0, limit)
            val raw = chunk.toByteArray()
            decoded.update(raw)
            if (offset in chars until chars + chunk.length) {
                val point = offset - chars
                val aligned = if (chunk[point].isLowSurrogate()) point - 1 else point
                start = bytes + chunk.encodeToByteArray(0, aligned).size
                head = if (aligned == 0) atStart else chunk[aligned - 1] == '\n'
                first = line
                for (i in 0 until aligned) if (chunk[i] == '\n') first++
            }
            chars += chunk.length
            bytes += raw.size
            line += chunk.count { it == '\n' }
            if (chunk.isNotEmpty()) atStart = chunk.last() == '\n'
        }

        fun receipt(json: String, window: WorkspaceTextWindow, identity: String, digest: String): JsonObject? {
            if (pending != null || decoded.digest().toHexString() != digest) return null
            val returned = JsonInstant.parseToJsonElement(json).jsonObject
            val text = returned.str("text") ?: return null
            if (text.isEmpty() && bytes != 0L) return null
            val end = start + text.toByteArray().size
            val limit = (returned.number("offset")?.toInt() ?: 0) - window.startOffset + text.length
            val tail = end == bytes || text.endsWith('\n') || window.text.getOrNull(limit) == '\n'
            val last = first + text.count { it == '\n' } - if (text.endsWith('\n')) 1 else 0
            val slice = Slice(start, end, start, end, if (bytes == 0L) 0 else first, if (bytes == 0L) 0 else last,
                head, tail, bytes)
            return slice.receipt(Uuid.random(), CliPrompts.hash("$identity/$digest"), returned.number("nextOffset"), "utf16")
        }
    }

    fun readSource(file: File, length: Long): Source? {
        if (length !in 0L..Int.MAX_VALUE.toLong() || file.length() != length) return null
        return DataInputStream(Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)).use { input ->
            val bytes = ByteArray(length.toInt())
            input.readFully(bytes)
            if (input.read() == -1) Source(bytes) else null
        }
    }

    class Document(private val file: File, private val length: Long, private val sha256: String) {
        private var source: Source? = null
        private var identity: String? = null
        private var ranges = emptyList<ResultRange>()
        @Volatile var receivedBytes = 0L
            private set

        @Synchronized
        fun snapshot(): Pair<Long, List<Pair<Long, Long>>> = receivedBytes to ranges.map { it.start to it.endExclusive }

        @Synchronized
        fun observe(args: JsonObject, result: String) {
            val page = page(args, result) ?: return
            val now = stamp(file) ?: return
            if (identity != now) {
                val verified = readSource(file, length) ?: return
                if (verified.sha256 != sha256 || stamp(file) != now) return
                source = verified
                identity = now
            }
            val slice = source?.match(page) ?: return
            if (stamp(file) != now) return
            ranges = union(ranges + ResultRange(slice.start, slice.end))
            receivedBytes = ranges.sumOf { it.endExclusive - it.start }
        }
    }

    fun stamp(file: File): String? {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile) return null
        val changed = runCatching { Files.getAttribute(file.toPath(), "unix:ctime", LinkOption.NOFOLLOW_LINKS) }.getOrNull()
        return CliPrompts.hash(listOf(file.absolutePath, attrs.fileKey(), attrs.size(), attrs.creationTime(),
            attrs.lastModifiedTime(), changed).joinToString("\u0000"))
    }
}
