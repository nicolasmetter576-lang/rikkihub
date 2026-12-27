package me.rerere.rikkihub.data.distill

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.document.book.BookMarkdown
import me.rerere.document.book.BookMarkdownSection
import me.rerere.document.book.BookSectionKind
import me.rerere.rikkihub.data.db.AppDatabase
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import kotlin.uuid.Uuid

@Serializable
enum class DistillMarkdownScope {
    @SerialName("all")
    ALL,

    @SerialName("selected")
    SELECTED,
    ;

    companion object {
        fun fromWire(value: String?): DistillMarkdownScope? = when (value?.trim()?.lowercase()) {
            null, "", "all" -> ALL
            "selected" -> SELECTED
            else -> null
        }
    }
}

/** Immutable snapshot prepared for streaming Markdown export. */
class DistillMarkdownPlan internal constructor(
    val materialId: String,
    val revision: Long,
    val title: String,
    val author: String,
    val scope: DistillMarkdownScope,
    val fileName: String,
    val mimeType: String,
    val sectionCount: Int,
    val charCount: Int,
    internal val textFile: String,
    internal val entries: List<ExportEntry>,
) {
    internal data class ExportEntry(
        val title: String,
        val level: Int,
        val kind: BookSectionKind,
        val start: Int,
        val end: Int,
    )

    fun contentDisposition(): String = DistillMarkdownService.contentDisposition(fileName)
}

sealed interface DistillMarkdownPrepareResult {
    data class Ready(val plan: DistillMarkdownPlan) : DistillMarkdownPrepareResult
    data object NotFound : DistillMarkdownPrepareResult
    data class TextUnavailable(val materialId: String, val title: String) : DistillMarkdownPrepareResult
    data class EmptySelection(val materialId: String, val title: String) : DistillMarkdownPrepareResult
}

sealed interface DistillMarkdownExportResult {
    data class Streamed(val plan: DistillMarkdownPlan) : DistillMarkdownExportResult
    data object NotFound : DistillMarkdownExportResult
    data class TextUnavailable(val materialId: String, val title: String) : DistillMarkdownExportResult
    data class EmptySelection(val materialId: String, val title: String) : DistillMarkdownExportResult
}

sealed interface DistillMarkdownFileResult {
    data class Ready(val plan: DistillMarkdownPlan, val file: File) : DistillMarkdownFileResult
    data object NotFound : DistillMarkdownFileResult
    data class TextUnavailable(val materialId: String, val title: String) : DistillMarkdownFileResult
    data class EmptySelection(val materialId: String, val title: String) : DistillMarkdownFileResult
}

/**
 * Streams imported distill materials to reversible Markdown for phone save/share and web download.
 * Reads UTF-16LE slices directly from [DistillMaterialStore] without loading the whole book into RAM.
 */
class DistillMarkdownService(
    private val database: AppDatabase,
    private val store: DistillMaterialStore,
    private val exportDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val dao: DistillDao get() = database.distillDao()

    suspend fun prepare(
        materialId: String,
        scope: DistillMarkdownScope = DistillMarkdownScope.ALL,
    ): DistillMarkdownPrepareResult = withContext(Dispatchers.IO) {
        val snapshot = database.withTransaction {
            val row = dao.getMaterial(materialId) ?: return@withTransaction null
            val sections = dao.listMaterialSections(materialId).map { it.section }
            row to sections
        } ?: return@withContext DistillMarkdownPrepareResult.NotFound

        val (row, sections) = snapshot
        val file = store.resolve(row.textFile)
            ?: return@withContext DistillMarkdownPrepareResult.TextUnavailable(row.id, row.title)

        val entries = buildEntries(sections, row.charLength, scope)
        if (entries.isEmpty() || !hasNonBlankContent(file, entries)) {
            return@withContext DistillMarkdownPrepareResult.EmptySelection(row.id, row.title)
        }

        val charCount = entries.sumOf { (it.end - it.start).coerceAtLeast(0) }
        val isPartialSelection = scope == DistillMarkdownScope.SELECTED &&
            sections.any { !it.selected && it.end > it.start }
        val plan = DistillMarkdownPlan(
            materialId = row.id,
            revision = row.revision,
            title = row.title,
            author = row.author,
            scope = scope,
            fileName = buildExportFileName(row.title, scope, isPartialSelection),
            mimeType = MIME_TYPE,
            sectionCount = entries.size,
            charCount = charCount,
            textFile = row.textFile,
            entries = entries,
        )
        DistillMarkdownPrepareResult.Ready(plan)
    }

    /**
     * Streams UTF-8 reversible Markdown for [plan] into [output] without closing [output].
     *
     * @throws FileNotFoundException if the underlying text file was removed after [prepare]
     */
    suspend fun writeTo(plan: DistillMarkdownPlan, output: OutputStream) = withContext(Dispatchers.IO) {
        val file = store.resolve(plan.textFile)
            ?: throw FileNotFoundException("Material text file unavailable: ${plan.materialId}")
        val ctx = currentCoroutineContext()
        RandomAccessFile(file, "r").use { raf ->
            val totalChars = (raf.length() / Char.SIZE_BYTES).toInt()
            val byteBuf = ByteArray(IO_CHUNK_CHARS * Char.SIZE_BYTES)
            val charBuf = CharArray(IO_CHUNK_CHARS)

            val sample = readSample(raf, totalChars, plan.entries, byteBuf, charBuf)
            val defaultNl = BookMarkdown.detectDefaultNewlines(sample)
            val markdownSections = plan.entries.map { BookMarkdownSection(it.title, it.level, it.kind) }

            val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8), WRITE_BUFFER_BYTES)
            BookMarkdown.write(
                title = plan.title,
                author = plan.author,
                sections = markdownSections,
                out = writer,
                defaultNewlines = defaultNl,
            ) { index, sink ->
                ctx.ensureActive()
                val entry = plan.entries[index]
                val safeStart = entry.start.coerceIn(0, totalChars)
                val safeEnd = entry.end.coerceIn(safeStart, totalChars)
                var pos = safeStart
                while (pos < safeEnd) {
                    ctx.ensureActive()
                    val count = minOf(IO_CHUNK_CHARS, safeEnd - pos)
                    val byteCount = count * Char.SIZE_BYTES
                    raf.seek(pos.toLong() * Char.SIZE_BYTES)
                    raf.readFully(byteBuf, 0, byteCount)
                    ByteBuffer.wrap(byteBuf, 0, byteCount)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asCharBuffer()
                        .get(charBuf, 0, count)
                    sink(CharBuffer.wrap(charBuf, 0, count))
                    pos += count
                }
            }
            writer.flush()
        }
    }

    suspend fun exportToStream(
        materialId: String,
        scope: DistillMarkdownScope = DistillMarkdownScope.ALL,
        output: OutputStream,
    ): DistillMarkdownExportResult = when (val prepared = prepare(materialId, scope)) {
        is DistillMarkdownPrepareResult.NotFound -> DistillMarkdownExportResult.NotFound
        is DistillMarkdownPrepareResult.TextUnavailable ->
            DistillMarkdownExportResult.TextUnavailable(prepared.materialId, prepared.title)
        is DistillMarkdownPrepareResult.EmptySelection ->
            DistillMarkdownExportResult.EmptySelection(prepared.materialId, prepared.title)
        is DistillMarkdownPrepareResult.Ready -> {
            writeTo(prepared.plan, output)
            DistillMarkdownExportResult.Streamed(prepared.plan)
        }
    }

    suspend fun exportToShareFile(
        materialId: String,
        scope: DistillMarkdownScope = DistillMarkdownScope.ALL,
    ): DistillMarkdownFileResult = when (val prepared = prepare(materialId, scope)) {
        is DistillMarkdownPrepareResult.NotFound -> DistillMarkdownFileResult.NotFound
        is DistillMarkdownPrepareResult.TextUnavailable ->
            DistillMarkdownFileResult.TextUnavailable(prepared.materialId, prepared.title)
        is DistillMarkdownPrepareResult.EmptySelection ->
            DistillMarkdownFileResult.EmptySelection(prepared.materialId, prepared.title)
        is DistillMarkdownPrepareResult.Ready -> {
            val file = exportToShareFile(prepared.plan)
            DistillMarkdownFileResult.Ready(prepared.plan, file)
        }
    }

    suspend fun exportToShareFile(plan: DistillMarkdownPlan): File =
        writeShareFile(plan.fileName) { writeTo(plan, it) }

    internal suspend fun writeShareFile(fileName: String, write: suspend (OutputStream) -> Unit): File = withContext(Dispatchers.IO) {
        sweepStaleEntries(STALE_EXPORT_MILLIS)
        val slotDir = File(exportDirectory, Uuid.random().toString())
        check(slotDir.isDirectory || slotDir.mkdirs()) { "Cannot create markdown export directory" }
        val target = File(slotDir, fileName)
        val temp = File(slotDir, "$fileName.part")
        var published = false
        try {
            BufferedOutputStream(FileOutputStream(temp), WRITE_BUFFER_BYTES).use { stream ->
                write(stream)
            }
            check(temp.renameTo(target)) { "Cannot finalize markdown export file" }
            published = true
            target
        } finally {
            if (!published) {
                temp.delete()
                target.delete()
                slotDir.delete()
            }
        }
    }

    suspend fun cleanUpExports(maxAgeMillis: Long = STALE_EXPORT_MILLIS) = withContext(Dispatchers.IO) {
        sweepStaleEntries(maxAgeMillis)
    }

    private fun sweepStaleEntries(maxAgeMillis: Long) {
        val cutoff = clock() - maxAgeMillis.coerceAtLeast(0L)
        exportDirectory.listFiles().orEmpty().forEach { child ->
            if (child.lastModified() < cutoff) {
                child.deleteRecursively()
            }
        }
    }

    private fun buildEntries(
        sections: List<DistillMaterialSection>,
        charLength: Int,
        scope: DistillMarkdownScope,
    ): List<DistillMarkdownPlan.ExportEntry> {
        if (sections.isEmpty()) {
            return if (scope == DistillMarkdownScope.ALL && charLength > 0) {
                listOf(
                    DistillMarkdownPlan.ExportEntry(
                        title = "",
                        level = 1,
                        kind = BookSectionKind.BODY,
                        start = 0,
                        end = charLength,
                    ),
                )
            } else {
                emptyList()
            }
        }

        val rawEntries = when (scope) {
            DistillMarkdownScope.ALL -> sections.map { section ->
                DistillMarkdownPlan.ExportEntry(
                    title = section.title,
                    level = section.level,
                    kind = if (section.supplement) BookSectionKind.SUPPLEMENT else BookSectionKind.BODY,
                    start = section.start,
                    end = section.end,
                )
            }
            DistillMarkdownScope.SELECTED -> selectWithAncestors(sections)
        }
        if (rawEntries.isEmpty()) return emptyList()
        val minLevel = rawEntries.minOf { it.level }
        if (minLevel == 1) return rawEntries
        val shift = minLevel - 1
        return rawEntries.map { it.copy(level = (it.level - shift).coerceAtLeast(1)) }
    }

    /**
     * Includes selected sections with their text, plus unselected non-empty ancestor headings
     * (without leaking their unselected body text) so volume-chapter hierarchy survives selection.
     */
    private fun selectWithAncestors(sections: List<DistillMaterialSection>): List<DistillMarkdownPlan.ExportEntry> {
        val n = sections.size
        val subtreeEnds = IntArray(n)
        val stack = ArrayList<Int>()
        for (i in n - 1 downTo 0) {
            val level = sections[i].level
            while (stack.isNotEmpty() && sections[stack.last()].level > level) {
                stack.removeAt(stack.lastIndex)
            }
            subtreeEnds[i] = (stack.lastOrNull() ?: n) - 1
            stack.add(i)
        }
        val selectedPrefix = IntArray(n + 1)
        for (i in 0 until n) {
            selectedPrefix[i + 1] = selectedPrefix[i] + if (sections[i].selected) 1 else 0
        }

        val entries = ArrayList<DistillMarkdownPlan.ExportEntry>()
        for (i in 0 until n) {
            val section = sections[i]
            val kind = if (section.supplement) BookSectionKind.SUPPLEMENT else BookSectionKind.BODY
            if (section.selected) {
                entries.add(
                    DistillMarkdownPlan.ExportEntry(
                        title = section.title,
                        level = section.level,
                        kind = kind,
                        start = section.start,
                        end = section.end,
                    ),
                )
            } else if (section.title.isNotEmpty() && subtreeEnds[i] > i) {
                val hasSelectedDescendant = selectedPrefix[subtreeEnds[i] + 1] - selectedPrefix[i + 1] > 0
                if (hasSelectedDescendant) {
                    entries.add(
                        DistillMarkdownPlan.ExportEntry(
                            title = section.title,
                            level = section.level,
                            kind = kind,
                            start = section.start,
                            end = section.start,
                        ),
                    )
                }
            }
        }
        return entries
    }

    private suspend fun hasNonBlankContent(file: File, entries: List<DistillMarkdownPlan.ExportEntry>): Boolean {
        val ctx = currentCoroutineContext()
        val byteBuf = ByteArray(SCAN_CHUNK_CHARS * Char.SIZE_BYTES)
        RandomAccessFile(file, "r").use { raf ->
            val totalChars = (raf.length() / Char.SIZE_BYTES).toInt()
            for (entry in entries) {
                val safeStart = entry.start.coerceIn(0, totalChars)
                val safeEnd = entry.end.coerceIn(safeStart, totalChars)
                var pos = safeStart
                while (pos < safeEnd) {
                    ctx.ensureActive()
                    val count = minOf(SCAN_CHUNK_CHARS, safeEnd - pos)
                    val byteCount = count * Char.SIZE_BYTES
                    raf.seek(pos.toLong() * Char.SIZE_BYTES)
                    raf.readFully(byteBuf, 0, byteCount)
                    val chars = ByteBuffer.wrap(byteBuf, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer()
                    for (i in 0 until count) {
                        if (!chars.get(i).isWhitespace()) return true
                    }
                    pos += count
                }
            }
        }
        return false
    }

    private fun readSample(
        raf: RandomAccessFile,
        totalChars: Int,
        entries: List<DistillMarkdownPlan.ExportEntry>,
        byteBuf: ByteArray,
        charBuf: CharArray,
    ): String {
        val out = StringBuilder(SAMPLE_CHARS)
        var remaining = SAMPLE_CHARS
        for (entry in entries) {
            if (remaining <= 0) break
            val safeStart = entry.start.coerceIn(0, totalChars)
            val safeEnd = entry.end.coerceIn(safeStart, totalChars)
            var pos = safeStart
            while (pos < safeEnd && remaining > 0) {
                val count = minOf(IO_CHUNK_CHARS, safeEnd - pos, remaining)
                val byteCount = count * Char.SIZE_BYTES
                raf.seek(pos.toLong() * Char.SIZE_BYTES)
                raf.readFully(byteBuf, 0, byteCount)
                ByteBuffer.wrap(byteBuf, 0, byteCount)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asCharBuffer()
                    .get(charBuf, 0, count)
                out.append(charBuf, 0, count)
                pos += count
                remaining -= count
            }
        }
        return out.toString()
    }

    companion object {
        const val MIME_TYPE: String = "text/markdown"
        const val CONTENT_TYPE_UTF8: String = "text/markdown; charset=utf-8"
        const val EXPORT_DIR_NAME: String = "distill-markdown-export"
        const val STALE_EXPORT_MILLIS: Long = 24L * 60 * 60 * 1000

        private const val IO_CHUNK_CHARS = 32 * 1024
        private const val SCAN_CHUNK_CHARS = 8 * 1024
        private const val SAMPLE_CHARS = 32 * 1024
        private const val WRITE_BUFFER_BYTES = 64 * 1024
        private const val MAX_STEM_CHARS = 80
        private const val HEX = "0123456789ABCDEF"

        private val ILLEGAL_FILENAME_CHARS = Regex("""[/\\:*?"<>|\u0000-\u001F\u007F]""")
        private val WHITESPACE = Regex("""\s+""")

        fun buildExportFileName(
            title: String,
            scope: DistillMarkdownScope,
            isPartialSelection: Boolean = scope == DistillMarkdownScope.SELECTED,
        ): String {
            var stem = title.trim()
            if (stem.endsWith(".markdown", ignoreCase = true)) {
                stem = stem.dropLast(".markdown".length)
            } else if (stem.endsWith(".md", ignoreCase = true)) {
                stem = stem.dropLast(".md".length)
            }
            stem = stem
                .replace(ILLEGAL_FILENAME_CHARS, "_")
                .replace(WHITESPACE, " ")
                .trim(' ', '.', '_')
                .take(MAX_STEM_CHARS)
                .trimEnd(' ', '.', '_')
                .ifEmpty { "book" }
            val suffix = if (scope == DistillMarkdownScope.SELECTED && isPartialSelection) "-selected" else ""
            return "$stem$suffix.md"
        }

        fun contentDisposition(fileName: String): String {
            val cleanName = if (fileName.endsWith(".md", ignoreCase = true)) fileName else "$fileName.md"
            val rawStem = cleanName.dropLast(3)
            val asciiStem = buildString(rawStem.length) {
                var lastUnderscore = false
                for (c in rawStem) {
                    if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '.') {
                        append(c)
                        lastUnderscore = false
                    } else if (!lastUnderscore) {
                        append('_')
                        lastUnderscore = true
                    }
                }
            }.trim('_', '.').ifEmpty { "book" }
            val utf8Encoded = percentEncodeRfc5987(cleanName)
            return "attachment; filename=\"$asciiStem.md\"; filename*=UTF-8''$utf8Encoded"
        }

        private fun percentEncodeRfc5987(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val out = StringBuilder(bytes.size * 3)
            for (byte in bytes) {
                val b = byte.toInt() and 0xFF
                val safe = b in 'a'.code..'z'.code ||
                    b in 'A'.code..'Z'.code ||
                    b in '0'.code..'9'.code ||
                    b == '-'.code || b == '.'.code || b == '_'.code || b == '~'.code
                if (safe) {
                    out.append(b.toChar())
                } else {
                    out.append('%')
                    out.append(HEX[b ushr 4])
                    out.append(HEX[b and 0x0F])
                }
            }
            return out.toString()
        }
    }
}
