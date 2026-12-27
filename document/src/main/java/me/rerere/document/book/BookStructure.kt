package me.rerere.document.book

/** A place where a section starts. Levels are relative until [finishBook] compacts them. */
internal data class SectionMark(
    val title: String,
    val level: Int,
    val offset: Int,
    val kind: BookSectionKind = BookSectionKind.BODY,
    val startPage: Int? = null,
)

private const val NUMBER = "[0-9０-９零〇○一二两兩三四五六七八九十百千万廿卅]+"
private const val SEPARATOR = """[\s　:：、.．\-—–·《「『【(（]"""

private val VOLUME = Regex("""(?:第\s*$NUMBER\s*[卷部集篇编編册冊]|卷\s*$NUMBER|[上中下终終][卷部篇册冊])(?:$SEPARATOR.*)?""")
private val CHAPTER = Regex("""(?:正文\s*)?(?:第?\s*$NUMBER\s*[卷部集篇]$SEPARATOR*(?:\S+\s+)?)?第\s*$NUMBER\s*[章回话話折幕](?:$SEPARATOR.*)?""")
private val PART = Regex("""第\s*$NUMBER\s*[节節](?:$SEPARATOR.*)?""")
private val SPECIAL = Regex(
    """(?:序章|序言|序幕|序|自序|代序|楔子|引子|引言|前言|尾声|尾聲|终章|終章|后记|後記|跋|完本感言|番外|外传|外傳|附录|附錄)(?:$SEPARATOR.*)?""",
)

/** Titles written without a separator look like the start of a sentence, so these must be free of commas. */
private val ATTACHED_CHAPTER = Regex("""第\s*$NUMBER\s*章[^，,。；;：:]{1,20}|(?:番外|附录|附錄)[^，,。；;]{1,20}""")
private val SENTENCE = Regex("[。；;]|[，,：:]$")
private val DECORATION = Regex("""[—\-_=*~─#]{3,}|^[☆★◆◇●○■□▲△※【\[〖、.\s]+""")
private const val ENGLISH_NUMBER = """(?i:\d+|[ivxlc]+|(?:twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety)(?:[- ]\w+)?|one|two|three|four|five|six|seven|eight|nine|ten|\w+teen|eleven|twelve)"""

/** After the number comes nothing, punctuation, or a capitalized title; "Chapter 1 was …" is a sentence. */
private const val ENGLISH_TITLE = """\b(?:\W*|\s*[:.\-–—]\s*\S.*|\s+["“'‘(]?[A-Z0-9].*[^.,;])"""
private val ENGLISH_VOLUME = Regex("""(?i:part|book|volume)\s+$ENGLISH_NUMBER$ENGLISH_TITLE""")
private val ENGLISH_CHAPTER = Regex("""(?i:chapter)\s+$ENGLISH_NUMBER$ENGLISH_TITLE|(?i:prologue|epilogue)\W*""")
private val NUMBERED = Regex("""(\d{1,4})(?:[、.．]\s*|\s+)\S.*|(\d{1,4})""")
private val SUPPLEMENT_TITLE = Regex(
    """封面|封底|扉页|扉頁|书名页|書名頁|版权(?:页|信息|声明)?|版權(?:頁|信息|聲明)?|出版(?:说明|說明|信息)|图书在版编目.*|目\s*[录錄]|制作(?:说明|信息)|cover|title\s?page|copyright(?:\s?page)?|(?:table of )?contents|colophon""",
    RegexOption.IGNORE_CASE,
)
private const val DECORATION_CHARS = "—-_=*~─#☆★◆◇●○■□▲△※【[〖、.\u00A0"
private val TITLE_STARTS = "第卷上中下终終正序自代楔引前尾后後跋完番外附零〇一二两兩三四五六七八九十百千万廿卅cCpPbBvVeE".toHashSet()
private val WHITESPACE = Regex("""[\s\u00A0　]+""")

private const val MAX_TITLE_LINE = 60
private const val MAX_TITLE = 200
private const val MAX_SUPPLEMENT_CHARS = 20_000
private const val MAX_LISTED_ENTRY_CHARS = 150
private const val PLAIN_SEGMENT_CHARS = 10_000
private const val COARSE_SECTION_CHARS = 50_000
private const val MAX_SECTION_CHARS = 100_000

internal fun cleanTitle(raw: String): String = raw.replace(WHITESPACE, " ").trim().take(MAX_TITLE)

internal fun sameTitle(a: String, b: String): Boolean = a.replace(WHITESPACE, "") == b.replace(WHITESPACE, "")

internal inline fun forEachLine(text: String, from: Int = 0, to: Int = text.length, action: (start: Int, end: Int) -> Unit) {
    var start = from
    while (start < to) {
        val newline = text.indexOf('\n', start)
        val end = if (newline < 0 || newline > to) to else newline
        action(start, end)
        start = end + 1
    }
}

/** Finds chapter lines in text that carries no structure of its own. */
internal fun chapterMarks(text: String): List<SectionMark> {
    val marks = ArrayList<SectionMark>()
    val numbered = ArrayList<Pair<Int, SectionMark>>()
    forEachLine(text) { start, end ->
        if (end - start > MAX_TITLE_LINE * 3 || !mayBeTitle(text, start, end)) return@forEachLine
        val line = cleanTitle(text.substring(start, end).replace(DECORATION, " "))
        if (line.isEmpty() || line.length > MAX_TITLE_LINE) return@forEachLine
        val level = chapterLevel(line)
        if (level != null) {
            marks.add(SectionMark(line, level, start))
        } else {
            NUMBERED.matchEntire(line)?.let { match ->
                if (SENTENCE.containsMatchIn(line) || '，' in line) return@let
                val number = match.groupValues[1].ifEmpty { match.groupValues[2] }.toInt()
                numbered.add(number to SectionMark(line, 2, start))
            }
        }
    }
    if (marks.size >= 2) return collapseLeadingContents(text, marks)
    return consecutive(numbered).takeIf { it.size >= 3 }.orEmpty()
}

/** Checks whether a single trimmed line matches one of the recognized chapter/volume title patterns. */
internal fun isChapterTitleLine(raw: String): Boolean {
    if (raw.isEmpty() || raw.length > MAX_TITLE_LINE * 3 || !mayBeTitle(raw, 0, raw.length)) return false
    val line = cleanTitle(raw.replace(DECORATION, " "))
    return line.isNotEmpty() && line.length <= MAX_TITLE_LINE && chapterLevel(line) != null
}

/** Rules out body text by its first character, because matching every line of a long novel takes seconds on a phone. */
private fun mayBeTitle(text: String, start: Int, end: Int): Boolean {
    var index = start
    while (index < end && (text[index].isWhitespace() || text[index] in DECORATION_CHARS)) index++
    return index < end && (text[index].isDigit() || text[index] in TITLE_STARTS)
}

private fun chapterLevel(line: String): Int? = when {
    ENGLISH_VOLUME.matches(line) -> 1
    ENGLISH_CHAPTER.matches(line) -> 2
    SENTENCE.containsMatchIn(line) -> null
    CHAPTER.matches(line) || SPECIAL.matches(line) || ATTACHED_CHAPTER.matches(line) -> 2
    VOLUME.matches(line) -> 1
    PART.matches(line) -> 3
    else -> null
}

private fun consecutive(numbered: List<Pair<Int, SectionMark>>): List<SectionMark> {
    val first = numbered.indexOfFirst { it.first == 1 }
    if (first < 0) return emptyList()
    val marks = ArrayList<SectionMark>()
    var expected = 1
    for (index in first until numbered.size) {
        val (number, mark) = numbered[index]
        if (number == expected) {
            marks.add(mark)
            expected++
        }
    }
    return marks
}

/** A contents list pasted at the top ends where its titles start over; keep the real chapters and mark the list. */
private fun collapseLeadingContents(text: String, marks: List<SectionMark>): List<SectionMark> {
    val seen = HashSet<String>()
    val restart = marks.indexOfFirst { !seen.add(it.title.replace(WHITESPACE, "")) }
    if (restart < 3) return marks
    val listed = marks.take(restart)
    val rest = marks.drop(restart)
    val later = rest.mapTo(HashSet()) { it.title.replace(WHITESPACE, "") }
    val isList = listed.count { it.title.replace(WHITESPACE, "") in later } * 2 >= restart &&
        listed.last().offset - listed.first().offset <= restart * MAX_LISTED_ENTRY_CHARS
    if (!isList) return marks
    val level = marks.minOf { it.level }
    val contents = SectionMark("目录", level, listed.first().offset, BookSectionKind.SUPPLEMENT)
    // A preface between the list and the first chapter is not part of the list.
    val listEnd = text.indexOf('\n', listed.last().offset) + 1
    val hasPreface = listEnd > 0 && text.substring(listEnd, rest.first().offset).isNotBlank()
    return listOfNotNull(contents, if (hasPreface) SectionMark("", level, listEnd) else null) + rest
}

private fun bodyIsBlank(text: String, mark: SectionMark, end: Int): Boolean {
    var titleEnd = mark.offset
    if (mark.title.isNotEmpty()) {
        val newline = text.indexOf('\n', mark.offset).let { if (it < 0 || it > end) end else it }
        if (sameTitle(text.substring(mark.offset, newline), mark.title)) titleEnd = newline
    }
    return (titleEnd until end).all { text[it].isWhitespace() }
}

private val MARKDOWN_HEADING = Regex(""" {0,3}(#{1,6})[ \t]+(.*?)[ \t]*#*[ \t]*""")

internal fun markdownMarks(text: String): List<SectionMark> {
    val marks = ArrayList<SectionMark>()
    var fence: String? = null
    forEachLine(text) { start, end ->
        val line = text.substring(start, end)
        val trimmed = line.trimStart()
        val open = fence
        when {
            open != null -> if (trimmed.startsWith(open)) fence = null
            trimmed.startsWith("```") -> fence = "```"
            trimmed.startsWith("~~~") -> fence = "~~~"
            else -> MARKDOWN_HEADING.matchEntire(line)?.let { match ->
                val title = cleanTitle(match.groupValues[2])
                if (title.isNotEmpty()) marks.add(SectionMark(title, match.groupValues[1].length, start))
            }
        }
    }
    return marks
}

/** Turns marks into a contiguous partition of [text] and records what the user should look at. */
internal fun finishBook(
    format: BookFormat,
    text: String,
    marks: List<SectionMark>,
    title: String = "",
    author: String = "",
    issues: List<BookIssue> = emptyList(),
    charset: String? = null,
    pages: List<BookPage> = emptyList(),
    outlines: List<BookOutline> = emptyList(),
): BookText {
    val sections = if (marks.isEmpty()) {
        plainSegments(text, 0, text.length, 1)
    } else {
        partition(text, refine(text, marks))
    }
    val found = ArrayList(issues)
    // Searched once across the book: a search per section would reach the end of the text every time.
    var nextGarbled = text.indexOf('\uFFFD')
    sections.forEachIndexed { index, section ->
        val hasChild = sections.getOrNull(index + 1)?.let { it.level > section.level } == true
        val mark = SectionMark(section.title, section.level, section.start)
        if (!hasChild && bodyIsBlank(text, mark, section.end)) {
            found.add(BookIssue(BookIssueKind.EMPTY_SECTION, section.start, section.title))
        }
        if (nextGarbled in section.start until section.end) {
            val count = (nextGarbled until section.end).count { text[it] == '\uFFFD' }
            found.add(BookIssue(BookIssueKind.GARBLED, nextGarbled, section.title, count))
            nextGarbled = text.indexOf('\uFFFD', section.end)
        }
    }
    return BookText(format, title, author, text, sections, found.sortedBy { it.offset }, charset, pages, outlines)
}

/**
 * Many books list only volumes, or the whole book, as one entry. Chapters found inside such an entry
 * become its children, and text that still has none is divided evenly so that it can be chosen in parts.
 */
private fun refine(text: String, marks: List<SectionMark>): List<SectionMark> {
    val withChapters = expandLarge(text, marks, COARSE_SECTION_CHARS) { mark, end ->
        chapterMarks(text.substring(mark.offset, end))
            .filterNot { it.offset == 0 && sameTitle(it.title, mark.title) }
            .takeIf { it.size >= 3 }.orEmpty()
            .map { it.copy(level = mark.level + it.level, offset = mark.offset + it.offset) }
    }
    return expandLarge(text, withChapters, MAX_SECTION_CHARS) { mark, end ->
        plainSegments(text, mark.offset, end, mark.level + 1).map { SectionMark("", it.level, it.start) }
    }
}

private fun expandLarge(
    text: String,
    marks: List<SectionMark>,
    limit: Int,
    children: (mark: SectionMark, end: Int) -> List<SectionMark>,
): List<SectionMark> {
    val ordered = marks.sortedBy { it.offset }
    return ordered.flatMapIndexed { index, mark ->
        val end = ordered.getOrNull(index + 1)?.offset ?: text.length
        if (end - mark.offset > limit) listOf(mark) + children(mark, end) else listOf(mark)
    }
}

private fun partition(text: String, marks: List<SectionMark>): List<BookSection> {
    val ordered = marks.sortedBy { it.offset }
    val leading = ordered.first()
    val all = when {
        leading.offset == 0 -> ordered
        text.substring(0, leading.offset).isBlank() -> listOf(leading.copy(offset = 0)) + ordered.drop(1)
        else -> listOf(SectionMark("", ordered.minOf { it.level }, 0, startPage = if (leading.startPage != null) 1 else null)) + ordered
    }
    val levels = all.map { it.level }.distinct().sorted()
    return all.mapIndexed { index, mark ->
        val end = all.getOrNull(index + 1)?.offset ?: text.length
        // Real books mark the file holding the whole novel as the cover, so size has the last word.
        val supplement = end - mark.offset <= MAX_SUPPLEMENT_CHARS &&
            (mark.kind == BookSectionKind.SUPPLEMENT || SUPPLEMENT_TITLE.matches(mark.title))
        BookSection(
            title = mark.title,
            level = levels.indexOf(mark.level) + 1,
            start = mark.offset,
            end = end,
            kind = if (supplement) BookSectionKind.SUPPLEMENT else BookSectionKind.BODY,
            startPage = mark.startPage,
        )
    }
}

/** Text without any recognizable chapter stays selectable in even pieces that end at a paragraph. */
private fun plainSegments(text: String, from: Int, to: Int, level: Int): List<BookSection> {
    val sections = ArrayList<BookSection>()
    var start = from
    while (to - start > PLAIN_SEGMENT_CHARS * 2) {
        val newline = text.indexOf('\n', start + PLAIN_SEGMENT_CHARS)
        var end = if (newline < 0 || newline >= start + PLAIN_SEGMENT_CHARS * 2) start + PLAIN_SEGMENT_CHARS else newline + 1
        if (text[end - 1].isHighSurrogate()) end--
        sections.add(BookSection("", level, start, end))
        start = end
    }
    sections.add(BookSection("", level, start, to))
    return sections
}
