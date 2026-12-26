package me.rerere.document.book

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

enum class BookFormat { EPUB, TEXT, MARKDOWN, HTML, DOCX }

/** [SUPPLEMENT] marks covers, copyright pages, contents pages and the like, never prefaces or side stories. */
enum class BookSectionKind { BODY, SUPPLEMENT }

enum class BookIssueKind { MISSING_FILE, UNREADABLE, EMPTY_SECTION, GARBLED }

enum class BookReadFailure { UNSUPPORTED, ENCRYPTED, TOO_LARGE, DAMAGED, EMPTY }

class BookReadException(val failure: BookReadFailure, cause: Throwable? = null) :
    Exception("Cannot read book: $failure", cause)

/**
 * One contents entry. Sections are contiguous, ordered and cover the whole text, so a volume holds
 * only the text before its first chapter and its chapters follow it with a deeper [level].
 */
data class BookSection(
    val title: String,
    val level: Int,
    val start: Int,
    val end: Int,
    val kind: BookSectionKind = BookSectionKind.BODY,
)

data class BookIssue(
    val kind: BookIssueKind,
    val offset: Int,
    val detail: String = "",
    val count: Int = 1,
)

/** Plain novel text plus its structure. Offsets are UTF-16, half-open. */
data class BookText(
    val format: BookFormat,
    val title: String,
    val author: String,
    val text: String,
    val sections: List<BookSection>,
    val issues: List<BookIssue>,
    /** Set only for formats whose encoding can be guessed wrong and chosen again. */
    val charset: String? = null,
)

object BookReader {
    /** Encodings offered for manual correction. */
    val CHARSETS: List<String> = listOf("UTF-8", "GB18030", "Big5", "UTF-16LE", "UTF-16BE")

    private const val MAX_TEXT_FILE_BYTES = 64L * 1024 * 1024

    /** [fileName] is the name the user sees; [file] may be a temporary copy. */
    fun read(file: File, fileName: String, charset: String? = null): BookText {
        val book = try {
            when (val format = detectFormat(file, fileName)) {
                BookFormat.EPUB -> ZipFile(file).use { EpubBook(BookArchive(it)).read() }
                BookFormat.DOCX -> ZipFile(file).use { readDocx(BookArchive(it)) }
                else -> {
                    if (file.length() > MAX_TEXT_FILE_BYTES) throw BookReadException(BookReadFailure.TOO_LARGE)
                    readPlain(file.readBytes(), format, charset)
                }
            }
        } catch (error: ZipException) {
            throw BookReadException(BookReadFailure.DAMAGED, error)
        }
        if (book.text.isBlank()) throw BookReadException(BookReadFailure.EMPTY)
        return if (book.title.isNotBlank()) book else book.copy(title = titleFromFileName(fileName))
    }

    private fun detectFormat(file: File, fileName: String): BookFormat {
        val head = file.inputStream().use { it.readUpTo(1024) }
        if (head.isEmpty()) throw BookReadException(BookReadFailure.EMPTY)
        if (head.startsWith(0x50, 0x4B, 0x03, 0x04)) {
            return ZipFile(file).use { zip ->
                when {
                    zip.getEntry("META-INF/container.xml") != null -> BookFormat.EPUB
                    zip.getEntry("word/document.xml") != null -> BookFormat.DOCX
                    else -> throw BookReadException(BookReadFailure.UNSUPPORTED)
                }
            }
        }
        val extension = fileName.substringAfterLast('.', "").lowercase()
        if (extension == "epub" || extension == "docx") throw BookReadException(BookReadFailure.DAMAGED)
        if (head.startsWith(0xD0, 0xCF, 0x11, 0xE0) || head.startsWith(0x25, 0x50, 0x44, 0x46) ||
            TextDecoding.looksBinary(head)
        ) {
            throw BookReadException(BookReadFailure.UNSUPPORTED)
        }
        return when (extension) {
            "md", "markdown" -> BookFormat.MARKDOWN
            "html", "htm", "xhtml" -> BookFormat.HTML
            else -> {
                val opening = String(head, Charsets.ISO_8859_1).trimStart('\u00EF', '\u00BB', '\u00BF', ' ', '\r', '\n')
                val isHtml = opening.startsWith("<!doctype html", ignoreCase = true) ||
                    opening.startsWith("<html", ignoreCase = true)
                if (isHtml) BookFormat.HTML else BookFormat.TEXT
            }
        }
    }

    private fun readPlain(bytes: ByteArray, format: BookFormat, requested: String?): BookText {
        val charset = when {
            requested != null -> Charset.forName(requested)
            format == BookFormat.HTML -> TextDecoding.declared(bytes) ?: TextDecoding.detect(bytes)
            else -> TextDecoding.detect(bytes)
        }
        val decoded = TextDecoding.decode(bytes, charset)
        if (format == BookFormat.HTML) return readHtml(decoded, charset.name())
        val marks = if (format == BookFormat.MARKDOWN) markdownMarks(decoded) else emptyList()
        return finishBook(
            format = format,
            text = decoded,
            marks = marks.takeIf { it.size >= 2 } ?: chapterMarks(decoded),
            charset = charset.name(),
        )
    }

    private fun readHtml(html: String, charset: String): BookText {
        val document = parseMarkup(html, xhtml = false)
        val out = StringBuilder()
        val flow = FlowText(out)
        flow.append(document.body())
        val headings = flow.headings.filter { it.level <= 3 }
        val text = out.toString()
        return finishBook(
            format = BookFormat.HTML,
            text = text,
            marks = headings.takeIf { it.size >= 2 } ?: chapterMarks(text),
            title = cleanTitle(document.title()),
            charset = charset,
        )
    }

    private fun titleFromFileName(fileName: String): String {
        val stem = fileName.substringAfterLast('/').substringBeforeLast('.')
        return Regex("《(.+?)》").find(stem)?.groupValues?.get(1) ?: stem.trim()
    }
}

/** Reads archive entries under one total budget, so a crafted archive cannot fill the memory. */
internal class BookArchive(private val zip: ZipFile) {
    private var remaining = MAX_TOTAL_BYTES
    private val byLowerName: Map<String, ZipEntry> by lazy {
        zip.entries().asSequence().filterNot { it.isDirectory }.associateBy { it.name.lowercase() }
    }

    init {
        if (zip.size() > MAX_ENTRIES) throw BookReadException(BookReadFailure.TOO_LARGE)
    }

    fun read(path: String): ByteArray? = open(path)?.use { it.readBytes() }

    fun open(path: String): InputStream? {
        val entry = zip.getEntry(path) ?: byLowerName[path.lowercase()] ?: return null
        return Budgeted(zip.getInputStream(entry))
    }

    private inner class Budgeted(private val source: InputStream) : InputStream() {
        override fun read(): Int = source.read().also { if (it >= 0) spend(1) }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            source.read(buffer, offset, length).also { if (it > 0) spend(it) }

        override fun close() = source.close()

        private fun spend(count: Int) {
            remaining -= count
            if (remaining < 0) throw BookReadException(BookReadFailure.TOO_LARGE)
        }
    }

    private companion object {
        const val MAX_ENTRIES = 50_000
        const val MAX_TOTAL_BYTES = 192L * 1024 * 1024
    }
}

private fun InputStream.readUpTo(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var size = 0
    while (size < limit) {
        val count = read(buffer, size, limit - size)
        if (count < 0) break
        size += count
    }
    return buffer.copyOf(size)
}

private fun ByteArray.startsWith(vararg magic: Int): Boolean =
    size >= magic.size && magic.indices.all { this[it] == magic[it].toByte() }
