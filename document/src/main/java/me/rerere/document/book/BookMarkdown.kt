package me.rerere.document.book

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Metadata of one section written to reversible Markdown. */
data class BookMarkdownSection(
    val title: String,
    val level: Int,
    val kind: BookSectionKind = BookSectionKind.BODY,
)

/**
 * Reversible Markdown writer and reader for books.
 *
 * Output is readable CommonMark with invisible HTML comment markers (`rikkihub:book-md v1`) so
 * re-importing via [BookReader] recovers exact section boundaries, hierarchy, renamed titles,
 * original characters, and paragraph breaks. External `.md` files without the version marker return
 * null from [readOrNull] and keep existing plain-Markdown behavior.
 */
object BookMarkdown {
    const val FORMAT_VERSION: Int = 1

    private const val HEADER_PREFIX = "<!-- rikkihub:book-md "
    private const val COMMENT_SUFFIX = " -->"
    private const val SECTION_PREFIX = "<!-- rk:s "
    private const val GAP_PREFIX = "<!-- rk:nl "
    private const val TRAIL_PREFIX = "<!-- rk:t "
    private const val VERSION_TOKEN = "v1"
    private const val MAX_FOLDED_PADDING = 64
    private const val DETECT_SAMPLE_LIMIT = 32 * 1024

    private val ATX_HEADING = Regex("""(#{1,6})(?: (.*))?""")

    fun isRikkiMarkdown(text: String): Boolean {
        val end = text.indexOf('\n').let { if (it < 0) text.length else it }
        return parseHeader(text.substring(0, end)) != null
    }

    /** Recommends `1` or `2` for [write]'s `defaultNewlines` from a text sample. */
    fun detectDefaultNewlines(sample: CharSequence): Int {
        var singleGaps = 0
        var doubleGaps = 0
        var seenContent = false
        var newlines = 0
        var index = 0
        val limit = minOf(sample.length, DETECT_SAMPLE_LIMIT)
        while (index < limit) {
            val c = sample[index]
            if (c == '\r' || c == '\n') {
                if (c == '\r' && index + 1 < limit && sample[index + 1] == '\n') index++
                if (seenContent) newlines++
            } else {
                if (seenContent && newlines > 0) {
                    when (newlines) {
                        1 -> singleGaps++
                        2 -> doubleGaps++
                    }
                    newlines = 0
                }
                seenContent = true
            }
            index++
        }
        return if (doubleGaps > singleGaps) 2 else 1
    }

    /**
     * Streams a book to [out] one section at a time in bounded memory.
     * [streamSection] delivers each section's raw UTF-16 text in arbitrary chunks to [sink].
     */
    fun write(
        title: String,
        author: String = "",
        sections: List<BookMarkdownSection>,
        out: Appendable,
        defaultNewlines: Int = 1,
        streamSection: (index: Int, sink: (CharSequence) -> Unit) -> Unit,
    ) {
        val defaultNl = if (defaultNewlines == 2) 2 else 1
        val bookTitle = sanitizeSingleLine(title).trim()
        val bookAuthor = sanitizeSingleLine(author).trim()
        val hasTitleHeading = bookTitle.isNotEmpty()

        out.append(HEADER_PREFIX)
        out.append(VERSION_TOKEN)
        out.append(" nl=").append(defaultNl.toString())
        out.append(" th=").append(if (hasTitleHeading) "1" else "0")
        if (bookAuthor.isNotEmpty()) {
            out.append(" author=").append(percentEncode(bookAuthor))
        }
        out.append(COMMENT_SUFFIX)

        if (hasTitleHeading) {
            out.append('\n')
            out.append("# ")
            escapeHeading(bookTitle, out)
        }

        if (sections.isEmpty()) {
            out.append('\n')
            return
        }

        val minLevel = sections.minOf { it.level }
        val headingOffset = if (hasTitleHeading) 1 else 0
        for (index in sections.indices) {
            val section = sections[index]
            val normalizedLevel = (section.level - minLevel + 1).coerceAtLeast(1)
            val safeTitle = sanitizeSingleLine(section.title)
            out.append("\n\n")
            val writer = SectionStreamWriter(
                title = safeTitle,
                level = normalizedLevel,
                headingHashes = (normalizedLevel + headingOffset).coerceIn(1, 6),
                kind = section.kind,
                defaultNl = defaultNl,
                out = out,
            )
            streamSection(index) { chunk -> writer.feed(chunk) }
            writer.finish()
        }
        out.append('\n')
    }

    fun write(book: BookText, out: Appendable) {
        val sample = if (book.text.length <= DETECT_SAMPLE_LIMIT) {
            book.text
        } else {
            book.text.subSequence(0, DETECT_SAMPLE_LIMIT)
        }
        val sections = book.sections.map { BookMarkdownSection(it.title, it.level, it.kind) }
        write(
            title = book.title,
            author = book.author,
            sections = sections,
            out = out,
            defaultNewlines = detectDefaultNewlines(sample),
        ) { index, sink ->
            val section = book.sections[index]
            if (section.end > section.start) {
                sink(book.text.subSequence(section.start, section.end))
            }
        }
    }

    fun toMarkdown(book: BookText): String = StringBuilder(book.text.length + book.sections.size * 32)
        .also { write(book, it) }
        .toString()

    /**
     * Parses [decoded] if it carries a supported `rikkihub:book-md` version marker and at least one
     * section marker; returns null for ordinary external `.md` files.
     */
    fun readOrNull(decoded: String, charset: String? = null): BookText? {
        if (decoded.isEmpty()) return null
        val firstNl = decoded.indexOf('\n')
        val firstLine = if (firstNl < 0) decoded else decoded.substring(0, firstNl)
        val header = parseHeader(firstLine) ?: return null

        var bookTitle = ""
        var seenBookTitle = !header.hasTitleHeading
        val out = StringBuilder(decoded.length)
        val rawSections = ArrayList<BookSection>()
        var current: PendingSection? = null

        fun flushCurrent(): Boolean {
            val pending = current ?: return true
            current = null
            if (pending.expectingHeading || pending.explicitGap != null) return false
            val start = out.length
            if (pending.folded) {
                out.append(pending.leadPrefix)
                out.append(pending.title)
                out.append(pending.leadSuffix)
                repeat(pending.titleGap ?: header.defaultNl) { out.append('\n') }
            } else if (!pending.hasBodyLines) {
                repeat(pending.leadNl) { out.append('\n') }
            }
            if (pending.hasBodyLines) {
                if (!pending.folded) repeat(pending.leadNl) { out.append('\n') }
                pending.pendingRawLine?.let { last ->
                    pending.bodyOut.append(unescapeLine(last))
                }
                out.append(pending.bodyOut)
                val trailNl = pending.explicitTrailNl ?: header.defaultNl
                repeat(trailNl) { out.append('\n') }
            }
            rawSections.add(
                BookSection(
                    title = pending.title,
                    level = pending.level,
                    start = start,
                    end = out.length,
                    kind = pending.kind,
                ),
            )
            return true
        }

        if (firstNl >= 0) {
            var pos = firstNl + 1
            while (pos < decoded.length) {
                val nl = decoded.indexOf('\n', pos)
                val lineEnd = if (nl < 0) decoded.length else nl
                val line = decoded.substring(pos, lineEnd)
                pos = if (nl < 0) decoded.length else nl + 1

                if (line.isEmpty()) {
                    current?.let { section ->
                        if (section.hasBodyLines) section.blankLinesSinceLastBody++
                    }
                    continue
                }

                parseSectionMarker(line)?.let { marker ->
                    if (!seenBookTitle || !flushCurrent()) return null
                    current = PendingSection(marker)
                    continue
                }

                parseGapMarker(line)?.let { gap ->
                    val section = current ?: return null
                    if (section.expectingHeading || !section.hasBodyLines || section.explicitGap != null || section.explicitTrailNl != null) {
                        return null
                    }
                    section.explicitGap = gap
                    continue
                }

                parseTrailMarker(line)?.let { trail ->
                    val section = current ?: return null
                    if (section.expectingHeading || !section.hasBodyLines || section.explicitGap != null || section.explicitTrailNl != null) {
                        return null
                    }
                    section.explicitTrailNl = trail
                    continue
                }

                if (containsUnescapedRikkiMarker(line)) return null

                val active = current
                if (active == null) {
                    if (!seenBookTitle) {
                        val heading = ATX_HEADING.matchEntire(line)
                        if (heading != null && heading.groupValues[1].length == 1 && heading.groupValues[2].isNotBlank()) {
                            bookTitle = unescapeLine(heading.groupValues[2])
                            seenBookTitle = true
                            continue
                        }
                    }
                    return null
                }

                if (active.expectingHeading) {
                    val heading = ATX_HEADING.matchEntire(line)
                    if (heading != null && heading.groupValues[2].isNotBlank()) {
                        active.title = unescapeLine(heading.groupValues[2])
                        active.expectingHeading = false
                        continue
                    }
                    return null
                }

                // A user editing an exported file may insert a raw ATX heading without a marker;
                // body lines always escape literal '#', so an unescaped heading starts a section.
                if (active.openFence == null) {
                    val insertedHeading = ATX_HEADING.matchEntire(line)
                    if (insertedHeading != null && insertedHeading.groupValues[2].isNotBlank()) {
                        if (!flushCurrent()) return null
                        val headingOffset = if (header.hasTitleHeading) 1 else 0
                        val level = (insertedHeading.groupValues[1].length - headingOffset).coerceAtLeast(1)
                        current = PendingSection(
                            SectionMarker(
                                level = level,
                                kind = BookSectionKind.BODY,
                                folded = true,
                                untitled = false,
                                titleGap = header.defaultNl,
                                leadNl = 0,
                                leadPrefix = "",
                                leadSuffix = "",
                            ),
                        ).apply {
                            title = unescapeLine(insertedHeading.groupValues[2])
                            expectingHeading = false
                        }
                        continue
                    }
                }

                if (active.explicitTrailNl != null) return null

                updateFenceState(active, line)

                if (!active.hasBodyLines) {
                    active.hasBodyLines = true
                    active.pendingRawLine = line
                    active.blankLinesSinceLastBody = 0
                    active.explicitGap = null
                } else {
                    val prev = active.pendingRawLine!!
                    val hardBreak = active.blankLinesSinceLastBody == 0 && active.explicitGap == null
                    val prevClean = if (hardBreak && hasOddTrailingBackslashes(prev)) {
                        prev.substring(0, prev.length - 1)
                    } else {
                        prev
                    }
                    val gap = when {
                        active.explicitGap != null -> active.explicitGap!!
                        active.blankLinesSinceLastBody == 0 -> 1
                        else -> header.defaultNl
                    }
                    active.bodyOut.append(unescapeLine(prevClean))
                    repeat(gap) { active.bodyOut.append('\n') }
                    active.pendingRawLine = line
                    active.blankLinesSinceLastBody = 0
                    active.explicitGap = null
                }
            }
        }
        if (!flushCurrent()) return null

        if (rawSections.isEmpty()) return null

        val minLevel = rawSections.minOf { it.level }
        val sections = if (minLevel == 1) {
            rawSections
        } else {
            val shift = minLevel - 1
            rawSections.map { it.copy(level = (it.level - shift).coerceAtLeast(1)) }
        }
        val text = out.toString()
        val issues = scanIssues(text, sections)
        return BookText(
            format = BookFormat.MARKDOWN,
            title = bookTitle,
            author = header.author,
            text = text,
            sections = sections,
            issues = issues,
            charset = charset,
        )
    }

    private data class DocumentHeader(
        val defaultNl: Int,
        val hasTitleHeading: Boolean,
        val author: String,
    )

    private data class SectionMarker(
        val level: Int,
        val kind: BookSectionKind,
        val folded: Boolean,
        val untitled: Boolean,
        val titleGap: Int?,
        val leadNl: Int,
        val leadPrefix: String,
        val leadSuffix: String,
    )

    private class PendingSection(marker: SectionMarker) {
        val level: Int = marker.level
        val kind: BookSectionKind = marker.kind
        val folded: Boolean = marker.folded
        val titleGap: Int? = marker.titleGap
        val leadNl: Int = marker.leadNl
        val leadPrefix: String = marker.leadPrefix
        val leadSuffix: String = marker.leadSuffix

        var expectingHeading: Boolean = !marker.untitled
        var title: String = ""
        var hasBodyLines: Boolean = false
        var pendingRawLine: String? = null
        var blankLinesSinceLastBody: Int = 0
        var explicitGap: Int? = null
        var explicitTrailNl: Int? = null
        var openFence: String? = null
        val bodyOut: StringBuilder = StringBuilder()
    }

    private class SectionStreamWriter(
        private val title: String,
        private val level: Int,
        private val headingHashes: Int,
        private val kind: BookSectionKind,
        private val defaultNl: Int,
        private val out: Appendable,
    ) {
        private enum class State {
            READING_FIRST_LINE,
            COUNTING_LEAD_NL,
            COUNTING_TITLE_GAP,
            STREAMING_BODY,
        }

        private var state = if (title.isEmpty()) State.COUNTING_LEAD_NL else State.READING_FIRST_LINE
        private val headBuf = StringBuilder()
        private val lineBuf = StringBuilder()
        private var leadNl = 0
        private var titleGap = 0
        private var leadPrefix = ""
        private var leadSuffix = ""
        private var hasBodyLines = false
        private var pendingNewlines = 0
        private var pendingCr = false

        fun feed(chunk: CharSequence) {
            for (i in 0 until chunk.length) {
                val c = chunk[i]
                if (c == '\r') {
                    pendingCr = true
                    onNewline()
                } else if (c == '\n') {
                    if (pendingCr) {
                        pendingCr = false
                    } else {
                        onNewline()
                    }
                } else {
                    pendingCr = false
                    onChar(c)
                }
            }
        }

        fun finish() {
            when (state) {
                State.READING_FIRST_LINE -> {
                    if (headBuf.isEmpty()) {
                        emitSectionHeader(folded = false, titleGap = null, leadNl = 0)
                    } else {
                        val matched = matchFoldedTitle(headBuf, title)
                        if (matched != null) {
                            leadPrefix = matched.first
                            leadSuffix = matched.second
                            emitSectionHeader(folded = true, titleGap = 0, leadNl = 0)
                        } else {
                            emitSectionHeader(folded = false, titleGap = null, leadNl = 0)
                            emitBodyLine(headBuf)
                            pendingNewlines = 0
                        }
                    }
                }
                State.COUNTING_LEAD_NL -> {
                    emitSectionHeader(folded = false, titleGap = null, leadNl = leadNl)
                }
                State.COUNTING_TITLE_GAP -> {
                    emitSectionHeader(folded = true, titleGap = titleGap, leadNl = 0)
                }
                State.STREAMING_BODY -> {
                    if (lineBuf.isNotEmpty()) {
                        emitBodyLine(lineBuf)
                        lineBuf.setLength(0)
                        pendingNewlines = 0
                    }
                }
            }
            if (hasBodyLines && pendingNewlines != defaultNl) {
                out.append("\n\n").append(TRAIL_PREFIX).append(pendingNewlines.toString()).append(COMMENT_SUFFIX)
            }
        }

        private fun onChar(c: Char) {
            when (state) {
                State.READING_FIRST_LINE -> {
                    headBuf.append(c)
                    if (headBuf.length > title.length + MAX_FOLDED_PADDING) {
                        emitSectionHeader(folded = false, titleGap = null, leadNl = 0)
                        lineBuf.append(headBuf)
                        headBuf.setLength(0)
                        state = State.STREAMING_BODY
                    }
                }
                State.COUNTING_LEAD_NL -> {
                    emitSectionHeader(folded = false, titleGap = null, leadNl = leadNl)
                    lineBuf.append(c)
                    state = State.STREAMING_BODY
                }
                State.COUNTING_TITLE_GAP -> {
                    emitSectionHeader(folded = true, titleGap = titleGap, leadNl = 0)
                    lineBuf.append(c)
                    state = State.STREAMING_BODY
                }
                State.STREAMING_BODY -> {
                    lineBuf.append(c)
                }
            }
        }

        private fun onNewline() {
            when (state) {
                State.READING_FIRST_LINE -> {
                    if (headBuf.isEmpty()) {
                        leadNl = 1
                        state = State.COUNTING_LEAD_NL
                    } else {
                        val matched = matchFoldedTitle(headBuf, title)
                        if (matched != null) {
                            leadPrefix = matched.first
                            leadSuffix = matched.second
                            headBuf.setLength(0)
                            titleGap = 1
                            state = State.COUNTING_TITLE_GAP
                        } else {
                            emitSectionHeader(folded = false, titleGap = null, leadNl = 0)
                            emitBodyLine(headBuf)
                            headBuf.setLength(0)
                            pendingNewlines = 1
                            state = State.STREAMING_BODY
                        }
                    }
                }
                State.COUNTING_LEAD_NL -> {
                    leadNl++
                }
                State.COUNTING_TITLE_GAP -> {
                    titleGap++
                }
                State.STREAMING_BODY -> {
                    if (lineBuf.isNotEmpty()) {
                        emitBodyLine(lineBuf)
                        lineBuf.setLength(0)
                        pendingNewlines = 1
                    } else {
                        pendingNewlines++
                    }
                }
            }
        }

        private fun emitSectionHeader(folded: Boolean, titleGap: Int?, leadNl: Int) {
            out.append(SECTION_PREFIX)
            out.append("l=").append(level.toString())
            if (kind == BookSectionKind.SUPPLEMENT) out.append(" k=sup")
            if (title.isEmpty()) out.append(" u=1")
            if (folded) {
                out.append(" h=1")
                if (titleGap != null && titleGap != defaultNl) {
                    out.append(" tg=").append(titleGap.toString())
                }
                if (leadPrefix.isNotEmpty()) {
                    out.append(" lp=").append(percentEncode(leadPrefix))
                }
                if (leadSuffix.isNotEmpty()) {
                    out.append(" ls=").append(percentEncode(leadSuffix))
                }
            } else if (leadNl > 0) {
                out.append(" ln=").append(leadNl.toString())
            }
            out.append(COMMENT_SUFFIX)
            if (title.isNotEmpty()) {
                out.append('\n')
                repeat(headingHashes) { out.append('#') }
                out.append(' ')
                escapeHeading(title, out)
            }
        }

        private fun emitBodyLine(line: CharSequence) {
            if (!hasBodyLines) {
                out.append("\n\n")
                escapeLine(line, out)
                hasBodyLines = true
            } else {
                when {
                    pendingNewlines == defaultNl -> out.append("\n\n")
                    defaultNl == 2 && pendingNewlines == 1 -> out.append("\\\n")
                    else -> out.append("\n\n").append(GAP_PREFIX).append(pendingNewlines.toString()).append(COMMENT_SUFFIX).append("\n\n")
                }
                escapeLine(line, out)
                pendingNewlines = 0
            }
        }
    }

    private fun matchFoldedTitle(line: CharSequence, title: String): Pair<String, String>? {
        var start = 0
        var end = line.length
        while (start < end && isHorizontalSpace(line[start])) start++
        while (end > start && isHorizontalSpace(line[end - 1])) end--
        if (end - start != title.length) return null
        for (i in title.indices) {
            if (line[start + i] != title[i]) return null
        }
        return line.substring(0, start) to line.substring(end, line.length)
    }

    private fun isHorizontalSpace(c: Char): Boolean = c == ' ' || c == '\t' || c == '　' || c == '\u00A0'

    private fun sanitizeSingleLine(value: String): String =
        if ('\n' !in value && '\r' !in value) value else value.replace('\r', ' ').replace('\n', ' ')

    private fun parseHeader(line: String): DocumentHeader? {
        if (!line.startsWith(HEADER_PREFIX) || !line.endsWith(COMMENT_SUFFIX)) return null
        val inner = line.substring(HEADER_PREFIX.length, line.length - COMMENT_SUFFIX.length).trim()
        if (inner.isEmpty() || "-->" in inner) return null
        val parts = inner.split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts[0] != VERSION_TOKEN) return null
        var seenMask = 0
        var defaultNl = 1
        var hasTitleHeading = false
        var author = ""
        for (i in 1 until parts.size) {
            val eq = parts[i].indexOf('=')
            if (eq <= 0) return null
            val key = parts[i].substring(0, eq)
            val value = parts[i].substring(eq + 1)
            if (value.isEmpty()) return null
            val bit = when (key) {
                "nl" -> 1 shl 0
                "th" -> 1 shl 1
                "author" -> 1 shl 2
                else -> return null
            }
            if ((seenMask and bit) != 0) return null
            seenMask = seenMask or bit
            when (key) {
                "nl" -> defaultNl = parseNonNegativeInt(value)?.takeIf { it == 1 || it == 2 } ?: return null
                "th" -> hasTitleHeading = when (value) {
                    "1" -> true
                    "0" -> false
                    else -> return null
                }
                "author" -> author = percentDecode(value) ?: return null
            }
        }
        return DocumentHeader(defaultNl = defaultNl, hasTitleHeading = hasTitleHeading, author = author)
    }

    private fun parseSectionMarker(line: String): SectionMarker? {
        if (!line.startsWith(SECTION_PREFIX) || !line.endsWith(COMMENT_SUFFIX)) return null
        val inner = line.substring(SECTION_PREFIX.length, line.length - COMMENT_SUFFIX.length).trim()
        if (inner.isEmpty() || "-->" in inner) return null
        var seenMask = 0
        var level = 1
        var kind = BookSectionKind.BODY
        var folded = false
        var untitled = false
        var titleGap: Int? = null
        var leadNl = 0
        var leadPrefix = ""
        var leadSuffix = ""
        for (token in inner.split(' ')) {
            if (token.isEmpty()) continue
            val eq = token.indexOf('=')
            if (eq <= 0) return null
            val key = token.substring(0, eq)
            val value = token.substring(eq + 1)
            if (value.isEmpty()) return null
            val bit = when (key) {
                "l" -> 1 shl 0
                "k" -> 1 shl 1
                "h" -> 1 shl 2
                "u" -> 1 shl 3
                "tg" -> 1 shl 4
                "ln" -> 1 shl 5
                "lp" -> 1 shl 6
                "ls" -> 1 shl 7
                else -> return null
            }
            if ((seenMask and bit) != 0) return null
            seenMask = seenMask or bit
            when (key) {
                "l" -> level = parseNonNegativeInt(value)?.takeIf { it >= 1 } ?: return null
                "k" -> kind = when (value) {
                    "sup" -> BookSectionKind.SUPPLEMENT
                    "body" -> BookSectionKind.BODY
                    else -> return null
                }
                "h" -> folded = when (value) {
                    "1" -> true
                    "0" -> false
                    else -> return null
                }
                "u" -> untitled = when (value) {
                    "1" -> true
                    "0" -> false
                    else -> return null
                }
                "tg" -> titleGap = parseNonNegativeInt(value) ?: return null
                "ln" -> leadNl = parseNonNegativeInt(value) ?: return null
                "lp" -> leadPrefix = percentDecode(value) ?: return null
                "ls" -> leadSuffix = percentDecode(value) ?: return null
            }
        }
        val hasLevel = (seenMask and (1 shl 0)) != 0
        val hasLeadNl = (seenMask and (1 shl 5)) != 0
        val hasFoldedAttr = (seenMask and ((1 shl 4) or (1 shl 6) or (1 shl 7))) != 0
        if (!hasLevel) return null
        if (untitled && folded) return null
        if (folded && hasLeadNl) return null
        if (!folded && hasFoldedAttr) return null
        return SectionMarker(level, kind, folded, untitled, titleGap, leadNl, leadPrefix, leadSuffix)
    }

    private fun parseGapMarker(line: String): Int? {
        if (!line.startsWith(GAP_PREFIX) || !line.endsWith(COMMENT_SUFFIX)) return null
        val inner = line.substring(GAP_PREFIX.length, line.length - COMMENT_SUFFIX.length).trim()
        if ("-->" in inner) return null
        return parseNonNegativeInt(inner)?.takeIf { it >= 1 }
    }

    private fun parseTrailMarker(line: String): Int? {
        if (!line.startsWith(TRAIL_PREFIX) || !line.endsWith(COMMENT_SUFFIX)) return null
        val inner = line.substring(TRAIL_PREFIX.length, line.length - COMMENT_SUFFIX.length).trim()
        if ("-->" in inner) return null
        return parseNonNegativeInt(inner)
    }

    private fun parseNonNegativeInt(value: String): Int? {
        if (value.isEmpty() || !value.all { it in '0'..'9' }) return null
        return value.toIntOrNull()
    }

    private fun containsUnescapedRikkiMarker(line: String): Boolean {
        var idx = line.indexOf("<!--")
        while (idx >= 0) {
            var backslashes = 0
            var j = idx - 1
            while (j >= 0 && line[j] == '\\') {
                backslashes++
                j--
            }
            if ((backslashes and 1) == 0) {
                var k = idx + 4
                while (k < line.length && (line[k] == ' ' || line[k] == '\t')) k++
                if (line.startsWith("rk:", k) || line.startsWith("rikkihub:", k)) {
                    return true
                }
            }
            idx = line.indexOf("<!--", idx + 4)
        }
        return false
    }

    private fun updateFenceState(section: PendingSection, line: String) {
        val trimmed = line.trimStart()
        val open = section.openFence
        if (open != null) {
            if (trimmed.startsWith(open)) section.openFence = null
        } else if (trimmed.startsWith("```")) {
            section.openFence = "```"
        } else if (trimmed.startsWith("~~~")) {
            section.openFence = "~~~"
        }
    }

    /** CommonMark §2.4 ASCII punctuation characters (all 32). */
    private fun isAsciiPunctuation(c: Char): Boolean =
        c in '!'..'/' || c in ':'..'@' || c in '['..'`' || c in '{'..'~'

    private fun escapeHeading(title: CharSequence, out: Appendable) {
        val len = title.length
        for (i in 0 until len) {
            val c = title[i]
            if ((i == 0 || i == len - 1) && c == ' ') {
                out.append("&#32;")
            } else if ((i == 0 || i == len - 1) && c == '\t') {
                out.append("&#9;")
            } else {
                appendInlineEscaped(title, i, out)
            }
        }
    }

    private fun escapeLine(line: CharSequence, out: Appendable) {
        val len = line.length
        if (len == 0) return
        val orderedListDot = orderedListDelimiterIndex(line)
        for (i in 0 until len) {
            val c = line[i]
            when {
                i == 0 && c == ' ' -> out.append("&#32;")
                i == 0 && c == '\t' -> out.append("&#9;")
                i == 0 && (c == '-' || c == '+' || c == '=') -> out.append('\\').append(c)
                i == orderedListDot -> out.append('\\').append(c)
                else -> appendInlineEscaped(line, i, out)
            }
        }
    }

    private fun appendInlineEscaped(text: CharSequence, index: Int, out: Appendable) {
        val c = text[index]
        val next = if (index + 1 < text.length) text[index + 1] else '\u0000'
        val escape = when (c) {
            '\\', '*', '_', '`', '~', '[', ']', '<', '>', '|', '$', '^', '#' -> true
            '!' -> next == '['
            '&' -> next == '#' || next in 'a'..'z' || next in 'A'..'Z'
            ':' -> index + 2 < text.length && next == '/' && text[index + 2] == '/'
            else -> false
        }
        if (escape) out.append('\\')
        out.append(c)
    }

    /** Returns the index of `.` or `)` in a leading CommonMark ordered-list marker (`1. ` / `1)`), or -1. */
    private fun orderedListDelimiterIndex(line: CharSequence): Int {
        var i = 0
        val limit = minOf(line.length, 9)
        while (i < limit && line[i] in '0'..'9') i++
        if (i == 0 || i >= line.length) return -1
        val delim = line[i]
        if (delim != '.' && delim != ')') return -1
        val after = i + 1
        return if (after == line.length || line[after] == ' ' || line[after] == '\t') i else -1
    }

    private fun unescapeLine(encoded: String): String {
        val len = encoded.length
        val out = StringBuilder(len)
        var i = 0
        while (i < len) {
            val c = encoded[i]
            if (c == '\\' && i + 1 < len && isAsciiPunctuation(encoded[i + 1])) {
                out.append(encoded[i + 1])
                i += 2
            } else if (c == '&' && encoded.startsWith("&#32;", i)) {
                out.append(' ')
                i += 5
            } else if (c == '&' && encoded.startsWith("&#9;", i)) {
                out.append('\t')
                i += 4
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun hasOddTrailingBackslashes(line: String): Boolean {
        var count = 0
        var i = line.length - 1
        while (i >= 0 && line[i] == '\\') {
            count++
            i--
        }
        return (count and 1) == 1
    }

    private fun percentEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            if (b in 'a'.code..'z'.code || b in 'A'.code..'Z'.code || b in '0'.code..'9'.code || b == '_'.code || b == '.'.code) {
                out.append(b.toChar())
            } else {
                out.append('%')
                out.append(HEX[b ushr 4])
                out.append(HEX[b and 0x0F])
            }
        }
        return out.toString()
    }

    private fun percentDecode(encoded: String): String? {
        val bytes = ByteArray(encoded.length)
        var outIndex = 0
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%') {
                if (i + 2 >= encoded.length) return null
                val hi = hexDigit(encoded[i + 1])
                val lo = hexDigit(encoded[i + 2])
                if (hi < 0 || lo < 0) return null
                bytes[outIndex++] = ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                if (c.code > 0x7F) return null
                bytes[outIndex++] = c.code.toByte()
                i++
            }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, 0, outIndex))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    private fun scanIssues(text: String, sections: List<BookSection>): List<BookIssue> {
        val found = ArrayList<BookIssue>()
        var nextGarbled = text.indexOf('\uFFFD')
        sections.forEachIndexed { index, section ->
            val hasChild = sections.getOrNull(index + 1)?.let { it.level > section.level } == true
            if (!hasChild && sectionBodyIsBlank(text, section)) {
                found.add(BookIssue(BookIssueKind.EMPTY_SECTION, section.start, section.title))
            }
            if (nextGarbled in section.start until section.end) {
                val count = (nextGarbled until section.end).count { text[it] == '\uFFFD' }
                found.add(BookIssue(BookIssueKind.GARBLED, nextGarbled, section.title, count))
                nextGarbled = text.indexOf('\uFFFD', section.end)
            }
        }
        return found
    }

    private fun sectionBodyIsBlank(text: String, section: BookSection): Boolean {
        var titleEnd = section.start
        if (section.title.isNotEmpty()) {
            val newline = text.indexOf('\n', section.start).let { if (it < 0 || it > section.end) section.end else it }
            if (sameTitle(text.substring(section.start, newline), section.title)) titleEnd = newline
        }
        return (titleEnd until section.end).all { text[it].isWhitespace() }
    }

    private const val HEX = "0123456789ABCDEF"
}
