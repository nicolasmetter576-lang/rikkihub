package me.rerere.document.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun assertBookInvariants(book: BookText) {
    assertTrue("Book text should not be blank", book.text.isNotBlank())
    assertTrue("Book must have at least one section", book.sections.isNotEmpty())
    assertEquals("First section must start at 0", 0, book.sections.first().start)
    assertEquals("Last section must end at text.length", book.text.length, book.sections.last().end)
    assertEquals("Minimum section level must be 1", 1, book.sections.minOf { it.level })

    var prevEnd = 0
    for ((index, section) in book.sections.withIndex()) {
        assertTrue(
            "Section $index (${section.title}) level must be >= 1, was ${section.level}",
            section.level >= 1,
        )
        assertEquals(
            "Section $index (${section.title}) must be contiguous with previous section",
            prevEnd,
            section.start,
        )
        assertTrue(
            "Section $index (${section.title}) start (${section.start}) must be <= end (${section.end})",
            section.start <= section.end,
        )
        assertNotMidSurrogate(book.text, section.start, "section[$index].start")
        assertNotMidSurrogate(book.text, section.end, "section[$index].end")
        prevEnd = section.end
    }

    for ((index, issue) in book.issues.withIndex()) {
        assertTrue(
            "Issue $index (${issue.kind}) offset ${issue.offset} out of 0..${book.text.length}",
            issue.offset in 0..book.text.length,
        )
    }
}

internal fun assertNotMidSurrogate(text: String, offset: Int, label: String) {
    if (offset in 1 until text.length) {
        val splitsPair = text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()
        assertFalse("$label at $offset splits a UTF-16 surrogate pair", splitsPair)
    }
}

internal fun BookText.sectionText(section: BookSection): String = text.substring(section.start, section.end)

internal fun writeTempFile(dir: File, name: String, bytes: ByteArray): File =
    File(dir, name).apply { writeBytes(bytes) }

internal fun writeTempText(dir: File, name: String, content: String, charset: Charset = Charsets.UTF_8): File =
    writeTempFile(dir, name, content.toByteArray(charset))

internal fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((path, content) in entries) {
            zip.putNextEntry(ZipEntry(path))
            zip.write(content)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

internal fun zipTextEntries(vararg entries: Pair<String, String>): ByteArray =
    zipBytes(entries.map { (path, content) -> path to content.toByteArray(Charsets.UTF_8) })

internal data class EpubManifestItem(
    val id: String,
    val href: String,
    val mediaType: String = "application/xhtml+xml",
    val properties: String = "",
    val inSpine: Boolean = true,
)

internal fun buildEpubBytes(
    title: String = "测试书名",
    author: String = "测试作者",
    packagePath: String = "OEBPS/content.opf",
    manifest: List<EpubManifestItem>,
    spineIds: List<String> = manifest.filter { it.inSpine }.map { it.id },
    ncxId: String? = null,
    guideReferences: List<Triple<String, String, String>> = emptyList(),
    files: List<Pair<String, ByteArray>>,
): ByteArray {
    val containerXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="$packagePath" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    val manifestXml = manifest.joinToString("\n") { item ->
        val props = if (item.properties.isNotEmpty()) """ properties="${item.properties}"""" else ""
        """    <item id="${item.id}" href="${item.href}" media-type="${item.mediaType}"$props/>"""
    }
    val spineTocAttr = if (ncxId != null) """ toc="$ncxId"""" else ""
    val spineXml = spineIds.joinToString("\n") { id -> """    <itemref idref="$id"/>""" }
    val guideXml = if (guideReferences.isEmpty()) {
        ""
    } else {
        val refs = guideReferences.joinToString("\n") { (type, refTitle, href) ->
            """    <reference type="$type" title="$refTitle" href="$href"/>"""
        }
        "\n  <guide>\n$refs\n  </guide>"
    }

    val opfXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <package version="3.0" xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/">
          <metadata>
            <dc:title>$title</dc:title>
            <dc:creator>$author</dc:creator>
          </metadata>
          <manifest>
        $manifestXml
          </manifest>
          <spine$spineTocAttr>
        $spineXml
          </spine>$guideXml
        </package>
    """.trimIndent()

    val allEntries = buildList {
        add("mimetype" to "application/epub+zip".toByteArray(Charsets.US_ASCII))
        add("META-INF/container.xml" to containerXml.toByteArray(Charsets.UTF_8))
        add(packagePath to opfXml.toByteArray(Charsets.UTF_8))
        addAll(files)
    }
    return zipBytes(allEntries)
}

internal fun xhtmlPage(body: String, head: String = "<title>页面</title>", bodyAttr: String = ""): ByteArray {
    val attr = if (bodyAttr.isNotEmpty()) " $bodyAttr" else ""
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
        <head>$head</head>
        <body$attr>
        $body
        </body>
        </html>
    """.trimIndent().toByteArray(Charsets.UTF_8)
}

internal fun buildDocxBytes(
    documentXml: String,
    stylesXml: String? = null,
    coreXml: String? = null,
): ByteArray {
    val entries = buildList {
        add("word/document.xml" to documentXml.toByteArray(Charsets.UTF_8))
        if (stylesXml != null) add("word/styles.xml" to stylesXml.toByteArray(Charsets.UTF_8))
        if (coreXml != null) add("docProps/core.xml" to coreXml.toByteArray(Charsets.UTF_8))
    }
    return zipBytes(entries)
}
