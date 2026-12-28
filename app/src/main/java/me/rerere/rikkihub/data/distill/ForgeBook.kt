package me.rerere.rikkihub.data.distill

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.document.book.BookFormat
import me.rerere.document.book.BookIssueKind
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.document.book.BookReader
import me.rerere.document.book.BookSection
import me.rerere.document.book.BookSectionKind
import me.rerere.document.book.BookText
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.uuid.Uuid

@Serializable
internal data class ForgeBookSection(
    val title: String,
    val preview: String,
    val level: Int,
    val start: Int,
    val end: Int,
    val chars: Int,
    val supplement: Boolean,
    val selected: Boolean,
    val startPage: Int? = null,
)

@Serializable
internal data class ForgeBookIssue(
    val kind: String,
    val offset: Int,
    val detail: String = "",
    val count: Int = 1,
)

@Serializable
internal data class ForgeBook(
    val token: String,
    val title: String,
    val author: String,
    val fileName: String,
    val format: String,
    val charset: String? = null,
    val charsetChoices: List<String> = emptyList(),
    val charLength: Int,
    val sections: List<ForgeBookSection>,
    val issues: List<ForgeBookIssue> = emptyList(),
    val scanPages: Int = 0,
)

@Serializable
internal data class ForgeBookSlice(
    val start: Int,
    val end: Int,
    val total: Int,
    val text: String,
)

/**
 * Ephemeral app-cache parser for standalone book prose imports (blend / feedback).
 * Parses via [BookReader] into UTF-16LE temp files under app cacheDir only — never writes to Room,
 * never creates placeholder styles or persistent materials, and never calls any AI model.
 */
internal class ForgeBookCache(
    private val directory: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(File(context.cacheDir, CACHE_DIR_NAME))

    /**
     * Streams [input] into an ephemeral cache file, parses it with [BookReader], and stores the
     * decoded UTF-16LE text + section metadata under a random cache token.
     *
     * @throws BookReadException when the file is unsupported, encrypted, too large, damaged, or empty.
     */
    suspend fun import(
        fileName: String,
        input: InputStream,
        charset: String? = null,
    ): ForgeBook = withContext(Dispatchers.IO) {
        if (charset != null) {
            require(charset in BookReader.CHARSETS) { "Unsupported charset" }
        }
        pruneStale()
        directory.mkdirs()

        val safeName = sanitizeFileName(fileName)
        val upload = File.createTempFile("upload-", ".tmp", directory)
        val token = Uuid.random().toString()
        var committed = false
        try {
            val written = upload.outputStream().use { out ->
                copyBounded(input, out, MAX_UPLOAD_BYTES)
            }
            if (written <= 0L) throw BookReadException(BookReadFailure.EMPTY)

            val book = BookReader.read(upload, safeName, charset)
            currentCoroutineContext().ensureActive()
            ensureExtractableText(book)

            val meta = buildMeta(token, safeName, book)
            writeTextFile(textFile(token), book.text)
            if (book.charset != null) {
                moveReplace(upload, origFile(token))
            } else {
                upload.delete()
            }
            writeMetaFile(metaFile(token), meta)
            committed = true
            meta
        } finally {
            upload.delete()
            if (!committed) deleteFiles(token)
        }
    }

    /** Re-decodes a cached text/markdown/html upload with another charset without re-uploading. */
    suspend fun redecode(token: String, charset: String): ForgeBook? = withContext(Dispatchers.IO) {
        if (!isValidToken(token)) return@withContext null
        require(charset in BookReader.CHARSETS) { "Unsupported charset" }
        val existing = readMeta(token) ?: return@withContext null
        val orig = origFile(token).takeIf { it.isFile } ?: return@withContext null

        val book = BookReader.read(orig, existing.fileName, charset)
        currentCoroutineContext().ensureActive()
        ensureExtractableText(book)

        val updated = buildMeta(token, existing.fileName, book)
        writeTextFile(textFile(token), book.text)
        writeMetaFile(metaFile(token), updated)
        orig.setLastModified(clock())
        updated
    }

    suspend fun get(token: String): ForgeBook? = withContext(Dispatchers.IO) {
        if (!isValidToken(token)) return@withContext null
        readMeta(token)
    }

    /**
     * Reads one UTF-16 half-open slice `[start, end)` from the cached text file.
     * Enforces [MAX_SLICE_CHARS] per read and snaps surrogate boundaries cleanly so chunked callers
     * advancing by the returned [ForgeBookSlice.end] neither drop nor split characters.
     */
    suspend fun readSlice(token: String, start: Int, end: Int): ForgeBookSlice? = withContext(Dispatchers.IO) {
        if (!isValidToken(token)) return@withContext null
        val file = textFile(token).takeIf { it.isFile } ?: return@withContext null
        require(start >= 0 && end >= start && end - start <= MAX_SLICE_CHARS) {
            "Invalid slice range"
        }
        touchMeta(token)
        RandomAccessFile(file, "r").use { raf ->
            val total = (raf.length() / Char.SIZE_BYTES).toInt()
            val clampedStart = start.coerceIn(0, total)
            val clampedEnd = end.coerceIn(clampedStart, total)
            val actualStart = snapStartBackwardIfSplit(raf, total, clampedStart)
            val actualEnd = snapEndBackwardIfSplit(raf, total, actualStart, clampedEnd)
            val text = readUtf16Range(raf, actualStart, actualEnd)
            ForgeBookSlice(start = actualStart, end = actualEnd, total = total, text = text)
        }
    }

    /**
     * Reads one display segment `[segmentStart, segmentEnd)` across [ranges] (joined by `"\n\n"`
     * between non-adjacent ranges) so previewing large selections stays bounded in memory.
     */
    suspend fun readRangesSegment(
        token: String,
        ranges: List<DistillTextRange>,
        segmentStart: Int,
        segmentLength: Int,
    ): String? = withContext(Dispatchers.IO) {
        if (!isValidToken(token)) return@withContext null
        val file = textFile(token).takeIf { it.isFile } ?: return@withContext null
        if (ranges.isEmpty() || segmentLength <= 0) return@withContext ""
        require(segmentStart >= 0 && segmentLength <= MAX_SLICE_CHARS) { "Invalid segment" }
        touchMeta(token)
        val out = StringBuilder(minOf(segmentLength, 32_768))
        val targetEnd = segmentStart.toLong() + segmentLength.toLong()
        RandomAccessFile(file, "r").use { raf ->
            val total = (raf.length() / Char.SIZE_BYTES).toInt()
            var virtualPos = 0L
            for (index in ranges.indices) {
                currentCoroutineContext().ensureActive()
                if (index > 0) {
                    val sepStart = virtualPos
                    val sepEnd = sepStart + RANGE_SEPARATOR.length
                    val ovStart = maxOf(sepStart, segmentStart.toLong())
                    val ovEnd = minOf(sepEnd, targetEnd)
                    if (ovStart < ovEnd) {
                        out.append(RANGE_SEPARATOR, (ovStart - sepStart).toInt(), (ovEnd - sepStart).toInt())
                    }
                    virtualPos = sepEnd
                    if (virtualPos >= targetEnd) break
                }
                val range = ranges[index]
                val rStart = range.start.coerceIn(0, total)
                val rEnd = range.end.coerceIn(rStart, total)
                val rLen = (rEnd - rStart).toLong()
                val segVStart = virtualPos
                val segVEnd = segVStart + rLen
                val ovStart = maxOf(segVStart, segmentStart.toLong())
                val ovEnd = minOf(segVEnd, targetEnd)
                if (ovStart < ovEnd) {
                    val rawFrom = rStart + (ovStart - segVStart).toInt()
                    val rawTo = rStart + (ovEnd - segVStart).toInt()
                    val safeFrom = snapStartBackwardIfSplit(raf, total, rawFrom).coerceAtLeast(rStart)
                    val safeTo = snapEndBackwardIfSplit(raf, total, safeFrom, rawTo).coerceAtMost(rEnd)
                    out.append(readUtf16Range(raf, safeFrom, safeTo))
                }
                virtualPos = segVEnd
                if (virtualPos >= targetEnd) break
            }
        }
        out.toString()
    }

    /**
     * Reads EVERY selected section in full from the cache temp file (never truncating the tail)
     * and returns `ForgeSource(kind = "prose", name = ..., text = ...)`.
     */
    suspend fun buildSource(
        token: String,
        selectedIndices: Set<Int>,
        nameOverride: String? = null,
    ): ForgeSource? = withContext(Dispatchers.IO) {
        if (!isValidToken(token)) return@withContext null
        val meta = readMeta(token) ?: return@withContext null
        val file = textFile(token).takeIf { it.isFile } ?: return@withContext null

        val ranges = selectedRanges(meta.sections, selectedIndices)
        require(ranges.isNotEmpty()) { "No sections selected" }

        val totalChars = virtualLength(ranges)
        val out = StringBuilder(totalChars.coerceAtMost(Int.MAX_VALUE / 4))
        RandomAccessFile(file, "r").use { raf ->
            val total = (raf.length() / Char.SIZE_BYTES).toInt()
            for (index in ranges.indices) {
                if (index > 0) out.append(RANGE_SEPARATOR)
                val range = ranges[index]
                val rStart = range.start.coerceIn(0, total)
                val rEnd = range.end.coerceIn(rStart, total)
                var cursor = rStart
                while (cursor < rEnd) {
                    currentCoroutineContext().ensureActive()
                    val chunkEnd = minOf(cursor + IO_CHARS, rEnd)
                    out.append(readUtf16Range(raf, cursor, chunkEnd))
                    cursor = chunkEnd
                }
            }
        }
        val text = out.toString()
        if (text.isBlank()) throw BookReadException(BookReadFailure.EMPTY)

        val cleanName = nameOverride?.trim()?.ifEmpty { null }
            ?: meta.title.trim().ifEmpty { meta.fileName }
        ForgeSource(
            kind = "prose",
            name = cleanName,
            text = text,
        )
    }

    fun delete(token: String) {
        if (!isValidToken(token)) return
        deleteFiles(token)
    }

    private fun ensureExtractableText(book: BookText) {
        if (book.text.isBlank()) {
            if (book.format == BookFormat.PDF && book.pages.any { it.needsOcr }) {
                throw BookReadException(BookReadFailure.EMPTY, detail = DETAIL_PDF_SCAN_ONLY)
            }
            throw BookReadException(BookReadFailure.EMPTY)
        }
    }

    private fun buildMeta(token: String, fileName: String, book: BookText): ForgeBook {
        val sections = book.sections.map { section -> toForgeSection(book, section) }
        val issues = book.issues.map { issue ->
            ForgeBookIssue(
                kind = when (issue.kind) {
                    BookIssueKind.MISSING_FILE -> "missing_file"
                    BookIssueKind.UNREADABLE -> "unreadable"
                    BookIssueKind.EMPTY_SECTION -> "empty_section"
                    BookIssueKind.GARBLED -> "garbled"
                },
                offset = issue.offset,
                detail = issue.detail,
                count = issue.count,
            )
        }
        return ForgeBook(
            token = token,
            title = book.title,
            author = book.author,
            fileName = fileName,
            format = book.format.name.lowercase(),
            charset = if (book.format == BookFormat.PDF) null else book.charset,
            charsetChoices = if (book.charset != null && book.format != BookFormat.PDF) BookReader.CHARSETS else emptyList(),
            charLength = book.text.length,
            sections = sections,
            issues = issues,
            scanPages = if (book.format == BookFormat.PDF) book.pages.count { it.needsOcr } else 0,
        )
    }

    private fun toForgeSection(book: BookText, section: BookSection): ForgeBookSection {
        val supplement = section.kind == BookSectionKind.SUPPLEMENT
        val slice = book.text.substring(section.start, section.end)
        val body = slice.trimStart().removePrefix(section.title).trimStart()
        val firstLine = body.substringBefore('\n')
        val previewEnd = DistillEditing.snapSurrogateOffset(firstLine, minOf(firstLine.length, PREVIEW_CHARS))
        return ForgeBookSection(
            title = section.title,
            preview = firstLine.substring(0, previewEnd),
            level = section.level,
            start = section.start,
            end = section.end,
            chars = (section.end - section.start).coerceAtLeast(0),
            supplement = supplement,
            selected = !supplement,
            startPage = section.startPage?.takeIf { it > 0 },
        )
    }

    private fun readMeta(token: String): ForgeBook? {
        val file = metaFile(token).takeIf { it.isFile } ?: return null
        if (!textFile(token).isFile) return null
        return runCatching { JsonInstant.decodeFromString<ForgeBook>(file.readText()) }.getOrNull()
    }

    private fun touchMeta(token: String) {
        metaFile(token).takeIf { it.isFile }?.setLastModified(clock())
    }

    private fun writeMetaFile(target: File, meta: ForgeBook) {
        val tmp = File(directory, "${target.name}.tmp")
        try {
            tmp.writeText(JsonInstant.encodeToString(meta))
            moveReplace(tmp, target)
        } finally {
            tmp.delete()
        }
    }

    private fun writeTextFile(target: File, text: String) {
        val tmp = File(directory, "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { output ->
                val buffer = ByteBuffer.allocate(IO_CHARS * Char.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                var offset = 0
                while (offset < text.length) {
                    val end = minOf(offset + IO_CHARS, text.length)
                    buffer.clear()
                    buffer.asCharBuffer().put(text, offset, end)
                    output.write(buffer.array(), 0, (end - offset) * Char.SIZE_BYTES)
                    offset = end
                }
            }
            moveReplace(tmp, target)
        } finally {
            tmp.delete()
        }
    }

    private fun moveReplace(source: File, target: File) {
        if (source.renameTo(target)) return
        if (target.exists()) target.delete()
        if (source.renameTo(target)) return
        source.inputStream().use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        source.delete()
    }

    private fun readUtf16Range(raf: RandomAccessFile, start: Int, end: Int): String {
        val count = end - start
        if (count <= 0) return ""
        val bytes = ByteArray(count * Char.SIZE_BYTES)
        raf.seek(start.toLong() * Char.SIZE_BYTES)
        raf.readFully(bytes)
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer().toString()
    }

    private fun snapStartBackwardIfSplit(raf: RandomAccessFile, total: Int, offset: Int): Int {
        if (offset <= 0 || offset >= total) return offset
        return if (isSurrogateSplit(raf, offset)) offset - 1 else offset
    }

    private fun snapEndBackwardIfSplit(raf: RandomAccessFile, total: Int, start: Int, end: Int): Int {
        if (end <= start + 1 || end >= total) return end
        return if (isSurrogateSplit(raf, end)) end - 1 else end
    }

    private fun isSurrogateSplit(raf: RandomAccessFile, offset: Int): Boolean {
        val bytes = ByteArray(2 * Char.SIZE_BYTES)
        raf.seek((offset - 1).toLong() * Char.SIZE_BYTES)
        raf.readFully(bytes)
        val chars = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asCharBuffer()
        return chars.get(0).isHighSurrogate() && chars.get(1).isLowSurrogate()
    }

    private suspend fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return total
            total += count
            if (total > maxBytes) {
                throw BookReadException(BookReadFailure.TOO_LARGE, detail = "upload_too_large")
            }
            output.write(buffer, 0, count)
        }
    }

    private fun pruneStale() {
        val files = directory.listFiles() ?: return
        val cutoff = clock() - STALE_MILLIS
        val metaByToken = ArrayList<Pair<String, Long>>()
        for (file in files) {
            val name = file.name
            if (name.endsWith(".tmp") && file.lastModified() < cutoff) {
                file.delete()
                continue
            }
            if (name.endsWith(".json")) {
                val token = name.removeSuffix(".json")
                val mtime = file.lastModified()
                if (!isValidToken(token) || mtime < cutoff) {
                    deleteFiles(token)
                    if (file.exists()) file.delete()
                } else {
                    metaByToken.add(token to mtime)
                }
            }
        }
        if (metaByToken.size >= MAX_CACHED_BOOKS) {
            metaByToken.sortBy { it.second }
            val excess = metaByToken.size - (MAX_CACHED_BOOKS - 1)
            for (i in 0 until excess) {
                deleteFiles(metaByToken[i].first)
            }
            metaByToken.subList(0, excess).clear()
        }
        // Clean orphan .text/.orig files whose .json was removed.
        val activeTokens = metaByToken.mapTo(HashSet()) { it.first }
        for (file in directory.listFiles().orEmpty()) {
            val name = file.name
            val token = when {
                name.endsWith(".text") -> name.removeSuffix(".text")
                name.endsWith(".orig") -> name.removeSuffix(".orig")
                else -> null
            }
            if (token != null && token !in activeTokens && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private fun deleteFiles(token: String) {
        metaFile(token).delete()
        textFile(token).delete()
        origFile(token).delete()
    }

    private fun metaFile(token: String): File = File(directory, "$token.json")
    private fun textFile(token: String): File = File(directory, "$token.text")
    private fun origFile(token: String): File = File(directory, "$token.orig")

    companion object {
        const val CACHE_DIR_NAME = "forge-book"
        const val MAX_SLICE_CHARS = 200_000
        const val DETAIL_PDF_SCAN_ONLY = "pdf_scan_only"
        const val RANGE_SEPARATOR = "\n\n"

        // Matches PdfBook's 256 MiB ceiling (the highest format limit supported by BookReader).
        private const val MAX_UPLOAD_BYTES = 256L * 1024 * 1024
        private const val IO_CHARS = 65_536
        private const val PREVIEW_CHARS = 40
        private const val STALE_MILLIS = 60L * 60 * 1000
        private const val MAX_CACHED_BOOKS = 8
        private val TOKEN_REGEX = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

        fun isValidToken(token: String): Boolean = TOKEN_REGEX.matches(token)

        fun sanitizeFileName(raw: String): String = raw
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .ifBlank { "book" }

        /** Merges neighbouring selected sections so original spacing between adjacent chapters survives. */
        fun selectedRanges(
            sections: List<ForgeBookSection>,
            selectedIndices: Set<Int>,
        ): List<DistillTextRange> {
            val ranges = ArrayList<DistillTextRange>()
            for (index in sections.indices) {
                if (index !in selectedIndices) continue
                val section = sections[index]
                if (section.end <= section.start) continue
                val last = ranges.lastOrNull()
                if (last != null && last.end == section.start) {
                    ranges[ranges.lastIndex] = DistillTextRange(last.start, section.end)
                } else {
                    ranges.add(DistillTextRange(section.start, section.end))
                }
            }
            return ranges
        }

        fun virtualLength(ranges: List<DistillTextRange>): Int {
            if (ranges.isEmpty()) return 0
            var total = 0L
            for (index in ranges.indices) {
                if (index > 0) total += RANGE_SEPARATOR.length
                total += (ranges[index].end - ranges[index].start).coerceAtLeast(0)
            }
            return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
