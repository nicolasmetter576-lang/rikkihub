package me.rerere.document.book

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/** Streams the document part, because a novel-length DOCX is far too large to hold as a tree. */
internal fun readDocx(archive: BookArchive): BookText {
    val styles = StyleLevels()
    val properties = CoreProperties()
    val body = DocumentBody(styles.levels)
    try {
        parse(archive, "word/styles.xml", styles)
        parse(archive, "docProps/core.xml", properties)
        parse(archive, "word/document.xml", body)
    } catch (error: SAXException) {
        throw BookReadException(BookReadFailure.DAMAGED, error)
    }
    val text = body.text()
    return finishBook(
        format = BookFormat.DOCX,
        text = text,
        marks = body.marks.takeIf { it.size >= 2 } ?: chapterMarks(text),
        title = cleanTitle(properties.title.toString()),
        author = cleanTitle(properties.author.toString()),
    )
}

private fun parse(archive: BookArchive, path: String, handler: DefaultHandler) {
    archive.open(path)?.use { SAXParserFactory.newInstance().newSAXParser().parse(it, handler) }
}

private abstract class PartHandler : DefaultHandler() {
    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = InputSource(StringReader(""))

    protected fun name(qName: String): String = qName.substringAfter(':')

    protected fun Attributes.local(name: String): String? =
        (0 until length).firstOrNull { getQName(it).substringAfter(':') == name }?.let(::getValue)
}

/** Heading level by paragraph style id. Localized Word versions rename ids, so names and outline levels count too. */
private class StyleLevels : PartHandler() {
    val levels = HashMap<String, Int>()
    private var styleId: String? = null

    override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
        when (name(qName)) {
            "style" -> styleId = attributes.local("styleId")
            "name" -> attributes.local("val")?.let { HEADING_NAME.matchEntire(it) }?.let { match ->
                styleId?.let { levels.putIfAbsent(it, match.groupValues[1].toInt()) }
            }
            "outlineLvl" -> attributes.local("val")?.toIntOrNull()?.takeIf { it in 0..8 }?.let { level ->
                styleId?.let { levels[it] = level + 1 }
            }
        }
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        if (name(qName) == "style") styleId = null
    }

    private companion object {
        val HEADING_NAME = Regex("""heading\s*([1-9])""", RegexOption.IGNORE_CASE)
    }
}

private class CoreProperties : PartHandler() {
    val title = StringBuilder()
    val author = StringBuilder()
    private var target: StringBuilder? = null

    override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
        target = when (name(qName)) {
            "title" -> title
            "creator" -> author
            else -> null
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        target?.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        target = null
    }
}

private class DocumentBody(private val styleLevels: Map<String, Int>) : PartHandler() {
    val marks = ArrayList<SectionMark>()
    private val out = StringBuilder()
    private var skipped = 0
    private var inText = false
    private var inParagraphProperties = false

    /** Text boxes nest paragraphs, so the open paragraphs form a stack. */
    private val paragraphs = ArrayList<Paragraph>()

    private class Paragraph(val start: Int) {
        var level = 0
    }

    fun text(): String = out.toString().trimEnd('\n')

    override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
        val name = name(qName)
        if (skipped > 0 || name in SKIPPED) {
            skipped++
            return
        }
        when (name) {
            "p" -> {
                if (paragraphs.isNotEmpty() && out.isNotEmpty() && out.last() != '\n') out.append('\n')
                paragraphs.add(Paragraph(out.length))
            }
            "pPr" -> inParagraphProperties = true
            "pStyle" -> attributes.local("val")?.let { styleLevels[it] }?.let { paragraphs.lastOrNull()?.level = it }
            "outlineLvl" -> if (inParagraphProperties) {
                attributes.local("val")?.toIntOrNull()?.let { paragraphs.lastOrNull()?.level = if (it in 0..8) it + 1 else 0 }
            }
            "t" -> inText = true
            "tab" -> if (!inParagraphProperties) out.append('\t')
            "br", "cr" -> out.append('\n')
            "noBreakHyphen" -> out.append('-')
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (inText && skipped == 0) out.append(ch, start, length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String) {
        if (skipped > 0) {
            skipped--
            return
        }
        when (name(qName)) {
            "t" -> inText = false
            "pPr" -> inParagraphProperties = false
            "p" -> {
                val paragraph = paragraphs.removeAt(paragraphs.lastIndex)
                val title = if (paragraph.level in 1..3) cleanTitle(out.substring(paragraph.start)) else ""
                if (title.isNotEmpty()) marks.add(SectionMark(title, paragraph.level, paragraph.start))
                out.append('\n')
            }
        }
    }

    private companion object {
        /** Deleted revisions, field instructions, and the second copy of drawings are not novel text. */
        val SKIPPED = setOf("del", "moveFrom", "instrText", "delText", "Fallback", "sectPr", "rPrChange", "pPrChange")
    }
}
