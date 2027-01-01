package me.rerere.document.book

import com.artifex.mupdf.fitz.Context
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.FileStream
import com.artifex.mupdf.fitz.Font
import com.artifex.mupdf.fitz.Image
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Outline
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.StructuredTextWalker
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.roundToInt

/** Extraction state of one original page in a page-based format such as PDF. */
enum class BookPageKind {
    /** Usable text layer extracted; no significant missing image-text area detected. */
    TEXT,

    /** Genuinely blank page (no usable text, no significant image or vector-text content). */
    BLANK,

    /** Scanned image or outlined-vector page with no usable text layer; pending OCR. */
    NEEDS_OCR,

    /** Has usable extracted text and also significant image area that may hold additional text. */
    MIXED,

    /** Text layer exists but appears corrupted (high replacement/PUA/control ratio); OCR recommended. */
    GARBLED,
}

/**
 * Per-page mapping between a 1-based original PDF page and the assembled [BookText.text].
 * Offsets `[start, end)` are half-open UTF-16 positions of this page's body text; when a page
 * contributes no text, `start == end` marks its insertion anchor in [BookText.text].
 */
data class BookPage(
    val pageNumber: Int,
    val kind: BookPageKind,
    val start: Int,
    val end: Int,
    val textChars: Int = 0,
    val garbledChars: Int = 0,
    val hasImages: Boolean = false,
    val imageCoverage: Float = 0f,
    val joinAfter: String = "\n",
) {
    /** True when this page should be tracked for OCR or manual proofreading. */
    val needsOcr: Boolean
        get() = kind == BookPageKind.NEEDS_OCR || kind == BookPageKind.MIXED || kind == BookPageKind.GARBLED
}

/** Document bookmark mapped to a 1-based PDF page number, retained for post-OCR section rebuild. */
data class BookOutline(
    val title: String,
    val level: Int,
    val pageNumber: Int,
    val yRatio: Float? = null,
)

/** Half-open UTF-16 range `[start, end)` used when remapping ranges across a PDF page rebuild. */
data class BookTextSpan(
    val start: Int,
    val end: Int,
)

/** Section boundary `[start, end)` with optional 1-based starting page for PDF page-level rebuild. */
data class BookSectionSpan(
    val start: Int,
    val end: Int,
    val startPage: Int? = null,
)

/** Result of translating one existing UTF-16 range across a PDF page replacement. */
data class BookRangeRemap(
    val oldRange: BookTextSpan,
    val newRange: BookTextSpan?,
    /** False when the range overlapped a replaced or newly inserted page and requires user review. */
    val exact: Boolean,
)

/** Output of [PdfBookRebuild.splice]. */
data class PdfPageRebuildResult(
    val text: String,
    val pages: List<BookPage>,
    val sections: List<BookSectionSpan>,
    val remappedRanges: List<BookRangeRemap>,
    /** 0-based indices into [sections] whose intra-page split fell inside a replaced page. */
    val ambiguousSections: Set<Int>,
)

/**
 * Rebuilds a PDF material's text, page anchors, section coordinates and arbitrary UTF-16 ranges by
 * replacing only the specified 1-based pages, without needing the original PDF file on disk.
 */
object PdfBookRebuild {
    fun splice(
        currentText: String,
        pages: List<BookPage>,
        replacements: Map<Int, String>,
        sections: List<BookSectionSpan>,
        ranges: List<BookTextSpan> = emptyList(),
    ): PdfPageRebuildResult {
        if (pages.isEmpty()) {
            return PdfPageRebuildResult(
                text = currentText,
                pages = emptyList(),
                sections = sections,
                remappedRanges = ranges.map { BookRangeRemap(it, it, exact = true) },
                ambiguousSections = emptySet(),
            )
        }
        val ordered = pages.sortedBy { it.pageNumber }
        val byPageNumber = ordered.associateBy { it.pageNumber }
        val textLength = currentText.length

        // Record each section's (pageNumber, localOffset) before modifying any page.
        val sectionAnchors = sections.map { section ->
            val explicit = section.startPage?.let { byPageNumber[it] }
            val start = section.start.coerceIn(0, textLength)
            when {
                explicit != null && start in explicit.start..explicit.end ->
                    explicit.pageNumber to (start - explicit.start)
                explicit != null && explicit.start == explicit.end && start == explicit.start ->
                    explicit.pageNumber to 0
                else -> locateAnchor(ordered, start)
            }
        }

        // Prepare per-page texts and separators; never glue a replaced page mid-sentence onto neighbors.
        val replacedPages = replacements.keys.filterTo(HashSet()) { it in byPageNumber }
        val pageBodies = ArrayList<String>(ordered.size)
        val joinAfters = ArrayList<String>(ordered.size)
        val newKinds = ArrayList<BookPageKind>(ordered.size)
        val newGarbled = ArrayList<Int>(ordered.size)

        for (index in ordered.indices) {
            val page = ordered[index]
            val nextPageNumber = ordered.getOrNull(index + 1)?.pageNumber
            val isReplaced = page.pageNumber in replacedPages
            val body = if (isReplaced) {
                normalizeOverrideText(replacements.getValue(page.pageNumber))
            } else {
                val s = page.start.coerceIn(0, textLength)
                val e = page.end.coerceIn(s, textLength)
                currentText.substring(s, e)
            }
            pageBodies.add(body)
            val resetJoin = isReplaced || (nextPageNumber != null && nextPageNumber in replacedPages)
            joinAfters.add(if (resetJoin) "\n" else page.joinAfter.ifEmpty { "" })
            if (isReplaced) {
                newKinds.add(if (body.isBlank()) BookPageKind.BLANK else BookPageKind.TEXT)
                newGarbled.add(0)
            } else {
                newKinds.add(page.kind)
                newGarbled.add(page.garbledChars)
            }
        }

        // Assemble rebuilt text and recompute exact half-open page spans.
        val out = StringBuilder(currentText.length)
        val starts = IntArray(ordered.size)
        val ends = IntArray(ordered.size)
        val emptyPending = ArrayList<Int>()
        var lastNonEmpty = -1

        for (index in ordered.indices) {
            val body = pageBodies[index]
            if (body.isNotEmpty()) {
                if (lastNonEmpty >= 0) {
                    out.append(joinAfters[lastNonEmpty])
                }
                val pageStart = out.length
                for (emptyIdx in emptyPending) {
                    starts[emptyIdx] = pageStart
                    ends[emptyIdx] = pageStart
                }
                emptyPending.clear()
                out.append(body)
                starts[index] = pageStart
                ends[index] = out.length
                lastNonEmpty = index
            } else {
                emptyPending.add(index)
            }
        }
        val finalLength = out.length
        for (emptyIdx in emptyPending) {
            starts[emptyIdx] = finalLength
            ends[emptyIdx] = finalLength
        }

        val newText = out.toString()
        val newPages = ordered.mapIndexed { index, old ->
            val body = pageBodies[index]
            old.copy(
                kind = newKinds[index],
                start = starts[index],
                end = ends[index],
                textChars = body.count { !it.isWhitespace() },
                garbledChars = newGarbled[index],
                joinAfter = joinAfters[index],
            )
        }
        val newByPageNumber = newPages.associateBy { it.pageNumber }

        // Remap sections by (anchorPage, localOffset).
        val ambiguousSections = HashSet<Int>()
        val newStarts = IntArray(sections.size)
        for (index in sections.indices) {
            val (anchorPage, localOffset) = sectionAnchors[index]
            val target = newByPageNumber.getValue(anchorPage)
            val rawStart = if (anchorPage in replacedPages) {
                if (localOffset > 0) ambiguousSections.add(index)
                (target.start + localOffset).coerceIn(target.start, target.end)
            } else {
                (target.start + localOffset).coerceIn(target.start, target.end)
            }
            newStarts[index] = snapSurrogate(newText, rawStart)
        }
        if (newStarts.isNotEmpty()) {
            newStarts[0] = 0
            for (index in 1 until newStarts.size) {
                if (newStarts[index] < newStarts[index - 1]) {
                    newStarts[index] = newStarts[index - 1]
                }
            }
        }
        val newSections = sections.mapIndexed { index, _ ->
            val start = newStarts[index]
            val end = if (index + 1 < sections.size) newStarts[index + 1] else newText.length
            BookSectionSpan(start = start, end = end, startPage = sectionAnchors[index].first)
        }

        // Remap arbitrary UTF-16 ranges (sampling / excluded ranges).
        val remappedRanges = ranges.map { oldRange ->
            remapRange(oldRange, textLength, ordered, newPages, newByPageNumber, replacedPages, newText)
        }

        return PdfPageRebuildResult(
            text = newText,
            pages = newPages,
            sections = newSections,
            remappedRanges = remappedRanges,
            ambiguousSections = ambiguousSections,
        )
    }

    private fun locateAnchor(pages: List<BookPage>, offset: Int): Pair<Int, Int> {
        for (page in pages) {
            if (page.start < page.end && offset in page.start until page.end) {
                return page.pageNumber to (offset - page.start)
            }
        }
        for (page in pages) {
            if (page.start < page.end && offset == page.end) {
                return page.pageNumber to (page.end - page.start)
            }
            if (offset <= page.start) {
                return page.pageNumber to 0
            }
        }
        val last = pages.last()
        return last.pageNumber to (last.end - last.start)
    }

    private fun remapRange(
        oldRange: BookTextSpan,
        oldLength: Int,
        oldPages: List<BookPage>,
        newPages: List<BookPage>,
        newByNumber: Map<Int, BookPage>,
        replacedPages: Set<Int>,
        newText: String,
    ): BookRangeRemap {
        val rStart = oldRange.start.coerceIn(0, oldLength)
        val rEnd = oldRange.end.coerceIn(rStart, oldLength)
        if (rStart == rEnd) return BookRangeRemap(oldRange, null, exact = true)

        var touched = false
        for (index in oldPages.indices) {
            val oldPage = oldPages[index]
            if (oldPage.pageNumber !in replacedPages) continue
            val newPage = newPages[index]
            val overlapsExisting = oldPage.start < oldPage.end && oldPage.start < rEnd && oldPage.end > rStart
            val insertedInside = oldPage.start == oldPage.end && newPage.start < newPage.end &&
                oldPage.start > rStart && oldPage.start < rEnd
            if (overlapsExisting || insertedInside) {
                touched = true
                break
            }
        }

        val mappedStart = snapSurrogate(newText, mapStartOffset(rStart, oldPages, newByNumber, newText.length))
        val mappedEnd = snapSurrogate(newText, mapEndOffset(rEnd, oldPages, newByNumber, newText.length))
        if (!touched) {
            val span = if (mappedStart < mappedEnd) BookTextSpan(mappedStart, mappedEnd) else null
            return BookRangeRemap(oldRange, span, exact = true)
        }

        // Conservative bounding span covering all touched/overlapping pages so callers can review safely.
        var minBound = mappedStart
        var maxBound = mappedEnd
        for (index in oldPages.indices) {
            val oldPage = oldPages[index]
            val newPage = newPages[index]
            val overlaps = (oldPage.start < oldPage.end && oldPage.start < rEnd && oldPage.end > rStart) ||
                (oldPage.start == oldPage.end && oldPage.pageNumber in replacedPages && oldPage.start in (rStart + 1) until rEnd)
            if (overlaps) {
                if (oldPage.pageNumber in replacedPages) {
                    minBound = minOf(minBound, newPage.start)
                    maxBound = maxOf(maxBound, newPage.end)
                }
            }
        }
        val bStart = snapSurrogate(newText, minBound.coerceIn(0, newText.length))
        val bEnd = snapSurrogate(newText, maxBound.coerceIn(bStart, newText.length))
        return BookRangeRemap(
            oldRange = oldRange,
            newRange = if (bStart < bEnd) BookTextSpan(bStart, bEnd) else null,
            exact = false,
        )
    }

    private fun mapStartOffset(
        offset: Int,
        oldPages: List<BookPage>,
        newByNumber: Map<Int, BookPage>,
        newLength: Int,
    ): Int {
        for (page in oldPages) {
            if (page.start < page.end && offset in page.start until page.end) {
                val target = newByNumber.getValue(page.pageNumber)
                return (target.start + (offset - page.start)).coerceIn(target.start, target.end)
            }
            if (page.start < page.end && offset < page.start) {
                val target = newByNumber.getValue(page.pageNumber)
                return target.start
            }
        }
        return newLength
    }

    private fun mapEndOffset(
        offset: Int,
        oldPages: List<BookPage>,
        newByNumber: Map<Int, BookPage>,
        newLength: Int,
    ): Int {
        var lastBefore: BookPage? = null
        for (page in oldPages) {
            if (page.start < page.end && page.start < offset) {
                lastBefore = page
            }
        }
        val page = lastBefore ?: return 0
        val target = newByNumber.getValue(page.pageNumber)
        return if (offset <= page.end) {
            (target.start + (offset - page.start)).coerceIn(target.start, target.end)
        } else {
            // Offset sat inside the trailing separator right after `page`; preserve that exact tail.
            (target.end + (offset - page.end)).coerceIn(target.end, newLength)
        }
    }
}

private const val MAX_PDF_FILE_BYTES = 256L * 1024 * 1024
private const val PDF_SCAN_CHUNK_BYTES = 64 * 1024
private const val PDF_SCAN_OVERLAP_BYTES = 16
private const val MAX_PDF_PAGES = 10_000
private const val MAX_PDF_TEXT_CHARS = 10_000_000
private const val STORE_FLUSH_INTERVAL = 32
private const val MAX_OUTLINE_DEPTH = 6
private const val MAX_OUTLINE_ENTRIES = 10_000

private const val TOP_MARGIN_RATIO = 0.14f
private const val BOTTOM_MARGIN_RATIO = 0.86f
private const val STRICT_TOP_PAGE_NUM_RATIO = 0.12f
private const val STRICT_BOTTOM_PAGE_NUM_RATIO = 0.88f
private const val MAX_MARGIN_LINE_CHARS = 80

private const val MIN_OCR_IMAGE_COVERAGE = 0.08f
private const val MIXED_IMAGE_COVERAGE = 0.20f
private const val MIN_OUTLINED_VECTORS = 15

private val MULTI_SPACE = Regex("""[ \t\u00A0]+""")
private val MARGIN_DIGIT_RUN = Regex("""[0-9０-９]+""")
private val MARGIN_EDGE_DECOR = Regex("""^[\s\-—–·•|/\\~*▪▸]+|[\s\-—–·•|/\\~*▪▸]+$""")
private val BARE_DIGITS = Regex("""^([0-9]{1,5})$""")
private val BARE_ROMAN = Regex("""^([ivxlcdm]{1,7}|[IVXLCDM]{1,7})$""")
private val DECORATED_PAGE_NUM = Regex("""^[\-—–·•~*\[\(【（]\s*([0-9]{1,5})\s*[\-—–·•~*\]\)】）]$""")
private val EXPLICIT_PAGE_LABEL = Regex(
    """^(?:第\s*[0-9]{1,5}\s*[页頁]|第\s*[0-9]{1,5}\s*/\s*[0-9]{1,5}\s*[页頁]|page\s*[0-9]{1,5}(?:\s*(?:of|/)\s*[0-9]{1,5})?|p\.?\s*[0-9]{1,5}|[0-9]{1,5}\s*/\s*[0-9]{1,5})$""",
    RegexOption.IGNORE_CASE,
)
private val LIST_ITEM_PREFIX = Regex("""^(?:[•·▪▸●◆○■□※\-*]\s+|\d{1,3}[.、)）]\s+)""")
private val SENTENCE_END_CHARS = setOf('。', '！', '？', '…', '.', '!', '?', '”', '’', '」', '』', '"')
private val OPEN_QUOTE_CHARS = setOf('“', '‘', '「', '『', '《', '【', '(')
private val CLOSE_QUOTE_CHARS = setOf('”', '’', '」', '』', '》', '】', ')')
private val WINGDING_BULLETS = setOf(0xF0B7, 0xF0A7, 0xF076, 0xF0D8, 0xF0FC, 0xF06E, 0xF0A8)

internal class RawLine(
    val text: String,
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val blockIndex: Int,
    val fontSize: Float,
    val wmode: Int,
    val normalChars: Int,
    val garbledChars: Int,
)

internal class RawPage(
    val pageNumber: Int,
    val width: Float,
    val height: Float,
    val lines: List<RawLine>,
    val hasImages: Boolean,
    val imageCoverage: Float,
    val hasLargeImage: Boolean,
    val hasOutlinedVectors: Boolean,
    val overrideText: String?,
)

private class RawOutline(
    val title: String,
    val level: Int,
    val pageNumber: Int,
    val destY: Float?,
)

private class PreparedPage(
    val pageNumber: Int,
    val kind: BookPageKind,
    val body: String,
    val textChars: Int,
    val garbledChars: Int,
    val droppedGarbled: Boolean,
    val hasImages: Boolean,
    val imageCoverage: Float,
    val isOverride: Boolean,
    val lineOffsets: List<Pair<Float, Int>>,
    val firstLine: RawLine?,
    val lastLine: RawLine?,
    val bodyLeft: Float,
    val bodyRight: Float,
    val bodyFontSize: Float,
)

private val PDF_NAME_TOKENS = arrayOf(
    "/Catalog".toByteArray(Charsets.US_ASCII),
    "/Pages".toByteArray(Charsets.US_ASCII),
    "/Page".toByteArray(Charsets.US_ASCII),
    "/Root".toByteArray(Charsets.US_ASCII),
    "/ObjStm".toByteArray(Charsets.US_ASCII),
    "/XRef".toByteArray(Charsets.US_ASCII),
    "/Encrypt".toByteArray(Charsets.US_ASCII),
)

private val PDF_KEYWORD_TOKENS = arrayOf(
    "xref".toByteArray(Charsets.US_ASCII),
    "trailer".toByteArray(Charsets.US_ASCII),
    "startxref".toByteArray(Charsets.US_ASCII),
)

/**
 * Pure-JVM structural check verifying that a `%PDF-` input contains at least one PDF document
 * structure marker (catalog/page tree/root/object-stream/xref/trailer/encrypt) rather than a bare
 * fragment. Tail markers are not required so MuPDF-recoverable PDFs with truncated tails pass.
 */
internal fun hasPdfDocumentStructure(file: File, head: ByteArray): Boolean {
    val fileSize = file.length()
    val headCoversFile = fileSize <= head.size.toLong()
    if (containsPdfStructureToken(head, head.size, atStart = true, atEnd = headCoversFile)) {
        return true
    }
    if (headCoversFile) return false

    RandomAccessFile(file, "r").use { raf ->
        val total = raf.length()
        if (total <= head.size.toLong()) return false
        val buffer = ByteArray(PDF_SCAN_CHUNK_BYTES)

        val headLen = minOf(total, PDF_SCAN_CHUNK_BYTES.toLong()).toInt()
        raf.seek(0L)
        raf.readFully(buffer, 0, headLen)
        if (containsPdfStructureToken(buffer, headLen, atStart = true, atEnd = headLen.toLong() == total)) {
            return true
        }
        if (headLen.toLong() >= total) return false

        val tailStart = maxOf(headLen.toLong() - PDF_SCAN_OVERLAP_BYTES, total - PDF_SCAN_CHUNK_BYTES)
        val tailLen = (total - tailStart).toInt()
        raf.seek(tailStart)
        raf.readFully(buffer, 0, tailLen)
        if (containsPdfStructureToken(buffer, tailLen, atStart = tailStart == 0L, atEnd = true)) {
            return true
        }

        val middleEnd = tailStart + PDF_SCAN_OVERLAP_BYTES
        if (tailStart <= headLen.toLong() || total > MAX_PDF_FILE_BYTES) return false
        var pos = (headLen - PDF_SCAN_OVERLAP_BYTES).toLong()
        while (pos < middleEnd) {
            val len = minOf(PDF_SCAN_CHUNK_BYTES.toLong(), total - pos).toInt()
            raf.seek(pos)
            raf.readFully(buffer, 0, len)
            if (containsPdfStructureToken(buffer, len, atStart = pos == 0L, atEnd = pos + len >= total)) {
                return true
            }
            if (pos + len >= middleEnd) break
            pos += len - PDF_SCAN_OVERLAP_BYTES
        }
    }
    return false
}

private fun containsPdfStructureToken(
    bytes: ByteArray,
    length: Int,
    atStart: Boolean,
    atEnd: Boolean,
): Boolean {
    for (i in 0 until length) {
        when (bytes[i].toInt() and 0xFF) {
            '/'.code -> {
                for (token in PDF_NAME_TOKENS) {
                    if (matchesTokenAt(bytes, length, i, token, requirePrevSep = false, atStart = atStart, atEnd = atEnd)) {
                        return true
                    }
                }
            }
            'x'.code -> {
                if (matchesTokenAt(bytes, length, i, PDF_KEYWORD_TOKENS[0], requirePrevSep = true, atStart = atStart, atEnd = atEnd)) {
                    return true
                }
            }
            't'.code -> {
                if (matchesTokenAt(bytes, length, i, PDF_KEYWORD_TOKENS[1], requirePrevSep = true, atStart = atStart, atEnd = atEnd)) {
                    return true
                }
            }
            's'.code -> {
                if (matchesTokenAt(bytes, length, i, PDF_KEYWORD_TOKENS[2], requirePrevSep = true, atStart = atStart, atEnd = atEnd)) {
                    return true
                }
            }
        }
    }
    return false
}

private fun matchesTokenAt(
    bytes: ByteArray,
    length: Int,
    offset: Int,
    token: ByteArray,
    requirePrevSep: Boolean,
    atStart: Boolean,
    atEnd: Boolean,
): Boolean {
    val end = offset + token.size
    if (end > length) return false
    if (requirePrevSep) {
        val prevOk = if (offset > 0) isPdfSeparator(bytes[offset - 1]) else atStart
        if (!prevOk) return false
    }
    val nextOk = if (end < length) isPdfSeparator(bytes[end]) else atEnd
    if (!nextOk) return false
    for (k in 1 until token.size) {
        if (bytes[offset + k] != token[k]) return false
    }
    return true
}

private fun isPdfSeparator(byte: Byte): Boolean = when (byte.toInt() and 0xFF) {
    0x00, 0x09, 0x0A, 0x0C, 0x0D, 0x20,
    '('.code, ')'.code, '<'.code, '>'.code, '['.code, ']'.code, '{'.code, '}'.code, '/'.code, '%'.code -> true
    else -> false
}

/**
 * Reads a PDF book page by page via the bundled MuPDF library, unwrapping soft line breaks,
 * conservatively stripping repeating headers/footers/page numbers, preferring bookmarks over
 * heuristic chapters, classifying blank/scanned/mixed/garbled pages, and releasing native
 * resources promptly.
 */
internal fun readPdfBook(file: File, pageOverrides: Map<Int, String> = emptyMap()): BookText {
    val fileSize = file.length()
    if (fileSize <= 0L) throw BookReadException(BookReadFailure.EMPTY)
    if (fileSize > MAX_PDF_FILE_BYTES) throw BookReadException(BookReadFailure.TOO_LARGE, detail = "pdf_file_too_large")

    val extracted = extractPdfWithMuPdf(file, pageOverrides)
    return buildPdfBookText(extracted)
}

private class ExtractedPdf(
    val title: String,
    val author: String,
    val pages: List<RawPage>,
    val outlines: List<RawOutline>,
)

private fun extractPdfWithMuPdf(file: File, pageOverrides: Map<Int, String>): ExtractedPdf {
    val stream = try {
        FileStream(file, "r")
    } catch (error: IOException) {
        throw BookReadException(BookReadFailure.DAMAGED, error)
    }
    try {
        val document = try {
            Document.openDocument(stream, "application/pdf")
        } catch (error: Exception) {
            throw BookReadException(BookReadFailure.DAMAGED, error, "pdf_open_failed")
        }
        try {
            if (!document.isPDF()) {
                throw BookReadException(BookReadFailure.DAMAGED, detail = "not_a_pdf")
            }
            if (document.needsPassword() && !document.authenticatePassword("")) {
                throw BookReadException(BookReadFailure.ENCRYPTED, detail = "encrypted_pdf")
            }
            val pageCount = document.countPages()
            if (pageCount <= 0) throw BookReadException(BookReadFailure.EMPTY)
            if (pageCount > MAX_PDF_PAGES) {
                throw BookReadException(BookReadFailure.TOO_LARGE, detail = "pdf_too_many_pages")
            }

            val title = cleanTitle(runCatching { document.getMetaData(Document.META_INFO_TITLE) }.getOrNull().orEmpty())
            val author = cleanTitle(runCatching { document.getMetaData(Document.META_INFO_AUTHOR) }.getOrNull().orEmpty())
            val rawOutlines = extractOutlines(document, pageCount)

            val rawPages = ArrayList<RawPage>(pageCount)
            var cumulativeRawChars = 0L
            for (pageIndex in 0 until pageCount) {
                val pageNumber = pageIndex + 1
                if (pageNumber in pageOverrides) {
                    val overrideText = normalizeOverrideText(pageOverrides.getValue(pageNumber))
                    cumulativeRawChars += overrideText.length
                    if (cumulativeRawChars > MAX_PDF_TEXT_CHARS.toLong() * 2L) {
                        throw BookReadException(BookReadFailure.TOO_LARGE, detail = "pdf_text_too_large")
                    }
                    rawPages.add(
                        RawPage(
                            pageNumber = pageNumber,
                            width = 0f,
                            height = 0f,
                            lines = emptyList(),
                            hasImages = false,
                            imageCoverage = 0f,
                            hasLargeImage = false,
                            hasOutlinedVectors = false,
                            overrideText = overrideText,
                        ),
                    )
                    continue
                }

                val page = try {
                    document.loadPage(pageIndex)
                } catch (error: Exception) {
                    throw BookReadException(BookReadFailure.DAMAGED, error, "pdf_page_${pageNumber}_load_failed")
                }
                try {
                    val bounds = page.bounds
                    val pageWidth = (bounds.x1 - bounds.x0).takeIf { it > 1f } ?: 612f
                    val pageHeight = (bounds.y1 - bounds.y0).takeIf { it > 1f } ?: 792f
                    val walker = PageTextImageWalker(bounds.x0, bounds.y0, pageWidth, pageHeight)
                    val stext = page.toStructuredText("preserve-images,clip")
                    try {
                        stext.walk(walker)
                    } finally {
                        stext.destroy()
                    }
                    val imageCoverage = walker.imageCoverage()
                    val hasLargeImage = walker.hasLargeImage
                    var hasOutlinedVectors = false
                    if (walker.lines.isEmpty() && imageCoverage < MIN_OCR_IMAGE_COVERAGE && !hasLargeImage) {
                        val vectorWalker = OutlinedVectorWalker(bounds.x0, bounds.y0, pageWidth, pageHeight)
                        val vtext = page.toStructuredText("vectors,clip")
                        try {
                            vtext.walk(vectorWalker)
                        } finally {
                            vtext.destroy()
                        }
                        hasOutlinedVectors = vectorWalker.nonRectCount >= MIN_OUTLINED_VECTORS
                    }
                    for (line in walker.lines) cumulativeRawChars += line.text.length
                    if (cumulativeRawChars > MAX_PDF_TEXT_CHARS.toLong() * 2L) {
                        throw BookReadException(BookReadFailure.TOO_LARGE, detail = "pdf_text_too_large")
                    }
                    rawPages.add(
                        RawPage(
                            pageNumber = pageNumber,
                            width = pageWidth,
                            height = pageHeight,
                            lines = walker.lines,
                            hasImages = walker.hasImages,
                            imageCoverage = imageCoverage,
                            hasLargeImage = hasLargeImage,
                            hasOutlinedVectors = hasOutlinedVectors,
                            overrideText = null,
                        ),
                    )
                } catch (error: BookReadException) {
                    throw error
                } catch (error: Exception) {
                    throw BookReadException(BookReadFailure.DAMAGED, error, "pdf_page_${pageNumber}_extract_failed")
                } finally {
                    page.destroy()
                    if ((pageIndex + 1) % STORE_FLUSH_INTERVAL == 0) {
                        Context.emptyStore()
                    }
                }
            }
            return ExtractedPdf(title, author, rawPages, rawOutlines)
        } finally {
            runCatching { document.destroy() }
            runCatching { Context.emptyStore() }
        }
    } finally {
        runCatching { stream.close() }
    }
}

private fun extractOutlines(document: Document, pageCount: Int): List<RawOutline> {
    val root = runCatching { document.loadOutline() }.getOrNull() ?: return emptyList()
    if (root.isEmpty()) return emptyList()

    class PendingNode(val title: String, val level: Int, val pageNumber: Int?, val destY: Float?)

    val collected = ArrayList<PendingNode>()
    fun walk(items: Array<Outline>?, depth: Int) {
        if (items == null || depth > MAX_OUTLINE_DEPTH || collected.size >= MAX_OUTLINE_ENTRIES) return
        for (item in items) {
            if (collected.size >= MAX_OUTLINE_ENTRIES) return
            val title = cleanTitle(item.title.orEmpty())
            var targetPage: Int? = null
            var destY: Float? = null
            if (!item.uri.isNullOrBlank()) {
                val dest = runCatching { document.resolveLinkDestination(item) }.getOrNull()
                var pageIndex = if (dest != null) document.pageNumberFromLocation(dest) else -1
                if (pageIndex < 0) {
                    val loc = runCatching { document.resolveLink(item) }.getOrNull()
                    pageIndex = document.pageNumberFromLocation(loc)
                }
                if (pageIndex in 0 until pageCount) {
                    targetPage = pageIndex + 1
                    if (dest != null && dest.hasY()) destY = dest.y
                }
            }
            if (title.isNotEmpty()) {
                collected.add(PendingNode(title, depth, targetPage, destY))
            }
            walk(item.down, depth + 1)
        }
    }
    walk(root, 1)

    // Container nodes without their own destination inherit the first child's page, matching EPUB behavior.
    val resolved = ArrayList<RawOutline>(collected.size)
    for (index in collected.indices) {
        val node = collected[index]
        val page = node.pageNumber ?: run {
            var childPage: Int? = null
            var j = index + 1
            while (j < collected.size && collected[j].level > node.level) {
                if (collected[j].pageNumber != null) {
                    childPage = collected[j].pageNumber
                    break
                }
                j++
            }
            childPage
        }
        if (page != null) {
            resolved.add(RawOutline(node.title, node.level, page, node.destY))
        }
    }
    return resolved
}

private class PageTextImageWalker(
    private val originX: Float,
    private val originY: Float,
    private val pageWidth: Float,
    private val pageHeight: Float,
) : StructuredTextWalker {
    val lines = ArrayList<RawLine>()
    var hasImages = false
        private set
    var hasLargeImage = false
        private set

    private val imageRects = ArrayList<Rect>()
    private var blockIndex = -1
    private var lineBbox: Rect? = null
    private var lineWmode = 0
    private val lineChars = StringBuilder()
    private val fontSizes = ArrayList<Float>()
    private var normalChars = 0
    private var garbledChars = 0

    override fun onImageBlock(bbox: Rect?, transform: Matrix?, image: Image?) {
        try {
            if (bbox == null || bbox.isEmpty() || !bbox.isValid()) return
            val x0 = (bbox.x0 - originX).coerceIn(0f, pageWidth)
            val y0 = (bbox.y0 - originY).coerceIn(0f, pageHeight)
            val x1 = (bbox.x1 - originX).coerceIn(0f, pageWidth)
            val y1 = (bbox.y1 - originY).coerceIn(0f, pageHeight)
            val w = x1 - x0
            val h = y1 - y0
            if (w < 24f && h < 24f) return
            val area = w * h
            val pageArea = pageWidth * pageHeight
            if (area < pageArea * 0.01f) return
            hasImages = true
            if ((w >= 120f && h >= 120f) || (w >= pageWidth * 0.40f && h >= pageHeight * 0.20f)) {
                hasLargeImage = true
            }
            imageRects.add(Rect(x0, y0, x1, y1))
        } finally {
            runCatching { image?.destroy() }
        }
    }

    override fun beginTextBlock(bbox: Rect?) {
        blockIndex++
    }

    override fun endTextBlock() = Unit

    override fun beginLine(bbox: Rect?, wmode: Int, dir: Point?) {
        lineBbox = bbox
        lineWmode = wmode
        lineChars.setLength(0)
        fontSizes.clear()
        normalChars = 0
        garbledChars = 0
    }

    override fun onChar(c: Int, origin: Point?, font: Font?, size: Float, q: Quad?) {
        when {
            c == 0xFFFD -> {
                lineChars.append('\uFFFD')
                garbledChars++
                if (size > 0f) fontSizes.add(size)
            }
            c in WINGDING_BULLETS -> {
                lineChars.append('•')
                normalChars++
                if (size > 0f) fontSizes.add(size)
            }
            isPrivateUse(c) -> {
                lineChars.append('\uFFFD')
                garbledChars++
                if (size > 0f) fontSizes.add(size)
            }
            c == '\t'.code || c == ' '.code || c == 0x00A0 -> {
                lineChars.append(' ')
            }
            c == 0x3000 -> {
                lineChars.append('　')
            }
            c == 0x00AD || c == 0x200B || c == 0xFEFF -> Unit
            c < 0x20 || c in 0x7F..0x9F || c == 0xFFFE || c == 0xFFFF -> {
                garbledChars++
            }
            Character.isValidCodePoint(c) -> {
                lineChars.appendCodePoint(c)
                if (!Character.isWhitespace(c)) {
                    normalChars++
                    if (size > 0f) fontSizes.add(size)
                }
            }
            else -> garbledChars++
        }
    }

    override fun endLine() {
        val bbox = lineBbox ?: return
        val raw = lineChars.toString()
        val trimmedEnd = raw.trimEnd(' ', '\t')
        if (trimmedEnd.isBlank() && garbledChars == 0) return
        val text = if (trimmedEnd.startsWith('　')) {
            val lead = trimmedEnd.takeWhile { it == '　' }
            lead + trimmedEnd.substring(lead.length).trimStart(' ', '\t')
        } else {
            trimmedEnd.trimStart(' ', '\t')
        }
        val fontSize = medianFloat(fontSizes, fallback = (bbox.y1 - bbox.y0).coerceAtLeast(8f))
        lines.add(
            RawLine(
                text = text,
                x0 = (bbox.x0 - originX).coerceAtLeast(0f),
                y0 = (bbox.y0 - originY).coerceAtLeast(0f),
                x1 = (bbox.x1 - originX).coerceAtLeast(0f),
                y1 = (bbox.y1 - originY).coerceAtLeast(0f),
                blockIndex = blockIndex,
                fontSize = fontSize,
                wmode = lineWmode,
                normalChars = normalChars,
                garbledChars = garbledChars,
            ),
        )
    }

    override fun beginStruct(standard: String?, raw: String?, index: Int) = Unit
    override fun endStruct() = Unit
    override fun onVector(bbox: Rect?, info: StructuredTextWalker.VectorInfo?, argb: Int) = Unit

    fun imageCoverage(): Float {
        if (imageRects.isEmpty()) return 0f
        val pageArea = pageWidth * pageHeight
        if (pageArea <= 0f) return 0f
        // Fast exact union area via coordinate compression on the small per-page image list.
        val rects = if (imageRects.size > 64) imageRects.subList(0, 64) else imageRects
        val xs = FloatArray(rects.size * 2)
        for (i in rects.indices) {
            xs[i * 2] = rects[i].x0
            xs[i * 2 + 1] = rects[i].x1
        }
        xs.sort()
        var unionArea = 0.0
        val yIntervals = ArrayList<Pair<Float, Float>>(rects.size)
        for (i in 0 until xs.size - 1) {
            val xLeft = xs[i]
            val xRight = xs[i + 1]
            if (xRight - xLeft <= 0.1f) continue
            val xMid = (xLeft + xRight) * 0.5f
            yIntervals.clear()
            for (r in rects) {
                if (r.x0 <= xMid && r.x1 >= xMid && r.y1 > r.y0) {
                    yIntervals.add(r.y0 to r.y1)
                }
            }
            if (yIntervals.isEmpty()) continue
            yIntervals.sortBy { it.first }
            var coveredY = 0.0
            var curStart = yIntervals[0].first
            var curEnd = yIntervals[0].second
            for (j in 1 until yIntervals.size) {
                val (s, e) = yIntervals[j]
                if (s <= curEnd) {
                    if (e > curEnd) curEnd = e
                } else {
                    coveredY += (curEnd - curStart)
                    curStart = s
                    curEnd = e
                }
            }
            coveredY += (curEnd - curStart)
            unionArea += (xRight - xLeft) * coveredY
        }
        return (unionArea / pageArea).toFloat().coerceIn(0f, 1f)
    }
}

/** Lightweight secondary walker used only on candidate-blank pages to detect outlined-font pages. */
private class OutlinedVectorWalker(
    private val originX: Float,
    private val originY: Float,
    private val pageWidth: Float,
    private val pageHeight: Float,
) : StructuredTextWalker {
    var nonRectCount = 0
        private set

    override fun onImageBlock(bbox: Rect?, transform: Matrix?, image: Image?) {
        runCatching { image?.destroy() }
    }

    override fun beginTextBlock(bbox: Rect?) = Unit
    override fun endTextBlock() = Unit
    override fun beginLine(bbox: Rect?, wmode: Int, dir: Point?) = Unit
    override fun endLine() = Unit
    override fun onChar(c: Int, origin: Point?, font: Font?, size: Float, q: Quad?) = Unit
    override fun beginStruct(standard: String?, raw: String?, index: Int) = Unit
    override fun endStruct() = Unit

    override fun onVector(bbox: Rect?, info: StructuredTextWalker.VectorInfo?, argb: Int) {
        if (nonRectCount >= MIN_OUTLINED_VECTORS) return
        if (bbox == null || bbox.isEmpty() || info == null || info.isRectangle) return
        val x0 = bbox.x0 - originX
        val y0 = bbox.y0 - originY
        val x1 = bbox.x1 - originX
        val y1 = bbox.y1 - originY
        if (x1 <= 0f || y1 <= 0f || x0 >= pageWidth || y0 >= pageHeight) return
        val w = x1 - x0
        val h = y1 - y0
        if (w >= 1f || h >= 1f) nonRectCount++
    }
}

private fun buildPdfBookText(extracted: ExtractedPdf): BookText {
    val rawPages = extracted.pages
    val docBodyFontSize = estimateDocumentBodyFontSize(rawPages)
    val strippedByPage = detectHeadersFootersAndPageNumbers(rawPages, docBodyFontSize)
    val outlinePages = extracted.outlines.mapTo(HashSet()) { it.pageNumber }

    val prepared = rawPages.map { raw ->
        preparePage(raw, strippedByPage[raw.pageNumber].orEmpty(), docBodyFontSize)
    }

    // Compute conservative cross-page join separators.
    val joinAfters = Array(prepared.size) { "\n" }
    for (i in 0 until prepared.size - 1) {
        val curr = prepared[i]
        val next = prepared[i + 1]
        if (curr.body.isNotEmpty() && next.body.isNotEmpty() &&
            !curr.isOverride && !next.isOverride &&
            next.pageNumber == curr.pageNumber + 1 &&
            next.pageNumber !in outlinePages
        ) {
            joinAfters[i] = crossPageJoinSeparator(curr, next)
        }
    }

    // Assemble full text and half-open page intervals; empty pages anchor at next non-empty page start.
    val out = StringBuilder()
    val starts = IntArray(prepared.size)
    val ends = IntArray(prepared.size)
    val pendingEmpty = ArrayList<Int>()
    var lastNonEmpty = -1

    for (i in prepared.indices) {
        val page = prepared[i]
        if (page.body.isNotEmpty()) {
            if (lastNonEmpty >= 0) {
                out.append(joinAfters[lastNonEmpty])
            }
            val pageStart = out.length
            for (emptyIdx in pendingEmpty) {
                starts[emptyIdx] = pageStart
                ends[emptyIdx] = pageStart
            }
            pendingEmpty.clear()
            out.append(page.body)
            starts[i] = pageStart
            ends[i] = out.length
            lastNonEmpty = i
            if (out.length > MAX_PDF_TEXT_CHARS) {
                throw BookReadException(BookReadFailure.TOO_LARGE, detail = "pdf_text_too_large")
            }
        } else {
            pendingEmpty.add(i)
        }
    }
    val totalLength = out.length
    for (emptyIdx in pendingEmpty) {
        starts[emptyIdx] = totalLength
        ends[emptyIdx] = totalLength
    }

    val fullText = out.toString()
    val bookPages = prepared.mapIndexed { i, page ->
        BookPage(
            pageNumber = page.pageNumber,
            kind = page.kind,
            start = starts[i],
            end = ends[i],
            textChars = page.textChars,
            garbledChars = page.garbledChars,
            hasImages = page.hasImages,
            imageCoverage = page.imageCoverage,
            joinAfter = joinAfters[i],
        )
    }

    val issues = ArrayList<BookIssue>()
    for (i in prepared.indices) {
        val page = prepared[i]
        if (page.droppedGarbled && page.garbledChars > 0) {
            issues.add(
                BookIssue(
                    kind = BookIssueKind.GARBLED,
                    offset = bookPages[i].start,
                    detail = "第${page.pageNumber}页",
                    count = page.garbledChars,
                ),
            )
        }
    }

    val pageHeights = rawPages.associate { it.pageNumber to it.height }
    val publicOutlines = extracted.outlines.map { outline ->
        val h = pageHeights[outline.pageNumber] ?: 0f
        val yRatio = if (outline.destY != null && h > 1f) (outline.destY / h).coerceIn(0f, 1f) else null
        BookOutline(outline.title, outline.level, outline.pageNumber, yRatio)
    }

    val marks = choosePdfMarks(fullText, extracted.outlines, prepared, bookPages)
    val finished = finishBook(
        format = BookFormat.PDF,
        text = fullText,
        marks = marks,
        title = extracted.title,
        author = extracted.author,
        issues = issues,
        pages = bookPages,
        outlines = publicOutlines,
    )

    // Ensure every section (including refined/plain segments) carries its 1-based startPage.
    val sectionsWithPages = finished.sections.map { section ->
        if (section.startPage != null) section
        else section.copy(startPage = pageNumberAtOffset(bookPages, section.start))
    }
    return finished.copy(sections = sectionsWithPages)
}

private fun choosePdfMarks(
    fullText: String,
    outlines: List<RawOutline>,
    prepared: List<PreparedPage>,
    bookPages: List<BookPage>,
): List<SectionMark> {
    if (outlines.isNotEmpty()) {
        val usedOffsets = HashSet<Int>()
        val entriesPerPage = outlines.groupingBy { it.pageNumber }.eachCount()
        val outlineMarks = ArrayList<SectionMark>(outlines.size)
        for (outline in outlines) {
            val idx = outline.pageNumber - 1
            if (idx !in bookPages.indices) continue
            val page = bookPages[idx]
            val prep = prepared[idx]
            val offset = if (page.start < page.end) {
                val multiOnPage = entriesPerPage.getValue(outline.pageNumber) > 1
                val byTitle = if (multiOnPage || outline.destY != null) {
                    findTitleOffset(fullText, page.start, page.end, outline.title, usedOffsets)
                } else {
                    null
                }
                val byY = if (byTitle == null && outline.destY != null) {
                    val local = prep.lineOffsets.firstOrNull { (lineY, _) ->
                        lineY >= outline.destY - prep.bodyFontSize * 1.5f
                    }?.second
                    local?.let { (page.start + it).coerceIn(page.start, page.end) }
                } else {
                    null
                }
                byTitle ?: byY ?: page.start
            } else {
                page.start
            }
            usedOffsets.add(offset)
            outlineMarks.add(SectionMark(outline.title, outline.level, offset, startPage = outline.pageNumber))
        }
        val distinctOffsets = outlineMarks.distinctBy { it.offset }.size
        val distinctPages = outlineMarks.mapNotNull { it.startPage }.distinct().size
        val hasOcrPages = bookPages.any { it.needsOcr }
        val usableOutline = distinctOffsets >= 2 ||
            (hasOcrPages && distinctPages >= 2) ||
            (fullText.isEmpty() && outlineMarks.isNotEmpty())
        if (usableOutline) {
            // Keep monotonic order by (offset, pageNumber) to guard against out-of-order cover links.
            val sorted = outlineMarks.sortedWith(compareBy<SectionMark> { it.offset }.thenBy { it.startPage ?: 0 })
            val first = sorted.first()
            val firstPage = first.startPage
            if (firstPage != null && firstPage > 1 &&
                (first.offset == 0 || fullText.substring(0, first.offset).isBlank()) &&
                bookPages.any { it.pageNumber < firstPage && it.needsOcr }
            ) {
                return listOf(SectionMark("", sorted.minOf { it.level }, 0, startPage = 1)) + sorted
            }
            return sorted
        }
    }

    val chapters = chapterMarks(fullText)
    if (chapters.isEmpty()) return emptyList()
    return chapters.map { mark ->
        mark.copy(startPage = pageNumberAtOffset(bookPages, mark.offset))
    }
}

private fun findTitleOffset(
    text: String,
    pageStart: Int,
    pageEnd: Int,
    title: String,
    used: Set<Int>,
): Int? {
    if (title.isEmpty()) return null
    forEachLine(text, pageStart, pageEnd) { start, end ->
        if (start !in used && end - start <= title.length * 2 + 12 && sameTitle(text.substring(start, end), title)) {
            return start
        }
    }
    return null
}

internal fun pageNumberAtOffset(pages: List<BookPage>, offset: Int): Int {
    if (pages.isEmpty()) return 1

    // Pages have non-decreasing [start, end) intervals with empty pages anchored at their next non-empty start.
    // Pass 1: find the unique non-empty page whose [start, end) contains offset (first page with end > offset).
    var lo = 0
    var hi = pages.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (pages[mid].end <= offset) lo = mid + 1 else hi = mid
    }
    if (lo < pages.size) {
        val candidate = pages[lo]
        if (candidate.start < candidate.end && offset >= candidate.start) {
            return candidate.pageNumber
        }
    }

    // Pass 2: first page with offset <= page.start, else fall back to the last page.
    lo = 0
    hi = pages.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (pages[mid].start < offset) lo = mid + 1 else hi = mid
    }
    return if (lo < pages.size) pages[lo].pageNumber else pages.last().pageNumber
}

private fun estimateDocumentBodyFontSize(pages: List<RawPage>): Float {
    val samples = ArrayList<Float>()
    for (page in pages) {
        if (page.overrideText != null || page.height <= 1f) continue
        for (line in page.lines) {
            val yRatio = ((line.y0 + line.y1) * 0.5f) / page.height
            if (yRatio in TOP_MARGIN_RATIO..BOTTOM_MARGIN_RATIO && line.normalChars >= 4) {
                samples.add(line.fontSize)
            }
        }
    }
    return medianFloat(samples, fallback = 11f)
}

/**
 * Conservatively identifies line indices per page to strip as repeating headers/footers or
 * unmistakable standalone page numbers. Ambiguous lines are always retained.
 */
internal fun detectHeadersFootersAndPageNumbers(
    pages: List<RawPage>,
    docBodyFontSize: Float,
): Map<Int, Set<Int>> {
    val textPages = pages.filter { it.overrideText == null && it.lines.isNotEmpty() && it.height > 1f }
    if (textPages.isEmpty()) return emptyMap()
    val textPageCount = textPages.size

    class MarginCandidate(
        val pageNumber: Int,
        val lineIndex: Int,
        val rawText: String,
        val normText: String,
        val isTop: Boolean,
        val yRatio: Float,
        val yBucket: Int,
    )

    val candidates = ArrayList<MarginCandidate>()
    for (page in textPages) {
        val topIndices = page.lines.indices
            .filter { i ->
                val line = page.lines[i]
                val yRatio = ((line.y0 + line.y1) * 0.5f) / page.height
                yRatio <= TOP_MARGIN_RATIO && line.text.length <= MAX_MARGIN_LINE_CHARS &&
                    line.fontSize <= docBodyFontSize * 1.15f
            }
            .sortedBy { page.lines[it].y0 }
            .take(2)
        val bottomIndices = page.lines.indices
            .filter { i ->
                val line = page.lines[i]
                val yRatio = ((line.y0 + line.y1) * 0.5f) / page.height
                yRatio >= BOTTOM_MARGIN_RATIO && line.text.length <= MAX_MARGIN_LINE_CHARS &&
                    line.fontSize <= docBodyFontSize * 1.15f
            }
            .sortedByDescending { page.lines[it].y1 }
            .take(2)

        for (i in topIndices) {
            val line = page.lines[i]
            val yRatio = ((line.y0 + line.y1) * 0.5f) / page.height
            candidates.add(
                MarginCandidate(
                    pageNumber = page.pageNumber,
                    lineIndex = i,
                    rawText = line.text.trim(),
                    normText = normalizeMarginText(line.text),
                    isTop = true,
                    yRatio = yRatio,
                    yBucket = (yRatio * 25f).roundToInt(),
                ),
            )
        }
        for (i in bottomIndices) {
            if (i in topIndices) continue
            val line = page.lines[i]
            val yRatio = ((line.y0 + line.y1) * 0.5f) / page.height
            candidates.add(
                MarginCandidate(
                    pageNumber = page.pageNumber,
                    lineIndex = i,
                    rawText = line.text.trim(),
                    normText = normalizeMarginText(line.text),
                    isTop = false,
                    yRatio = yRatio,
                    yBucket = (yRatio * 25f).roundToInt(),
                ),
            )
        }
    }

    val stripped = HashMap<Int, MutableSet<Int>>()
    fun markStripped(pageNumber: Int, lineIndex: Int) {
        stripped.getOrPut(pageNumber) { HashSet() }.add(lineIndex)
    }

    // Rule A: Repeating headers / footers at consistent vertical position across >= 3 pages.
    if (textPageCount >= 3) {
        val globalThreshold = maxOf(3, textPageCount / 10)
        val grouped = candidates
            .filter { it.normText.isNotEmpty() && it.normText != "#" }
            .groupBy { it.isTop to it.normText }
        for ((_, group) in grouped) {
            val distinctPages = group.map { it.pageNumber }.distinct().sorted()
            if (distinctPages.size < 3) continue
            val dominantBucket = group.groupingBy { it.yBucket }.eachCount().maxBy { it.value }.key
            val aligned = group.filter { abs(it.yBucket - dominantBucket) <= 1 }
            val alignedPages = aligned.map { it.pageNumber }.distinct().sorted()
            if (alignedPages.size < 3) continue
            val exactCounts = aligned.groupingBy { it.rawText }.eachCount()
            val qualifiesGlobal = alignedPages.size >= globalThreshold
            val localQualifyingPages = if (qualifiesGlobal) {
                emptySet()
            } else {
                localClusterPages(alignedPages)
            }

            for (candidate in aligned) {
                val endsLikeSentence = candidate.rawText.lastOrNull() in SENTENCE_END_CHARS
                if (endsLikeSentence && (exactCounts[candidate.rawText] ?: 0) < 4) continue
                if (qualifiesGlobal || candidate.pageNumber in localQualifyingPages) {
                    markStripped(candidate.pageNumber, candidate.lineIndex)
                }
            }
        }
    }

    // Rule B: Standalone page numbers in top/bottom margins.
    for (isTop in listOf(true, false)) {
        val sideCandidates = candidates.filter { it.isTop == isTop }
        // Explicit / decorated page labels (e.g. "第 12 页", "Page 12", "- 12 -", "12/300").
        val explicitMatches = sideCandidates.filter { candidate ->
            val strictEdge = if (isTop) candidate.yRatio <= STRICT_TOP_PAGE_NUM_RATIO
            else candidate.yRatio >= STRICT_BOTTOM_PAGE_NUM_RATIO
            if (!strictEdge) return@filter false
            EXPLICIT_PAGE_LABEL.matches(candidate.rawText) ||
                (textPageCount >= 2 && DECORATED_PAGE_NUM.matches(candidate.rawText))
        }
        for (candidate in explicitMatches) {
            markStripped(candidate.pageNumber, candidate.lineIndex)
        }

        // Bare digits or front-matter Roman numerals: strip only when monotonically tracking pageNumber.
        val bareEntries = sideCandidates
            .filter { candidate ->
                val strictEdge = if (isTop) candidate.yRatio <= STRICT_TOP_PAGE_NUM_RATIO
                else candidate.yRatio >= STRICT_BOTTOM_PAGE_NUM_RATIO
                strictEdge && candidate.lineIndex !in stripped[candidate.pageNumber].orEmpty()
            }
            .mapNotNull { candidate ->
                parseBarePageNumber(candidate.rawText, candidate.pageNumber)?.let { num -> candidate to num }
            }
            .sortedBy { it.first.pageNumber }

        if (bareEntries.size >= 3) {
            var lockstepPairs = 0
            var totalPairs = 0
            val confirmed = HashSet<Int>()
            for (i in 0 until bareEntries.size - 1) {
                val (c1, n1) = bareEntries[i]
                val (c2, n2) = bareEntries[i + 1]
                val dp = c2.pageNumber - c1.pageNumber
                if (dp <= 0) continue
                totalPairs++
                val dn = n2 - n1
                if (dn > 0 && abs(dn - dp) <= 2) {
                    lockstepPairs++
                    confirmed.add(i)
                    confirmed.add(i + 1)
                }
            }
            if (totalPairs > 0 && lockstepPairs * 5 >= totalPairs * 3) {
                for (i in confirmed) {
                    val (candidate, _) = bareEntries[i]
                    markStripped(candidate.pageNumber, candidate.lineIndex)
                }
            }
        }
    }

    return stripped
}

/**
 * Returns every page in sorted [sortedPages] that has at least 3 pages (including itself)
 * within `abs(other - page) <= 10`, in O(P) time via a two-pointer sliding window.
 */
private fun localClusterPages(sortedPages: List<Int>): Set<Int> {
    val result = HashSet<Int>()
    val n = sortedPages.size
    var left = 0
    var right = 0
    for (i in 0 until n) {
        val page = sortedPages[i]
        while (page - sortedPages[left] > 10) left++
        while (right < n && sortedPages[right] - page <= 10) right++
        if (right - left >= 3) {
            result.add(page)
        }
    }
    return result
}

private fun normalizeMarginText(raw: String): String {
    val collapsed = raw.trim().replace(MULTI_SPACE, " ")
    val masked = collapsed.replace(MARGIN_DIGIT_RUN, "#")
    return masked.replace(MARGIN_EDGE_DECOR, "").trim()
}

private fun parseBarePageNumber(text: String, pageNumber: Int): Int? {
    BARE_DIGITS.matchEntire(text)?.let { match ->
        return match.groupValues[1].toIntOrNull()
    }
    if (pageNumber <= 30 && BARE_ROMAN.matches(text)) {
        return parseRomanNumeral(text)
    }
    return null
}

private fun parseRomanNumeral(raw: String): Int? {
    val s = raw.lowercase()
    var total = 0
    var prev = 0
    for (i in s.lastIndex downTo 0) {
        val value = when (s[i]) {
            'i' -> 1
            'v' -> 5
            'x' -> 10
            'l' -> 50
            'c' -> 100
            'd' -> 500
            'm' -> 1000
            else -> return null
        }
        if (value < prev) total -= value else total += value
        prev = value
    }
    return total.takeIf { it in 1..200 }
}

private fun preparePage(
    raw: RawPage,
    strippedIndices: Set<Int>,
    docBodyFontSize: Float,
): PreparedPage {
    if (raw.overrideText != null) {
        val body = raw.overrideText
        val chars = body.count { !it.isWhitespace() }
        return PreparedPage(
            pageNumber = raw.pageNumber,
            kind = if (chars == 0) BookPageKind.BLANK else BookPageKind.TEXT,
            body = body,
            textChars = chars,
            garbledChars = 0,
            droppedGarbled = false,
            hasImages = false,
            imageCoverage = 0f,
            isOverride = true,
            lineOffsets = emptyList(),
            firstLine = null,
            lastLine = null,
            bodyLeft = 0f,
            bodyRight = 0f,
            bodyFontSize = docBodyFontSize,
        )
    }

    val kept = raw.lines.filterIndexed { idx, _ -> idx !in strippedIndices }
    val keptNormal = kept.sumOf { it.normalChars }
    val keptGarbled = kept.sumOf { it.garbledChars }
    val hasSignificantScan = raw.imageCoverage >= MIN_OCR_IMAGE_COVERAGE || raw.hasLargeImage || raw.hasOutlinedVectors
    val isMixedImage = raw.imageCoverage >= MIXED_IMAGE_COVERAGE || raw.hasLargeImage

    if (kept.isEmpty() || (keptNormal == 0 && keptGarbled == 0)) {
        val kind = if (hasSignificantScan) BookPageKind.NEEDS_OCR else BookPageKind.BLANK
        return PreparedPage(
            pageNumber = raw.pageNumber,
            kind = kind,
            body = "",
            textChars = 0,
            garbledChars = 0,
            droppedGarbled = false,
            hasImages = raw.hasImages,
            imageCoverage = raw.imageCoverage,
            isOverride = false,
            lineOffsets = emptyList(),
            firstLine = null,
            lastLine = null,
            bodyLeft = 0f,
            bodyRight = 0f,
            bodyFontSize = docBodyFontSize,
        )
    }

    val totalKept = keptNormal + keptGarbled
    val garbledRatio = keptGarbled.toFloat() / totalKept.coerceAtLeast(1)
    val heavilyGarbled = (keptNormal == 0 && keptGarbled > 0) || (keptGarbled >= 10 && garbledRatio >= 0.40f)
    if (heavilyGarbled) {
        return PreparedPage(
            pageNumber = raw.pageNumber,
            kind = BookPageKind.GARBLED,
            body = "",
            textChars = 0,
            garbledChars = keptGarbled,
            droppedGarbled = true,
            hasImages = raw.hasImages,
            imageCoverage = raw.imageCoverage,
            isOverride = false,
            lineOffsets = emptyList(),
            firstLine = null,
            lastLine = null,
            bodyLeft = 0f,
            bodyRight = 0f,
            bodyFontSize = docBodyFontSize,
        )
    }

    val geometry = measurePageGeometry(kept, docBodyFontSize)
    val lineOffsets = ArrayList<Pair<Float, Int>>(kept.size)
    val body = unwrapLines(kept, geometry, lineOffsets)
    val bodyChars = body.count { !it.isWhitespace() }

    val kind = when {
        bodyChars == 0 -> if (hasSignificantScan) BookPageKind.NEEDS_OCR else BookPageKind.BLANK
        keptGarbled >= 3 && garbledRatio >= 0.12f -> BookPageKind.GARBLED
        isMixedImage -> BookPageKind.MIXED
        else -> BookPageKind.TEXT
    }

    return PreparedPage(
        pageNumber = raw.pageNumber,
        kind = kind,
        body = body,
        textChars = bodyChars,
        garbledChars = keptGarbled,
        droppedGarbled = false,
        hasImages = raw.hasImages,
        imageCoverage = raw.imageCoverage,
        isOverride = false,
        lineOffsets = lineOffsets,
        firstLine = kept.firstOrNull(),
        lastLine = kept.lastOrNull(),
        bodyLeft = geometry.bodyLeft,
        bodyRight = geometry.bodyRight,
        bodyFontSize = geometry.bodyFontSize,
    )
}

private class PageGeometry(
    val bodyFontSize: Float,
    val lineHeight: Float,
    val bodyLeft: Float,
    val bodyRight: Float,
)

private fun measurePageGeometry(lines: List<RawLine>, fallbackFontSize: Float): PageGeometry {
    val horizontal = lines.filter { it.wmode == 0 && it.normalChars >= 2 }
    val sample = if (horizontal.isNotEmpty()) horizontal else lines
    val fontSize = medianFloat(sample.map { it.fontSize }, fallback = fallbackFontSize)
    val lefts = sample.map { it.x0 }.sorted()
    val rights = sample.map { it.x1 }.sorted()
    val bodyLeft = percentileFloat(lefts, 0.15f, fallback = 0f)
    val bodyRight = percentileFloat(rights, 0.85f, fallback = 0f)

    val steps = ArrayList<Float>()
    for (i in 0 until lines.size - 1) {
        val a = lines[i]
        val b = lines[i + 1]
        if (a.wmode == 0 && b.wmode == 0 && a.blockIndex == b.blockIndex) {
            val dy = b.y0 - a.y0
            if (dy > fontSize * 0.6f && dy < fontSize * 3.0f) steps.add(dy)
        }
    }
    val lineHeight = medianFloat(steps, fallback = fontSize * 1.4f)
    return PageGeometry(fontSize, lineHeight, bodyLeft, bodyRight)
}

private fun unwrapLines(
    lines: List<RawLine>,
    geometry: PageGeometry,
    lineOffsetsOut: MutableList<Pair<Float, Int>>,
): String {
    val out = StringBuilder()
    var prev: RawLine? = null
    for (line in lines) {
        val text = line.text
        if (text.isEmpty()) continue
        if (prev == null) {
            lineOffsetsOut.add(line.y0 to 0)
            out.append(text)
            prev = line
            continue
        }
        val join = intraPageJoin(prev, line, geometry)
        when (join) {
            JoinMode.BREAK -> {
                out.append('\n')
                lineOffsetsOut.add(line.y0 to out.length)
                out.append(text)
            }
            JoinMode.HYPHEN -> {
                if (out.isNotEmpty() && out.last() == '-') out.setLength(out.length - 1)
                lineOffsetsOut.add(line.y0 to out.length)
                out.append(text)
            }
            JoinMode.DIRECT -> {
                lineOffsetsOut.add(line.y0 to out.length)
                out.append(text)
            }
            JoinMode.SPACE -> {
                out.append(' ')
                lineOffsetsOut.add(line.y0 to out.length)
                out.append(text)
            }
        }
        prev = line
    }
    return out.toString()
}

private enum class JoinMode { BREAK, HYPHEN, DIRECT, SPACE }

private fun intraPageJoin(prev: RawLine, curr: RawLine, g: PageGeometry): JoinMode {
    if (prev.wmode != curr.wmode) return JoinMode.BREAK
    if (prev.wmode != 0) return JoinMode.BREAK

    // Column jump or large vertical paragraph gap.
    val dy = curr.y0 - prev.y0
    if (dy < -g.bodyFontSize * 0.5f || dy > g.lineHeight * 1.48f) return JoinMode.BREAK

    // Font size change (heading / subheading / footnote boundary).
    if (abs(prev.fontSize - curr.fontSize) > maxOf(1.2f, g.bodyFontSize * 0.15f)) return JoinMode.BREAK

    val prevTrim = prev.text.trimEnd()
    val currTrim = curr.text.trimStart()
    if (prevTrim.isEmpty() || currTrim.isEmpty()) return JoinMode.BREAK

    // Explicit indentation or paragraph-start cues on current line.
    if (curr.text.startsWith('　') || curr.text.startsWith("  ")) return JoinMode.BREAK
    val indentDelta = curr.x0 - g.bodyLeft
    if (indentDelta >= g.bodyFontSize * 1.1f && curr.x0 > prev.x0 + g.bodyFontSize * 0.5f) {
        return JoinMode.BREAK
    }
    if (LIST_ITEM_PREFIX.containsMatchIn(currTrim)) return JoinMode.BREAK

    // Dialogue speaker switch.
    val prevLast = prevTrim.last()
    val currFirst = currTrim.first()
    if (prevLast in CLOSE_QUOTE_CHARS && currFirst in OPEN_QUOTE_CHARS) return JoinMode.BREAK

    // Heading-like lines stay on their own line.
    if (prev.fontSize >= g.bodyFontSize * 1.25f || curr.fontSize >= g.bodyFontSize * 1.25f) {
        return JoinMode.BREAK
    }
    if (looksLikeHeadingLine(prevTrim) || looksLikeHeadingLine(currTrim)) return JoinMode.BREAK

    // Short previous line that stopped well short of the right margin -> paragraph/dialogue end.
    val bodyWidth = g.bodyRight - g.bodyLeft
    if (bodyWidth > g.bodyFontSize * 8f) {
        val rightGap = g.bodyRight - prev.x1
        if (rightGap > g.bodyFontSize * 2.2f) {
            // Allow English/Latin wrap when the next line's first word was too wide for the gap.
            val nextWordWidth = estimateLeadingLatinWordWidth(currTrim, g.bodyFontSize)
            val fitsInGap = nextWordWidth == 0f || nextWordWidth + g.bodyFontSize * 0.5f < rightGap
            if (fitsInGap || prevLast in SENTENCE_END_CHARS) {
                return JoinMode.BREAK
            }
        }
    }

    // Separate text block ending with sentence punctuation -> keep paragraph break.
    if (prev.blockIndex != curr.blockIndex && prevLast in SENTENCE_END_CHARS) {
        return JoinMode.BREAK
    }

    // Hyphenated Latin word across line wrap.
    if (prevTrim.length >= 2 && prevLast == '-' && prevTrim[prevTrim.length - 2].isAsciiLetter() && currFirst in 'a'..'z') {
        return JoinMode.HYPHEN
    }

    return if (isCjkBoundary(prevLast) || isCjkBoundary(currFirst)) JoinMode.DIRECT else JoinMode.SPACE
}

private fun crossPageJoinSeparator(prev: PreparedPage, next: PreparedPage): String {
    val prevLine = prev.lastLine ?: return "\n"
    val nextLine = next.firstLine ?: return "\n"
    if (prevLine.wmode != 0 || nextLine.wmode != 0) return "\n"
    if (abs(prevLine.fontSize - nextLine.fontSize) > maxOf(1.2f, prev.bodyFontSize * 0.15f)) return "\n"
    val prevTrim = prevLine.text.trimEnd()
    val nextTrim = nextLine.text.trimStart()
    if (prevTrim.isEmpty() || nextTrim.isEmpty()) return "\n"

    val prevLast = prevTrim.last()
    val nextFirst = nextTrim.first()
    if (prevLast in SENTENCE_END_CHARS || prevLast == '-') return "\n"
    if (nextLine.text.startsWith('　') || nextLine.text.startsWith("  ")) return "\n"
    if (nextLine.x0 - next.bodyLeft >= next.bodyFontSize * 1.1f) return "\n"
    if (LIST_ITEM_PREFIX.containsMatchIn(nextTrim)) return "\n"
    if (looksLikeHeadingLine(prevTrim) || looksLikeHeadingLine(nextTrim)) return "\n"

    val bodyWidth = prev.bodyRight - prev.bodyLeft
    if (bodyWidth <= prev.bodyFontSize * 8f) return "\n"
    if (prev.bodyRight - prevLine.x1 > prev.bodyFontSize * 2.0f) return "\n"

    return if (isCjkBoundary(prevLast) || isCjkBoundary(nextFirst)) "" else " "
}

private fun looksLikeHeadingLine(line: String): Boolean {
    if (line.length > 48) return false
    return isChapterTitleLine(line)
}

private fun estimateLeadingLatinWordWidth(line: String, fontSize: Float): Float {
    var len = 0
    while (len < line.length && !line[len].isWhitespace() && !isCjkBoundary(line[len])) len++
    return if (len == 0) 0f else len * fontSize * 0.52f
}

private fun isCjkBoundary(ch: Char): Boolean = ch.code in 0x2E80..0x9FFF ||
    ch.code in 0xF900..0xFAFF ||
    ch.code in 0xFF00..0xFFEF ||
    ch.isSurrogate() ||
    ch in "“”‘’…—《》「」『』【】、，。！？；："

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun isPrivateUse(codePoint: Int): Boolean = codePoint in 0xE000..0xF8FF ||
    codePoint in 0xF0000..0xFFFFD ||
    codePoint in 0x100000..0x10FFFD

private fun normalizeOverrideText(raw: String): String {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        when (val ch = raw[i]) {
            '\r' -> if (i + 1 >= raw.length || raw[i + 1] != '\n') out.append('\n')
            '\uFEFF', '\u0000' -> Unit
            else -> out.append(ch)
        }
        i++
    }
    return out.toString().trim('\n')
}

private fun snapSurrogate(text: String, offset: Int): Int {
    val clamped = offset.coerceIn(0, text.length)
    return if (clamped in 1 until text.length && text[clamped - 1].isHighSurrogate() && text[clamped].isLowSurrogate()) {
        clamped - 1
    } else {
        clamped
    }
}

private fun medianFloat(values: List<Float>, fallback: Float): Float {
    if (values.isEmpty()) return fallback
    val sorted = values.sorted()
    return sorted[sorted.size / 2]
}

private fun percentileFloat(sorted: List<Float>, fraction: Float, fallback: Float): Float {
    if (sorted.isEmpty()) return fallback
    val index = ((sorted.size - 1) * fraction).roundToInt().coerceIn(0, sorted.lastIndex)
    return sorted[index]
}
