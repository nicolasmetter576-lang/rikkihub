package me.rerere.document.book

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder

/** Reads an EPUB in spine order and maps its contents onto the real text positions. */
internal class EpubBook(private val archive: BookArchive) {
    private class ManifestItem(val path: String, val mediaType: String, val properties: Set<String>)

    private class TocEntry(val title: String, val level: Int, val path: String?, val fragment: String)

    /** One spine file inside the joined text. */
    private class Page(val path: String, start: Int, val auxiliary: Boolean, val anchors: Map<String, Int>) {
        var start = start
            private set
        var end = start

        /** Files that added no text belong right where the next text begins, not on the line break before it. */
        fun moveTo(offset: Int) {
            start = offset
            end = offset
        }
    }

    private val out = StringBuilder()
    private val pages = ArrayList<Page>()
    private val headings = ArrayList<SectionMark>()
    private val issues = ArrayList<BookIssue>()

    fun read(): BookText {
        rejectEncrypted()
        val container = xml("META-INF/container.xml") ?: throw damaged()
        val packagePath = container.all("rootfile").firstOrNull()?.attr("full-path")?.let { resolve("", it).first }
            ?: throw damaged()
        val opf = xml(packagePath) ?: throw damaged()
        val manifest = opf.all("item").associate { item ->
            item.attr("id") to ManifestItem(
                path = resolve(packagePath, item.attr("href")).first,
                mediaType = item.attr("media-type").lowercase(),
                properties = item.attr("properties").split(' ').toSet(),
            )
        }
        val auxiliaryPaths = opf.all("reference")
            .filter { it.attr("type").lowercase() in AUXILIARY_TYPES }
            .mapTo(HashSet()) { resolve(packagePath, it.attr("href")).first }

        val flow = FlowTextPages(manifest, auxiliaryPaths)
        opf.all("itemref").forEach { flow.add(it.attr("idref")) }
        placeEmptyPages()

        val text = out.toString()
        return finishBook(
            format = BookFormat.EPUB,
            text = text,
            marks = structure(text, contents(opf, manifest)),
            title = cleanTitle(opf.all("title").firstOrNull()?.text().orEmpty()),
            author = opf.all("creator").map { cleanTitle(it.text()) }.filter { it.isNotEmpty() }.distinct().joinToString("、"),
            issues = issues,
        )
    }

    private fun placeEmptyPages() {
        var next: Page? = null
        for (page in pages.asReversed()) {
            val following = next
            if (page.end > page.start) {
                next = page
            } else if (following != null) {
                issues.replaceAll { if (it.offset == page.start) it.copy(offset = following.start) else it }
                page.moveTo(following.start)
            }
        }
    }

    private inner class FlowTextPages(
        private val manifest: Map<String, ManifestItem>,
        private val auxiliaryPaths: Set<String>,
    ) {
        fun add(id: String) {
            val item = manifest[id]
            if (item == null) {
                issues.add(BookIssue(BookIssueKind.MISSING_FILE, out.length, id))
                return
            }
            if ("html" !in item.mediaType && !item.path.substringAfterLast('.').contains("htm", ignoreCase = true)) return
            val name = item.path.substringAfterLast('/')
            val bytes = try {
                archive.read(item.path)
            } catch (_: java.io.IOException) {
                pages.add(Page(item.path, out.length, auxiliary = false, anchors = emptyMap()))
                issues.add(BookIssue(BookIssueKind.UNREADABLE, out.length, name))
                return
            }
            if (bytes == null) {
                pages.add(Page(item.path, out.length, auxiliary = false, anchors = emptyMap()))
                issues.add(BookIssue(BookIssueKind.MISSING_FILE, out.length, name))
                return
            }
            val markup = TextDecoding.decode(bytes, TextDecoding.declared(bytes) ?: TextDecoding.detect(bytes))
            val body = parseMarkup(markup, xhtml = "xhtml" in item.mediaType || markup.startsWith("<?xml")).body()
            val declaredType = body.attr("epub:type").lowercase().split(' ') +
                body.children().singleOrNull()?.attr("epub:type").orEmpty().lowercase().split(' ')
            val flow = FlowText(out)
            flow.append(body)
            headings.addAll(flow.headings)
            val page = Page(
                path = item.path,
                start = flow.textStart ?: out.length,
                auxiliary = "nav" in item.properties || item.path in auxiliaryPaths || declaredType.any { it in AUXILIARY_TYPES },
                anchors = flow.anchors,
            )
            page.end = out.length
            pages.add(page)
        }
    }

    private fun contents(opf: Document, manifest: Map<String, ManifestItem>): List<TocEntry> {
        val nav = manifest.values.firstOrNull { "nav" in it.properties }
        nav?.let { xml(it.path) }?.let { document ->
            val navs = document.all("nav")
            val toc = navs.firstOrNull { "toc" in it.attr("epub:type").split(' ') } ?: navs.firstOrNull()
            val entries = ArrayList<TocEntry>()
            toc?.childOf("ol")?.let { collectNav(it, nav.path, 1, entries) }
            if (entries.isNotEmpty()) return entries
        }
        val ncx = manifest[opf.all("spine").firstOrNull()?.attr("toc").orEmpty()]
            ?: manifest.values.firstOrNull { it.mediaType == "application/x-dtbncx+xml" || it.path.endsWith(".ncx", true) }
            ?: return emptyList()
        val entries = ArrayList<TocEntry>()
        xml(ncx.path)?.all("navmap")?.firstOrNull()?.let { collectNcx(it, ncx.path, 1, entries) }
        return entries
    }

    private fun collectNav(list: Element, base: String, level: Int, into: MutableList<TocEntry>) {
        for (item in list.children().filter { it.localName() == "li" }) {
            val link = item.childOf("a")
            val label = link ?: item.childOf("span") ?: item.children().firstOrNull { it.localName() !in setOf("ol", "ul") }
            into.add(entry(label?.text().orEmpty(), level, base, link?.attr("href").orEmpty()))
            item.childOf("ol")?.let { collectNav(it, base, level + 1, into) }
        }
    }

    private fun collectNcx(parent: Element, base: String, level: Int, into: MutableList<TocEntry>) {
        for (point in parent.children().filter { it.localName() == "navpoint" }) {
            into.add(
                entry(
                    title = point.childOf("navlabel")?.text().orEmpty(),
                    level = level,
                    base = base,
                    href = point.childOf("content")?.attr("src").orEmpty(),
                ),
            )
            collectNcx(point, base, level + 1, into)
        }
    }

    private fun entry(title: String, level: Int, base: String, href: String): TocEntry {
        val (path, fragment) = if (href.isBlank()) null to "" else resolve(base, href)
        return TocEntry(cleanTitle(title), level, path, fragment)
    }

    private fun structure(text: String, toc: List<TocEntry>): List<SectionMark> {
        val marks = locate(text, toc)
        val distinct = marks.distinctBy { it.offset }.size
        val chosen = when {
            distinct >= 2 -> marks
            headings.count { it.level <= 3 } >= 2 -> headings.filter { it.level <= 3 }
            else -> chapterMarks(text).ifEmpty { marks }
        }
        if (chosen.isEmpty()) {
            return if (pages.count { it.end > it.start } >= 2) pages.filter { it.end > it.start }.map { pageMark(text, it, 1) }
            else emptyList()
        }
        // Pages before the first entry are covers, copyright pages or prefaces the contents left out.
        val first = chosen.minOf { it.offset }
        val level = chosen.minOf { it.level }
        val leading = pages.filter { it.end > it.start && it.start < first && it.end <= first }
        val pageKinds = pages.filter { it.auxiliary && it.end > it.start }.mapTo(HashSet()) { it.start }
        return leading.map { pageMark(text, it, level) } + chosen.map { mark ->
            if (mark.offset in pageKinds) mark.copy(kind = BookSectionKind.SUPPLEMENT) else mark
        }
    }

    private fun locate(text: String, toc: List<TocEntry>): List<SectionMark> {
        val byPath = HashMap<String, Page>()
        pages.forEach { byPath.putIfAbsent(it.path.lowercase(), it) }
        val entriesPerPath = toc.groupingBy { it.path?.lowercase() }.eachCount()
        val used = HashSet<Int>()
        val offsets = toc.map { entry ->
            val page = entry.path?.let { byPath[it.lowercase()] } ?: return@map null
            val exact = if (entry.fragment.isEmpty()) null else page.anchors[entry.fragment]
            // Several entries that all resolve to the top of one file are told apart by their titles.
            val needsTitle = exact == null &&
                (entry.fragment.isNotEmpty() || entriesPerPath.getValue(entry.path.lowercase()) > 1)
            val offset = exact ?: (if (needsTitle) findTitle(text, page, entry.title, used) else null) ?: page.start
            used.add(offset)
            offset
        }
        val marks = ArrayList<SectionMark>()
        toc.forEachIndexed { index, entry ->
            // A group without its own link starts where its first linked child starts.
            val offset = offsets[index] ?: (index + 1 until toc.size)
                .takeWhile { toc[it].level > entry.level }
                .firstNotNullOfOrNull { offsets[it] }
            if (offset != null) marks.add(SectionMark(entry.title, entry.level, offset))
        }
        return marks
    }

    private fun findTitle(text: String, page: Page, title: String, used: Set<Int>): Int? {
        if (title.isEmpty()) return null
        forEachLine(text, page.start, page.end) { start, end ->
            if (start !in used && end - start <= title.length * 2 + 8 && sameTitle(text.substring(start, end), title)) return start
        }
        return null
    }

    private fun pageMark(text: String, page: Page, level: Int): SectionMark {
        val heading = headings.firstOrNull { it.offset in page.start until page.end }?.title
        var firstLine = ""
        forEachLine(text, page.start, page.end) { start, end ->
            if (firstLine.isEmpty()) firstLine = cleanTitle(text.substring(start, end))
        }
        val content = text.substring(page.start, minOf(page.end, page.start + COPYRIGHT_SCAN_CHARS))
        val copyright = page.end - page.start <= COPYRIGHT_SCAN_CHARS && COPYRIGHT_TEXT.containsMatchIn(content)
        return SectionMark(
            title = heading ?: firstLine.takeIf { it.length <= MAX_PAGE_TITLE }.orEmpty(),
            level = level,
            offset = page.start,
            kind = if (page.auxiliary || copyright) BookSectionKind.SUPPLEMENT else BookSectionKind.BODY,
        )
    }

    private fun rejectEncrypted() {
        val encryption = xml("META-INF/encryption.xml") ?: return
        val encryptsContent = encryption.all("cipherreference").any { reference ->
            reference.attr("URI").substringAfterLast('.').lowercase() in setOf("html", "xhtml", "htm", "xml", "opf", "ncx")
        }
        if (encryptsContent) throw BookReadException(BookReadFailure.ENCRYPTED)
    }

    private fun xml(path: String): Document? {
        val bytes = archive.read(path) ?: return null
        val markup = TextDecoding.decode(bytes, TextDecoding.declared(bytes) ?: Charsets.UTF_8)
        return org.jsoup.Jsoup.parse(markup, "", org.jsoup.parser.Parser.xmlParser())
    }

    private fun damaged() = BookReadException(BookReadFailure.DAMAGED)

    private companion object {
        const val COPYRIGHT_SCAN_CHARS = 3_000
        const val MAX_PAGE_TITLE = 30
        val COPYRIGHT_TEXT = Regex("ISBN|图书在版编目|圖書在版編目|版权所有|版權所有|All rights reserved", RegexOption.IGNORE_CASE)
        val AUXILIARY_TYPES = setOf(
            "cover", "title-page", "titlepage", "halftitlepage", "copyright-page", "toc", "colophon", "imprint",
            "landmarks", "loi", "lot",
        )

        fun Element.all(name: String): List<Element> = getAllElements().filter { it.localName() == name }

        fun Element.childOf(name: String): Element? = children().firstOrNull { it.localName() == name }

        /** Resolves [href] against the file that contains it, giving an archive path and a fragment. */
        fun resolve(base: String, href: String): Pair<String, String> {
            val fragment = decode(href.substringAfter('#', ""))
            val target = decode(href.substringBefore('#').substringBefore('?'))
            if (target.isEmpty()) return base to fragment
            val segments = ArrayList<String>()
            if (!target.startsWith('/')) segments.addAll(base.split('/').dropLast(1))
            for (segment in target.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> segments.removeLastOrNull()
                    else -> segments.add(segment)
                }
            }
            return segments.joinToString("/") to fragment
        }

        private fun decode(value: String): String = try {
            URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            value
        }
    }
}
