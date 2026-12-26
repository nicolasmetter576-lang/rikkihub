package me.rerere.document.book

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import org.jsoup.select.NodeFilter
import org.jsoup.select.NodeTraversor

/** XHTML needs the XML rules: HTML rules would swallow the page after a self-closed `<title/>`. */
internal fun parseMarkup(markup: String, xhtml: Boolean): Document {
    if (!xhtml) return Jsoup.parse(markup)
    val document = Jsoup.parse(markup, "", Parser.xmlParser())
    return if (document.selectFirst("body") != null) document else Jsoup.parse(markup)
}

internal fun Element.localName(): String = tagName().substringAfter(':').lowercase()

/**
 * Appends markup to [out] the way a reader sees it: one line per paragraph, authored blank lines and
 * full-width indents kept, source line wraps and markup symbols left out.
 */
internal class FlowText(private val out: StringBuilder) {
    val headings = ArrayList<SectionMark>()
    val anchors = HashMap<String, Int>()

    /** Where the appended text begins, or null when the markup showed none. */
    var textStart: Int? = null
        private set

    private var owedLines = 0
    private var lineHasText = false
    private var trailingBreak = false
    private var blankParagraph = false
    private var indent = 0
    private var space = false
    private var wrapped = false
    private var preformatted = 0
    private val waiting = ArrayList<(Int) -> Unit>()

    fun append(root: Node) {
        val openHeadings = ArrayList<Pair<Element, IntArray>>()
        blockEdge()
        NodeTraversor.filter(object : NodeFilter {
            override fun head(node: Node, depth: Int): NodeFilter.FilterResult {
                if (node is TextNode) {
                    text(node.wholeText)
                    return NodeFilter.FilterResult.CONTINUE
                }
                if (node !is Element) return NodeFilter.FilterResult.CONTINUE
                val name = node.localName()
                if (name in SKIPPED || node.hasAttr("hidden") || HIDDEN.containsMatchIn(node.attr("style"))) {
                    return NodeFilter.FilterResult.SKIP_ENTIRELY
                }
                if (name == "br") lineBreak()
                if (name in BLOCKS) blockEdge()
                if (name == "pre") preformatted++
                for (id in listOf(node.id(), if (name == "a") node.attr("name") else "")) {
                    if (id.isNotEmpty()) waiting.add { offset -> anchors.putIfAbsent(id, offset) }
                }
                if (name in HEADINGS) {
                    val start = intArrayOf(-1)
                    waiting.add { offset -> start[0] = offset }
                    openHeadings.add(node to start)
                }
                return NodeFilter.FilterResult.CONTINUE
            }

            override fun tail(node: Node, depth: Int): NodeFilter.FilterResult {
                if (node !is Element) return NodeFilter.FilterResult.CONTINUE
                val name = node.localName()
                if (name == "pre") preformatted--
                openHeadings.lastOrNull()?.takeIf { it.first === node }?.let { (_, start) ->
                    openHeadings.removeAt(openHeadings.lastIndex)
                    if (start[0] >= 0) {
                        headings.add(SectionMark(cleanTitle(out.substring(start[0])), name[1].digitToInt(), start[0]))
                    }
                }
                if (name in BLOCKS) blockEdge()
                return NodeFilter.FilterResult.CONTINUE
            }
        }, root)
        blockEdge()
        settle()
    }

    /** Points everything still waiting for text at the current end, for anchors that close a file. */
    private fun settle() {
        waiting.forEach { it(out.length) }
        waiting.clear()
    }

    private fun text(value: String) {
        for (char in value) {
            when {
                preformatted > 0 && char == '\n' -> lineBreak()
                preformatted > 0 && char != '\r' -> visible(char)
                char == ' ' || char == '\t' || char == '\r' || char == '\u000C' -> space = true
                char == '\n' -> {
                    space = true
                    wrapped = true
                }
                char == '\u00A0' -> {
                    space = true
                    if (!lineHasText) blankParagraph = true
                }
                char == '　' && !lineHasText -> {
                    indent++
                    blankParagraph = true
                }
                char == '\u00AD' || char == '\u200B' || char == '\uFEFF' -> Unit
                else -> visible(char)
            }
        }
    }

    private fun visible(char: Char) {
        if (!lineHasText) {
            if (out.isNotEmpty()) repeat(minOf(owedLines, MAX_OWED_LINES)) { out.append('\n') }
            owedLines = 0
            val lineStart = out.length
            if (textStart == null) textStart = lineStart
            waiting.forEach { it(lineStart) }
            waiting.clear()
            repeat(indent) { out.append('　') }
        } else {
            if (space && !(wrapped && isCjk(out.last()) && isCjk(char))) out.append(' ')
            if (waiting.isNotEmpty()) settle()
        }
        out.append(char)
        lineHasText = true
        trailingBreak = false
        clearLineState()
    }

    private fun clearLineState() {
        blankParagraph = false
        indent = 0
        space = false
        wrapped = false
    }

    private fun lineBreak() {
        trailingBreak = lineHasText
        owedLines++
        lineHasText = false
        clearLineState()
    }

    private fun blockEdge() {
        when {
            lineHasText -> owedLines = 1
            // The break that ends a paragraph is the paragraph end, not an extra blank line.
            trailingBreak -> Unit
            blankParagraph -> owedLines++
        }
        if (owedLines == 0) owedLines = 1
        lineHasText = false
        trailingBreak = false
        clearLineState()
    }

    private companion object {
        const val MAX_OWED_LINES = 3
        val HEADINGS = setOf("h1", "h2", "h3", "h4", "h5", "h6")
        val BLOCKS = HEADINGS + setOf(
            "p", "div", "section", "article", "aside", "header", "footer", "main", "nav", "blockquote", "pre",
            "ul", "ol", "li", "dl", "dt", "dd", "table", "tr", "td", "th", "caption", "figure", "figcaption", "hr", "body",
        )
        val SKIPPED = setOf("script", "style", "head", "title", "template", "rt", "rp", "svg", "math", "audio", "video", "object")
        val HIDDEN = Regex("""display\s*:\s*none""", RegexOption.IGNORE_CASE)

        fun isCjk(char: Char): Boolean = char.code in 0x2E80..0x9FFF || char.code in 0xF900..0xFAFF ||
            char.code in 0xFF00..0xFFEF || char.isSurrogate() || char in "“”‘’…—"
    }
}
