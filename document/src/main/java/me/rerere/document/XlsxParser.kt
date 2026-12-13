package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FilterInputStream
import java.util.BitSet
import java.util.zip.ZipFile

object XlsxParser {
    private const val MAX_TEXT = 250_000
    private const val MAX_STRINGS = 100_000
    private const val MAX_XML_BYTES = 32 * 1024 * 1024
    private const val MAX_COLUMN = 16_384
    private const val WORKBOOK = "xl/workbook.xml"

    fun parse(file: File): String = ZipFile(file).use { Workbook(it).read() }

    private class Workbook(private val zip: ZipFile) {
        private val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        private val strings = mutableListOf<String>()
        private val output = StringBuilder()
        private var remaining = MAX_XML_BYTES
        private var omittedHidden = false
        private var hasCells = false

        fun read(): String {
            var workbook = false
            xml("[Content_Types].xml") {
                if (name == "Override" && attr("PartName") == "/$WORKBOOK" &&
                    attr("ContentType") == "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"
                ) workbook = true
            }
            require(workbook)

            val sheets = mutableMapOf<String, String>()
            var shared: String? = null
            xml("xl/_rels/workbook.xml.rels") {
                if (name != "Relationship" || attr("TargetMode") == "External") return@xml
                val type = attr("Type")?.substringAfterLast('/')
                if (type != "worksheet" && type != "sharedStrings") return@xml
                val target = requireNotNull(attr("Target"))
                val entry = if (target.startsWith('/')) target.drop(1) else "xl/" + target.removePrefix("./")
                require(entry.startsWith("xl/") && ".." !in entry.split('/'))
                if (type == "sharedStrings") shared = entry
                else sheets[requireNotNull(attr("Id"))] = entry
            }
            shared?.let { path ->
                xml(path) {
                    if (name == "si") {
                        require(strings.size < MAX_STRINGS)
                        strings.add(richText())
                    }
                }
            }
            xml(WORKBOOK) {
                if (name != "sheet") return@xml
                if ((attr("state") ?: "visible") != "visible") {
                    omittedHidden = true
                    return@xml
                }
                val id = (0 until attributeCount).first { getAttributeName(it) == "id" }
                val path = sheets.getValue(getAttributeValue(id))
                output.append("[Sheet: ").append(attr("name")).appendLine("]")
                require(output.length <= MAX_TEXT)
                readSheet(path)
            }
            require(hasCells)
            if (omittedHidden) output.appendLine("[Hidden sheets, rows or columns omitted]")
            require(output.length <= MAX_TEXT)
            return output.toString()
        }

        private fun readSheet(path: String) {
            val hiddenColumns = BitSet(MAX_COLUMN + 1)
            var row = 0
            var column = 0
            var rowHidden = false
            var first = true
            xml(path) {
                when (name) {
                    "col" -> if (hidden()) {
                        val start = requireNotNull(attr("min")).toInt()
                        val end = requireNotNull(attr("max")).toInt()
                        require(start in 1..end && end <= MAX_COLUMN)
                        hiddenColumns.set(start, end + 1)
                        omittedHidden = true
                    }
                    "row" -> {
                        if (!first) output.appendLine()
                        rowHidden = hidden()
                        if (rowHidden) omittedHidden = true
                        row = attr("r")?.toInt() ?: row + 1
                        column = 0
                        first = true
                    }
                    "c" -> {
                        val ref = attr("r")
                        column = if (ref == null) column + 1 else {
                            val letters = ref.takeWhile { it in 'A'..'Z' }
                            require(letters.length in 1..3)
                            letters.fold(0) { index, letter -> index * 26 + (letter - 'A' + 1) }
                        }
                        require(column in 1..MAX_COLUMN)
                        if (rowHidden || hiddenColumns[column]) {
                            skipElement()
                            return@xml
                        }
                        val value = cellValue()
                        if (value.isEmpty()) return@xml
                        if (!first) output.append('\t')
                        output.append(ref ?: "R${row}C$column").append('=')
                        require(value.length <= MAX_TEXT - output.length)
                        output.append(value.replace("\\", "\\\\").replace("\t", "\\t")
                            .replace("\n", "\\n").replace("\r", "\\r"))
                        require(output.length <= MAX_TEXT)
                        hasCells = true
                        first = false
                    }
                }
            }
            if (!first) output.appendLine()
        }

        private fun XmlPullParser.cellValue(): String {
            val type = attr("t")
            var formula = false
            var raw = ""
            val start = depth
            while (next() != XmlPullParser.END_TAG || depth != start) {
                require(eventType != XmlPullParser.END_DOCUMENT)
                if (eventType != XmlPullParser.START_TAG) continue
                when (name) {
                    "f" -> {
                        formula = true
                        skipElement()
                    }
                    "v" -> raw = nextText()
                    "is" -> raw = richText()
                    else -> skipElement()
                }
            }
            if (formula && raw.isEmpty()) return "[formula without cached result]"
            val value = when (type) {
                "s" -> strings[raw.toInt()]
                "b" -> if (raw == "1" || raw == "true") "TRUE" else "FALSE"
                else -> raw
            }
            return if (formula) "$value [cached]" else value
        }

        private fun XmlPullParser.richText(): String {
            val start = depth
            val value = StringBuilder()
            while (next() != XmlPullParser.END_TAG || depth != start) {
                require(eventType != XmlPullParser.END_DOCUMENT)
                if (eventType != XmlPullParser.START_TAG) continue
                when (name) {
                    "t" -> value.append(nextText())
                    "r" -> Unit
                    else -> skipElement()
                }
            }
            return value.toString()
        }

        private fun XmlPullParser.skipElement() {
            val start = depth
            while (next() != XmlPullParser.END_TAG || depth != start) {
                require(eventType != XmlPullParser.END_DOCUMENT)
            }
        }

        private fun XmlPullParser.attr(key: String): String? = getAttributeValue(null, key)

        private fun XmlPullParser.hidden(): Boolean = when (attr("hidden")) {
            "1", "true" -> true
            else -> false
        }

        private fun xml(path: String, onElement: XmlPullParser.() -> Unit) {
            val entry = requireNotNull(zip.getEntry(path))
            require(entry.size in 0L..remaining.toLong())
            // Account for bytes read even if the archive understates an entry's expanded size.
            val input = object : FilterInputStream(zip.getInputStream(entry)) {
                override fun read(): Int = super.read().also {
                    if (it >= 0) require(--remaining >= 0)
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, length).also {
                        if (it > 0) {
                            remaining -= it
                            require(remaining >= 0)
                        }
                    }
            }
            input.use {
                val parser = factory.newPullParser()
                parser.setInput(it, null)
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    if (parser.eventType == XmlPullParser.START_TAG) parser.onElement()
                }
            }
        }
    }
}
