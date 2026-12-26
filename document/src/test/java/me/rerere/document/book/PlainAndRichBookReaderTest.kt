package me.rerere.document.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset

class PlainAndRichBookReaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---- TXT Encodings ----

    @Test
    fun txtDecodesUtf8Utf16WithAndWithoutBomGb18030AndBig5() {
        val sampleSc = "第一章 初见\n　　那年春天，他一个人走在青石街上，心里想着家里的事。\n\n第二章 别离\n　　风吹过桥头，一切都慢了下来。\n"
        val sampleTc = "第一章 初見\n　　那年春天，他一個人走在青石街上，心裡想著家裡的事。\n\n第二章 別離\n　　風吹過橋頭，一切都慢了下來。\n"

        // UTF-8 without BOM
        val utf8 = BookReader.read(writeTempText(tempFolder.root, "utf8.txt", sampleSc, Charsets.UTF_8), "utf8.txt")
        assertBookInvariants(utf8)
        assertEquals(BookFormat.TEXT, utf8.format)
        assertEquals("UTF-8", utf8.charset)
        assertTrue(utf8.text.contains("青石街上"))

        // UTF-8 with BOM
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + sampleSc.toByteArray(Charsets.UTF_8)
        val utf8Bom = BookReader.read(writeTempFile(tempFolder.root, "utf8bom.txt", utf8BomBytes), "utf8bom.txt")
        assertBookInvariants(utf8Bom)
        assertEquals("UTF-8", utf8Bom.charset)
        assertFalse("BOM must be stripped", utf8Bom.text.startsWith('\uFEFF'))

        // UTF-16LE with BOM
        val utf16LeBomBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + sampleSc.toByteArray(Charsets.UTF_16LE)
        val utf16LeBom = BookReader.read(writeTempFile(tempFolder.root, "le-bom.txt", utf16LeBomBytes), "le-bom.txt")
        assertBookInvariants(utf16LeBom)
        assertEquals("UTF-16LE", utf16LeBom.charset)
        assertEquals(utf8.text, utf16LeBom.text)

        // UTF-16BE with BOM
        val utf16BeBomBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + sampleSc.toByteArray(Charsets.UTF_16BE)
        val utf16BeBom = BookReader.read(writeTempFile(tempFolder.root, "be-bom.txt", utf16BeBomBytes), "be-bom.txt")
        assertBookInvariants(utf16BeBom)
        assertEquals("UTF-16BE", utf16BeBom.charset)
        assertEquals(utf8.text, utf16BeBom.text)

        // UTF-16LE without BOM (with ASCII newlines)
        val asciiRich = "Chapter 1\nLine 1 of the story.\nLine 2.\n\nChapter 2\nLine 3.\n"
        val utf16LeNoBom = BookReader.read(
            writeTempFile(tempFolder.root, "le-nobom.txt", asciiRich.toByteArray(Charsets.UTF_16LE)),
            "le-nobom.txt",
        )
        assertBookInvariants(utf16LeNoBom)
        assertEquals("UTF-16LE", utf16LeNoBom.charset)
        assertTrue(utf16LeNoBom.text.contains("Line 1 of the story."))

        // UTF-16BE without BOM (with ASCII newlines)
        val utf16BeNoBom = BookReader.read(
            writeTempFile(tempFolder.root, "be-nobom.txt", asciiRich.toByteArray(Charsets.UTF_16BE)),
            "be-nobom.txt",
        )
        assertBookInvariants(utf16BeNoBom)
        assertEquals("UTF-16BE", utf16BeNoBom.charset)
        assertTrue(utf16BeNoBom.text.contains("Line 1 of the story."))

        // GB18030
        val gb18030 = BookReader.read(
            writeTempFile(tempFolder.root, "gb.txt", sampleSc.toByteArray(Charset.forName("GB18030"))),
            "gb.txt",
        )
        assertBookInvariants(gb18030)
        assertEquals("GB18030", gb18030.charset)
        assertTrue(gb18030.text.contains("青石街上"))

        // Big5
        val big5 = BookReader.read(
            writeTempFile(tempFolder.root, "big5.txt", sampleTc.toByteArray(Charset.forName("Big5"))),
            "big5.txt",
        )
        assertBookInvariants(big5)
        assertEquals("Big5", big5.charset)
        assertTrue(big5.text.contains("心裡想著家裡的事"))
    }

    @Test
    fun chineseNovelInUtf16LeWithoutBomWithFullWidthIndentAndYiIsDetected() {
        // Common Chinese novel paragraphs begin with two U+3000 full-width spaces (0x00 0x30 in UTF-16LE)
        // and frequently use U+4E00 '一' (0x00 0x4E in UTF-16LE), which put zero bytes at even offsets.
        val novel = buildString {
            append("第一章 雨夜\n")
            repeat(12) { idx ->
                append("　　一个人站在檐下，一阵冷风吹过，一切都安静了下来，第${idx + 1}段。\n")
            }
            append("\n第二章 清晨\n")
            repeat(12) {
                append("　　一轮红日升起，一声鸟鸣划破长空。\n")
            }
        }
        val bytes = novel.toByteArray(Charsets.UTF_16LE)
        val book = BookReader.read(writeTempFile(tempFolder.root, "cn-utf16le.txt", bytes), "cn-utf16le.txt")
        assertBookInvariants(book)
        assertEquals("UTF-16LE", book.charset)
        assertTrue("Chinese UTF-16LE text should decode intact", book.text.contains("一个人站在檐下"))
        assertEquals(listOf("第一章 雨夜", "第二章 清晨"), book.sections.map { it.title })
    }

    @Test
    fun pureChineseUtf16LeWithoutBomOrZeroBytesIsDetected() {
        // Pure Chinese UTF-16LE without ASCII/newlines/U+3000/U+4E00 contains no 0x00 bytes at all.
        val text = "那年春天，他坐在青石桥边看水，心里想着家里的老屋和远方的朋友，风吹过柳树，河面泛起细碎波纹。"
        val bytes = text.toByteArray(Charsets.UTF_16LE)
        assertTrue("Test precondition: bytes contain no zero byte", bytes.none { it.toInt() == 0 })

        val book = BookReader.read(writeTempFile(tempFolder.root, "cn-nozero-utf16le.txt", bytes), "cn-nozero-utf16le.txt")
        assertBookInvariants(book)
        assertEquals("UTF-16LE", book.charset)
        assertEquals(text, book.text)
    }

    @Test
    fun utf8WithAFewBadBytesStaysUtf8AndReportsGarbled() {
        val goodPrefix = "第一章 残页\n　　这是一个完整的中文段落，用来保证大部分字节都是合法的编码，以便程序判断原文件确实是中文文本而不是其他编码。".toByteArray(Charsets.UTF_8)
        val goodSuffix = "后续文字依然清楚可读，没有整体变成乱码。\n".toByteArray(Charsets.UTF_8)
        val broken = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val bytes = goodPrefix + broken + goodSuffix

        val book = BookReader.read(writeTempFile(tempFolder.root, "broken-utf8.txt", bytes), "broken-utf8.txt")
        assertBookInvariants(book)
        assertEquals("UTF-8", book.charset)
        assertTrue(book.text.contains("这是一个完整的中文段落"))
        assertTrue(book.text.contains("后续文字依然清楚可读"))
        val garbled = book.issues.filter { it.kind == BookIssueKind.GARBLED }
        assertEquals("Expected one GARBLED issue for the section", 1, garbled.size)
        assertEquals(2, garbled.single().count)
    }

    @Test
    fun shortPlainTextBecomesSingleSection() {
        val book = BookReader.read(
            writeTempText(tempFolder.root, "《短篇》.txt", "天刚蒙蒙亮，街角豆浆铺就冒起了白气。"),
            "《短篇》.txt",
        )
        assertBookInvariants(book)
        assertEquals("短篇", book.title)
        assertEquals(1, book.sections.size)
        assertEquals(0, book.sections.single().start)
        assertEquals(book.text.length, book.sections.single().end)
    }

    // ---- TXT Chapter Detection ----

    @Test
    fun chineseChaptersVolumesSpecialsAndFalsePositiveProse() {
        val text = """
            楔子
            寒风掠过荒原。

            第一卷 北风
            卷首短语。

            第一章 初到京城
            第一回见到他，我心里便是一惊。
            第三章里写道，……
            第三章里写道，那年冬天大雪封山。

            第十二回 夜访旧宅
            院里古槐沙沙作响。

            番外 旧事
            多年以后他仍记得那盏灯。
        """.trimIndent()

        val book = BookReader.read(writeTempText(tempFolder.root, "chapters.txt", text), "chapters.txt")
        assertBookInvariants(book)
        assertEquals(
            listOf(
                "楔子" to 2,
                "第一卷 北风" to 1,
                "第一章 初到京城" to 2,
                "第十二回 夜访旧宅" to 2,
                "番外 旧事" to 2,
            ),
            book.sections.map { it.title to it.level },
        )
        val ch1Body = book.sectionText(book.sections[2])
        assertTrue(ch1Body.contains("第一回见到他"))
        assertTrue(ch1Body.contains("第三章里写道，……"))
        assertTrue(ch1Body.contains("第三章里写道，那年冬天大雪封山。"))
    }

    @Test
    fun englishChaptersAndVolumesDetected() {
        val text = """
            Prologue
            Before the storm arrived, the harbor was silent.

            Part 1 The Crossing
            A brief epigraph.

            Chapter 1 Fog
            Chapter 1 was where he started, and he never looked back.

            Chapter 2 Harbor
            Lanterns flickered along the pier.

            Epilogue
            Spring returned to the coast.
        """.trimIndent()

        val book = BookReader.read(writeTempText(tempFolder.root, "english.txt", text), "english.txt")
        assertBookInvariants(book)
        assertEquals(
            listOf(
                "Prologue" to 2,
                "Part 1 The Crossing" to 1,
                "Chapter 1 Fog" to 2,
                "Chapter 2 Harbor" to 2,
                "Epilogue" to 2,
            ),
            book.sections.map { it.title to it.level },
        )
        assertTrue(
            "Prose sentence mentioning Chapter 1 must remain inside Chapter 1 body",
            book.sectionText(book.sections[2]).contains("Chapter 1 was where he started"),
        )
    }

    @Test
    fun pureNumberedChaptersDetectedWhenConsecutive() {
        val text = """
            1 启程
            天还没亮他就出发了。

            2 渡河
            渡口只有一条小木船。

            3 投宿
            傍晚时分才看见灯火。
        """.trimIndent()

        val book = BookReader.read(writeTempText(tempFolder.root, "numbered.txt", text), "numbered.txt")
        assertBookInvariants(book)
        assertEquals(listOf("1 启程", "2 渡河", "3 投宿"), book.sections.map { it.title })

        val bareNumbers = "1\n第一段故事。\n\n2\n第二段故事。\n\n3\n第三段故事。\n"
        val book2 = BookReader.read(writeTempText(tempFolder.root, "bare.txt", bareNumbers), "bare.txt")
        assertBookInvariants(book2)
        assertEquals(listOf("1", "2", "3"), book2.sections.map { it.title })
    }

    @Test
    fun txtWithLeadingPastedContentsCollapsesTocToSupplement() {
        val text = """
            第一章 初遇
            第二章 离别
            第三章 重逢
            第四章 归途

            第一章 初遇
            桥边柳絮纷飞。

            第二章 离别
            渡口钟声响起。

            第三章 重逢
            茶馆里忽然安静下来。

            第四章 归途
            晚霞铺满整条长街。
        """.trimIndent()

        val book = BookReader.read(writeTempText(tempFolder.root, "pasted-toc.txt", text), "pasted-toc.txt")
        assertBookInvariants(book)
        assertEquals(
            listOf("目录", "第一章 初遇", "第二章 离别", "第三章 重逢", "第四章 归途"),
            book.sections.map { it.title },
        )
        assertEquals(BookSectionKind.SUPPLEMENT, book.sections[0].kind)
        for (i in 1..4) {
            assertEquals(BookSectionKind.BODY, book.sections[i].kind)
        }
        assertTrue(book.sectionText(book.sections[1]).contains("桥边柳絮纷飞"))
        assertTrue(book.sectionText(book.sections[4]).contains("晚霞铺满整条长街"))
    }

    @Test
    fun longChapterlessTextSplitsOnParagraphsAndNeverSplitsSurrogatePairs() {
        // Part 1: multi-paragraph long text (> 20,000 chars) should split at newline boundaries.
        val paragraph = "这是一段用来测试长文切分的普通叙述文字，每段结尾都有换行符。\n"
        val manyParagraphs = paragraph.repeat(900) // ~27,000 chars
        val book1 = BookReader.read(writeTempText(tempFolder.root, "long-para.txt", manyParagraphs), "long-para.txt")
        assertBookInvariants(book1)
        assertTrue("Expected multiple segments, got ${book1.sections.size}", book1.sections.size >= 2)
        for (i in 0 until book1.sections.lastIndex) {
            val seg = book1.sectionText(book1.sections[i])
            assertTrue("Segment $i should end at a paragraph newline", seg.endsWith('\n'))
        }

        // Part 2: single huge paragraph with a surrogate pair straddling offset 10,000 (9999..10000).
        val emoji = "\uD83D\uDE00" // 😀 (2 UTF-16 code units)
        val noNewlines = "字".repeat(9_999) + emoji + "文".repeat(15_000)
        val book2 = BookReader.read(writeTempText(tempFolder.root, "long-surrogate.txt", noNewlines), "long-surrogate.txt")
        assertBookInvariants(book2)
        assertTrue("Expected multiple segments", book2.sections.size >= 2)
        val reconstructed = book2.sections.joinToString("") { book2.sectionText(it) }
        assertEquals(noNewlines, reconstructed)
    }

    // ---- Markdown ----

    @Test
    fun markdownIgnoresHeadingsInCodeFencesAndKeepsBodySymbols() {
        val md = """
            # 第一卷 起点

            这里保留 **加粗**、_斜体_、`行内代码`、> 引用标记和 - 列表符号。

            ```python
            # 这不是章节标题
            ## 这也不是标题
            print("hello")
            ```

            ~~~text
            # 波浪线代码块里的井号也不是标题
            ~~~

            ## 第一章 风起

            正文照旧保留 *星号*。

            ## 第二章 云涌

            故事继续向前。
        """.trimIndent()

        val book = BookReader.read(writeTempText(tempFolder.root, "novel.md", md), "novel.md")
        assertBookInvariants(book)
        assertEquals(BookFormat.MARKDOWN, book.format)
        assertEquals(
            listOf("第一卷 起点" to 1, "第一章 风起" to 2, "第二章 云涌" to 2),
            book.sections.map { it.title to it.level },
        )
        assertTrue("Markdown symbols in body must be preserved", book.text.contains("**加粗**"))
        assertTrue("Markdown symbols in body must be preserved", book.text.contains("_斜体_"))
        assertTrue("Markdown symbols in body must be preserved", book.text.contains("*星号*"))
        assertTrue("Code block body stays inside volume intro", book.sectionText(book.sections[0]).contains("# 这不是章节标题"))
    }

    // ---- HTML ----

    @Test
    fun htmlExtractsTitleHeadingsDeclaredCharsetAndAutoDetectsWithoutExtension() {
        val gbk = Charset.forName("GBK")
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="GBK"/>
              <title>江南旧梦</title>
              <script>alert("ignore")</script>
            </head>
            <body>
              <h1>第一章 烟雨</h1>
              <p>　　乌篷船穿过石桥。</p>
              <h1>第二章 晚钟</h1>
              <p>钟声远远传来。</p>
            </body>
            </html>
        """.trimIndent().toByteArray(gbk)

        val book = BookReader.read(writeTempFile(tempFolder.root, "story.html", html), "story.html")
        assertBookInvariants(book)
        assertEquals(BookFormat.HTML, book.format)
        assertEquals("江南旧梦", book.title)
        assertEquals(listOf("第一章 烟雨", "第二章 晚钟"), book.sections.map { it.title })
        assertTrue(book.text.contains("　　乌篷船穿过石桥。"))
        assertFalse(book.text.contains("alert"))

        val autoDetected = BookReader.read(
            writeTempText(tempFolder.root, "page.txt", "<!doctype html><html><body><h2>第一章 甲</h2><p>正文甲</p><h2>第二章 乙</h2><p>正文乙</p></body></html>"),
            "page.txt",
        )
        assertBookInvariants(autoDetected)
        assertEquals(BookFormat.HTML, autoDetected.format)
        assertEquals(listOf("第一章 甲", "第二章 乙"), autoDetected.sections.map { it.title })
    }

    // ---- DOCX ----

    @Test
    fun docxReadsHeadingStylesOutlineLevelsTablesLineBreaksAndSkipsDeletionsAndFieldCodes() {
        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="paragraph" w:styleId="1">
                <w:name w:val="heading 1"/>
              </w:style>
              <w:style w:type="paragraph" w:styleId="MySubHeading">
                <w:name w:val="Sub"/>
                <w:pPr><w:outlineLvl w:val="1"/></w:pPr>
              </w:style>
            </w:styles>
        """.trimIndent()

        val coreXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
                               xmlns:dc="http://purl.org/dc/elements/1.1/">
              <dc:title>长街纪事</dc:title>
              <dc:creator>周远</dc:creator>
            </cp:coreProperties>
        """.trimIndent()

        val docXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p>
                  <w:pPr><w:pStyle w:val="1"/></w:pPr>
                  <w:r><w:t>第一卷 街巷</w:t></w:r>
                </w:p>
                <w:p>
                  <w:pPr><w:pStyle w:val="MySubHeading"/></w:pPr>
                  <w:r><w:t>第一章 早市</w:t></w:r>
                </w:p>
                <w:p>
                  <w:r><w:t>保留文字</w:t></w:r>
                  <w:del><w:r><w:delText>已删除修订</w:delText></w:r></w:del>
                  <w:r><w:instrText>TOC \o "1-3"</w:instrText></w:r>
                  <w:r><w:br/><w:t>换行后的句子</w:t></w:r>
                </w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>表格甲</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>表格乙</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
                <w:p>
                  <w:pPr><w:outlineLvl w:val="1"/></w:pPr>
                  <w:r><w:t>第二章 夜市</w:t></w:r>
                </w:p>
                <w:p>
                  <w:r><w:t>灯笼亮了起来。</w:t></w:r>
                </w:p>
              </w:body>
            </w:document>
        """.trimIndent()

        val docx = buildDocxBytes(docXml, stylesXml, coreXml)
        val book = BookReader.read(writeTempFile(tempFolder.root, "story.docx", docx), "story.docx")
        assertBookInvariants(book)
        assertEquals(BookFormat.DOCX, book.format)
        assertEquals("长街纪事", book.title)
        assertEquals("周远", book.author)
        assertEquals(
            listOf("第一卷 街巷" to 1, "第一章 早市" to 2, "第二章 夜市" to 2),
            book.sections.map { it.title to it.level },
        )
        assertTrue(book.text.contains("保留文字\n换行后的句子"))
        assertTrue(book.text.contains("表格甲"))
        assertTrue(book.text.contains("表格乙"))
        assertFalse("Deleted revision must not enter body", book.text.contains("已删除修订"))
        assertFalse("Field instruction code must not enter body", book.text.contains("TOC"))
    }

    // ---- Bad Files ----

    @Test
    fun badFilesThrowBookReadExceptionWithAppropriateFailure() {
        fun assertFailure(name: String, bytes: ByteArray, expected: BookReadFailure) {
            try {
                BookReader.read(writeTempFile(tempFolder.root, name, bytes), name)
                fail("Expected $expected for $name")
            } catch (error: BookReadException) {
                assertEquals("Unexpected failure for $name", expected, error.failure)
            }
        }

        // Empty file & whitespace-only file
        assertFailure("empty.txt", ByteArray(0), BookReadFailure.EMPTY)
        assertFailure("blank.txt", "   \n\t\n ".toByteArray(Charsets.UTF_8), BookReadFailure.EMPTY)

        // PDF
        assertFailure("doc.pdf", "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".toByteArray(Charsets.US_ASCII), BookReadFailure.UNSUPPORTED)

        // Legacy DOC (OLE2 compound file magic)
        assertFailure(
            "old.doc",
            byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()),
            BookReadFailure.UNSUPPORTED,
        )

        // Random zip (neither EPUB nor DOCX)
        val randomZip = zipTextEntries("readme.txt" to "hello world")
        assertFailure("archive.zip", randomZip, BookReadFailure.UNSUPPORTED)

        // Truncated EPUB
        val validEpub = buildEpubBytes(
            manifest = listOf(EpubManifestItem("c1", "c1.xhtml")),
            files = listOf("OEBPS/c1.xhtml" to xhtmlPage("<p>完整内容</p>")),
        )
        val truncated = validEpub.copyOf(validEpub.size / 2)
        assertFailure("truncated.epub", truncated, BookReadFailure.DAMAGED)

        // Non-zip content with .epub extension
        assertFailure("not-a-zip.epub", "just plain text".toByteArray(Charsets.UTF_8), BookReadFailure.DAMAGED)

        // Corrupt XML inside DOCX
        val brokenDocx = buildDocxBytes("<w:document><w:body><w:p><w:t>unclosed")
        assertFailure("broken.docx", brokenDocx, BookReadFailure.DAMAGED)
    }
}
