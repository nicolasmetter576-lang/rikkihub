package me.rerere.document.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.Charset

class EpubBookReaderTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun epub2NcxTwoLevelVolumesAndChapters() {
        val ncx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <navMap>
                <navPoint id="v1">
                  <navLabel><text>第一卷 青山</text></navLabel>
                  <content src="vol1.xhtml"/>
                  <navPoint id="c1">
                    <navLabel><text>第一章 入山</text></navLabel>
                    <content src="ch1.xhtml"/>
                  </navPoint>
                  <navPoint id="c2">
                    <navLabel><text>第二章 问路</text></navLabel>
                    <content src="ch2.xhtml"/>
                  </navPoint>
                </navPoint>
                <navPoint id="v2">
                  <navLabel><text>第二卷 长河</text></navLabel>
                  <content src="ch3.xhtml"/>
                  <navPoint id="c3">
                    <navLabel><text>第三章 渡口</text></navLabel>
                    <content src="ch3.xhtml"/>
                  </navPoint>
                </navPoint>
              </navMap>
            </ncx>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            title = "山水行",
            author = "林青",
            manifest = listOf(
                EpubManifestItem("ncx", "toc.ncx", "application/x-dtbncx+xml", inSpine = false),
                EpubManifestItem("v1", "vol1.xhtml"),
                EpubManifestItem("c1", "ch1.xhtml"),
                EpubManifestItem("c2", "ch2.xhtml"),
                EpubManifestItem("c3", "ch3.xhtml"),
            ),
            ncxId = "ncx",
            files = listOf(
                "OEBPS/toc.ncx" to ncx,
                "OEBPS/vol1.xhtml" to xhtmlPage("<h1>第一卷 青山</h1><p>卷首题记。</p>"),
                "OEBPS/ch1.xhtml" to xhtmlPage("<h2>第一章 入山</h2><p>晨雾漫过石阶。</p>"),
                "OEBPS/ch2.xhtml" to xhtmlPage("<h2>第二章 问路</h2><p>老樵夫指了指北坡。</p>"),
                "OEBPS/ch3.xhtml" to xhtmlPage("<h2>第三章 渡口</h2><p>渡船靠岸时天色已暗。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "ncx.epub", epub), "ncx.epub")
        assertBookInvariants(book)
        assertEquals(BookFormat.EPUB, book.format)
        assertEquals("山水行", book.title)
        assertEquals("林青", book.author)
        assertEquals(
            listOf("第一卷 青山" to 1, "第一章 入山" to 2, "第二章 问路" to 2, "第二卷 长河" to 1, "第三章 渡口" to 2),
            book.sections.map { it.title to it.level },
        )
        assertTrue(book.sectionText(book.sections[0]).contains("卷首题记"))
        assertTrue(book.sectionText(book.sections[1]).contains("晨雾漫过石阶"))
        assertTrue(book.sectionText(book.sections[2]).contains("老樵夫"))
        assertEquals("Empty volume header before chapter 3", book.sections[3].start, book.sections[3].end)
        assertTrue(book.sectionText(book.sections[4]).contains("渡船靠岸"))
        assertTrue("Volume with child should not be reported empty", book.issues.isEmpty())
    }

    @Test
    fun epub3NavTwoLevelWithLinklessVolumeSpan() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <head><title>目录</title></head>
            <body>
              <nav epub:type="toc">
                <ol>
                  <li>
                    <span>第一卷 雾起</span>
                    <ol>
                      <li><a href="c1.xhtml">第一章 启程</a></li>
                      <li><a href="c2.xhtml">第二章 客栈</a></li>
                    </ol>
                  </li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            title = "雾起时",
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("c1", "c1.xhtml"),
                EpubManifestItem("c2", "c2.xhtml"),
            ),
            files = listOf(
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/c1.xhtml" to xhtmlPage("<h2>第一章 启程</h2><p>马车驶出城门。</p>"),
                "OEBPS/c2.xhtml" to xhtmlPage("<h2>第二章 客栈</h2><p>灯火在雨里摇晃。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "nav.epub", epub), "nav.epub")
        assertBookInvariants(book)
        assertEquals(
            listOf("第一卷 雾起" to 1, "第一章 启程" to 2, "第二章 客栈" to 2),
            book.sections.map { it.title to it.level },
        )
        assertEquals(0, book.sections[0].start)
        assertEquals(0, book.sections[0].end)
        assertTrue(book.sectionText(book.sections[1]).contains("马车驶出城门"))
        assertTrue(book.sectionText(book.sections[2]).contains("灯火在雨里摇晃"))
        assertTrue(book.issues.isEmpty())
    }

    @Test
    fun multipleChaptersInSingleFileByAnchors() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="all.xhtml#ch1">第一章 初雪</a></li>
                  <li><a href="all.xhtml#ch2">第二章 炉火</a></li>
                  <li><a href="all.xhtml#ch3">第三章 远客</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val combined = xhtmlPage(
            """
            <h2 id="ch1">第一章 初雪</h2>
            <p>屋檐垂下冰棱。</p>
            <a name="ch2"></a>
            <h2>第二章 炉火</h2>
            <p>炭盆噼啪作响。</p>
            <div id="ch3"><h2>第三章 远客</h2><p>院门忽然被人叩响。</p></div>
            """.trimIndent(),
        )

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("all", "all.xhtml"),
            ),
            files = listOf("OEBPS/nav.xhtml" to nav, "OEBPS/all.xhtml" to combined),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "anchors.epub", epub), "anchors.epub")
        assertBookInvariants(book)
        assertEquals(listOf("第一章 初雪", "第二章 炉火", "第三章 远客"), book.sections.map { it.title })
        assertTrue(book.sectionText(book.sections[0]).contains("屋檐垂下冰棱"))
        assertFalse(book.sectionText(book.sections[0]).contains("炭盆"))
        assertTrue(book.sectionText(book.sections[1]).contains("炭盆噼啪作响"))
        assertFalse(book.sectionText(book.sections[1]).contains("院门"))
        assertTrue(book.sectionText(book.sections[2]).contains("院门忽然被人叩响"))
    }

    @Test
    fun singleChapterSpanningMultipleSpineFiles() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="ch1_a.xhtml">第一章 长夜</a></li>
                  <li><a href="ch2.xhtml">第二章 破晓</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("c1a", "ch1_a.xhtml"),
                EpubManifestItem("c1b", "ch1_b.xhtml"),
                EpubManifestItem("c2", "ch2.xhtml"),
            ),
            files = listOf(
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/ch1_a.xhtml" to xhtmlPage("<h2>第一章 长夜</h2><p>上半段内容。</p>"),
                "OEBPS/ch1_b.xhtml" to xhtmlPage("<p>下半段接续内容。</p>"),
                "OEBPS/ch2.xhtml" to xhtmlPage("<h2>第二章 破晓</h2><p>天边泛起鱼肚白。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "span.epub", epub), "span.epub")
        assertBookInvariants(book)
        assertEquals(listOf("第一章 长夜", "第二章 破晓"), book.sections.map { it.title })
        val ch1 = book.sectionText(book.sections[0])
        assertTrue("Chapter 1 must contain first spine file", ch1.contains("上半段内容"))
        assertTrue("Chapter 1 must also contain second spine file", ch1.contains("下半段接续内容"))
        assertFalse(ch1.contains("鱼肚白"))
        assertTrue(book.sectionText(book.sections[1]).contains("鱼肚白"))
    }

    @Test
    fun brokenAnchorsRecoverByMatchingTitles() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="story.xhtml#missing-1">第一章 雨巷</a></li>
                  <li><a href="story.xhtml#missing-2">第二章 旧伞</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val story = xhtmlPage(
            """
            <p>第一章 雨巷</p>
            <p>青石板被雨水洗得发亮。</p>
            <p>第二章 旧伞</p>
            <p>油纸伞骨已经松动。</p>
            """.trimIndent(),
        )

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("s", "story.xhtml"),
            ),
            files = listOf("OEBPS/nav.xhtml" to nav, "OEBPS/story.xhtml" to story),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "broken-anchor.epub", epub), "broken-anchor.epub")
        assertBookInvariants(book)
        assertEquals(listOf("第一章 雨巷", "第二章 旧伞"), book.sections.map { it.title })
        assertTrue(book.sectionText(book.sections[0]).contains("青石板"))
        assertFalse(book.sectionText(book.sections[0]).contains("油纸伞"))
        assertTrue(book.sectionText(book.sections[1]).contains("油纸伞"))
    }

    @Test
    fun epubWithoutTocFallsBackToHeadingsOrSpinePages() {
        val withHeadings = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("c1", "c1.xhtml"),
                EpubManifestItem("c2", "c2.xhtml"),
            ),
            files = listOf(
                "OEBPS/c1.xhtml" to xhtmlPage("<h1>第一章 晨光</h1><p>第一段正文。</p>"),
                "OEBPS/c2.xhtml" to xhtmlPage("<h1>第二章 暮色</h1><p>第二段正文。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "no-toc.epub", withHeadings), "no-toc.epub")
        assertBookInvariants(book)
        assertEquals(listOf("第一章 晨光", "第二章 暮色"), book.sections.map { it.title })
        assertTrue(book.sectionText(book.sections[0]).contains("第一段正文"))
        assertTrue(book.sectionText(book.sections[1]).contains("第二段正文"))

        val plainPages = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("p1", "p1.xhtml"),
                EpubManifestItem("p2", "p2.xhtml"),
            ),
            files = listOf(
                "OEBPS/p1.xhtml" to xhtmlPage("<p>第一页故事正文，没有标题标签。</p>"),
                "OEBPS/p2.xhtml" to xhtmlPage("<p>第二页故事正文，也没有标题标签。</p>"),
            ),
        )

        val book2 = BookReader.read(writeTempFile(tempFolder.root, "no-toc-pages.epub", plainPages), "no-toc-pages.epub")
        assertBookInvariants(book2)
        assertEquals(2, book2.sections.size)
        assertTrue(book2.sectionText(book2.sections[0]).contains("第一页故事正文"))
        assertTrue(book2.sectionText(book2.sections[1]).contains("第二页故事正文"))
    }

    @Test
    fun tocPointingToMissingFileRecordsIssueAndKeepsOtherChapters() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="ch1.xhtml">第一章 尚存</a></li>
                  <li><a href="missing.xhtml">第二章 丢失</a></li>
                  <li><a href="ch3.xhtml">第三章 后续</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("c1", "ch1.xhtml"),
                EpubManifestItem("c2", "missing.xhtml"),
                EpubManifestItem("c3", "ch3.xhtml"),
            ),
            files = listOf(
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/ch1.xhtml" to xhtmlPage("<h2>第一章 尚存</h2><p>第一章正文完好。</p>"),
                "OEBPS/ch3.xhtml" to xhtmlPage("<h2>第三章 后续</h2><p>第三章正文完好。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "missing.epub", epub), "missing.epub")
        assertBookInvariants(book)
        assertTrue(
            "Should report MISSING_FILE for missing.xhtml, got ${book.issues}",
            book.issues.any { it.kind == BookIssueKind.MISSING_FILE && it.detail == "missing.xhtml" },
        )
        assertTrue(book.text.contains("第一章正文完好"))
        assertTrue(book.text.contains("第三章正文完好"))
    }

    @Test
    fun relativePathsPercentEncodingAndCaseMismatchResolve() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="../Text/Chapter%201%20%E7%AC%AC%E4%B8%80%E7%AB%A0.xhtml">第一章 编码路径</a></li>
                  <li><a href="../Text/Chapter+2.XHTML">第二章 大小写与加号</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            packagePath = "OEBPS/content.opf",
            manifest = listOf(
                EpubManifestItem("nav", "toc/nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("c1", "Text/Chapter%201%20%E7%AC%AC%E4%B8%80%E7%AB%A0.xhtml"),
                EpubManifestItem("c2", "Text/Chapter+2.XHTML"),
            ),
            files = listOf(
                "OEBPS/toc/nav.xhtml" to nav,
                "OEBPS/Text/Chapter 1 第一章.xhtml" to xhtmlPage("<h2>第一章 编码路径</h2><p>百分号路径已解开。</p>"),
                "OEBPS/text/chapter+2.xhtml" to xhtmlPage("<h2>第二章 大小写与加号</h2><p>大小写不一致也读到了。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "paths.epub", epub), "paths.epub")
        assertBookInvariants(book)
        assertTrue("No missing file issues expected, got ${book.issues}", book.issues.isEmpty())
        assertEquals(listOf("第一章 编码路径", "第二章 大小写与加号"), book.sections.map { it.title })
        assertTrue(book.sectionText(book.sections[0]).contains("百分号路径已解开"))
        assertTrue(book.sectionText(book.sections[1]).contains("大小写不一致也读到了"))
    }

    @Test
    fun gbkEncodedPageAndSelfClosingTitleTag() {
        val gbk = Charset.forName("GBK")
        val gbkPage = """
            <?xml version="1.0" encoding="GBK"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
            <head><title/></head>
            <body>
              <h2>第一章 旧编码</h2>
              <p>这是用国标编码写成的章节正文，不该出现乱码。</p>
            </body>
            </html>
        """.trimIndent().toByteArray(gbk)

        val secondPage = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml">
            <head><title/></head>
            <body>
              <h2>第二章 自闭合标题</h2>
              <p>自闭合标题标签后面的正文必须保留。</p>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("c1", "c1.xhtml"),
                EpubManifestItem("c2", "c2.xhtml"),
            ),
            files = listOf(
                "OEBPS/c1.xhtml" to gbkPage,
                "OEBPS/c2.xhtml" to secondPage,
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "gbk-title.epub", epub), "gbk-title.epub")
        assertBookInvariants(book)
        assertTrue("Should not have garbled chars: ${book.issues}", book.issues.none { it.kind == BookIssueKind.GARBLED })
        assertTrue(book.text.contains("这是用国标编码写成的章节正文"))
        assertTrue(book.text.contains("自闭合标题标签后面的正文必须保留"))
        assertEquals(listOf("第一章 旧编码", "第二章 自闭合标题"), book.sections.map { it.title })
    }

    @Test
    fun encryptedContentThrowsEncryptedWhileFontObfuscationSucceeds() {
        val encryptedXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                        xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
              <enc:EncryptedData>
                <enc:CipherData>
                  <enc:CipherReference URI="OEBPS/c1.xhtml"/>
                </enc:CipherData>
              </enc:EncryptedData>
            </encryption>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val encryptedEpub = buildEpubBytes(
            manifest = listOf(EpubManifestItem("c1", "c1.xhtml")),
            files = listOf(
                "META-INF/encryption.xml" to encryptedXml,
                "OEBPS/c1.xhtml" to xhtmlPage("<p>加密正文</p>"),
            ),
        )

        try {
            BookReader.read(writeTempFile(tempFolder.root, "drm.epub", encryptedEpub), "drm.epub")
            fail("Expected BookReadException(ENCRYPTED)")
        } catch (error: BookReadException) {
            assertEquals(BookReadFailure.ENCRYPTED, error.failure)
        }

        val fontObfuscationXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
                        xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
              <enc:EncryptedData>
                <enc:EncryptionMethod Algorithm="http://www.idpf.org/2008/embedding"/>
                <enc:CipherData>
                  <enc:CipherReference URI="OEBPS/Fonts/Song.otf"/>
                </enc:CipherData>
              </enc:EncryptedData>
            </encryption>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val obfuscatedEpub = buildEpubBytes(
            manifest = listOf(EpubManifestItem("c1", "c1.xhtml")),
            files = listOf(
                "META-INF/encryption.xml" to fontObfuscationXml,
                "OEBPS/Fonts/Song.otf" to byteArrayOf(1, 2, 3, 4),
                "OEBPS/c1.xhtml" to xhtmlPage("<h2>第一章 正常阅读</h2><p>字体混淆不影响正文。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "font.epub", obfuscatedEpub), "font.epub")
        assertBookInvariants(book)
        assertTrue(book.text.contains("字体混淆不影响正文"))
    }

    @Test
    fun coverCopyrightTocAreSupplementWhilePrefaceIsBodyAndLeadingPrefaceIsKept() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <head><title>目录</title></head>
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="cover.xhtml">封面</a></li>
                  <li><a href="copyright.xhtml">版权页</a></li>
                  <li><a href="nav.xhtml">目录</a></li>
                  <li><a href="ch1.xhtml">第一章 开端</a></li>
                  <li><a href="ch2.xhtml">第二章 发展</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("preface", "preface.xhtml"),
                EpubManifestItem("cover", "cover.xhtml"),
                EpubManifestItem("copy", "copyright.xhtml"),
                EpubManifestItem("nav", "nav.xhtml", properties = "nav"),
                EpubManifestItem("c1", "ch1.xhtml"),
                EpubManifestItem("c2", "ch2.xhtml"),
            ),
            guideReferences = listOf(
                Triple("cover", "封面", "cover.xhtml"),
                Triple("copyright-page", "版权页", "copyright.xhtml"),
            ),
            files = listOf(
                "OEBPS/preface.xhtml" to xhtmlPage("<h2>序言</h2><p>作者写给读者的几句话，位于目录之前。</p>"),
                "OEBPS/cover.xhtml" to xhtmlPage("<p>书名封面文字</p>", bodyAttr = """epub:type="cover""""),
                "OEBPS/copyright.xhtml" to xhtmlPage("<p>版权所有 ISBN 978-7-000-00000-0</p>"),
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/ch1.xhtml" to xhtmlPage("<h2>第一章 开端</h2><p>故事从这里开始。</p>"),
                "OEBPS/ch2.xhtml" to xhtmlPage("<h2>第二章 发展</h2><p>风起于青萍之末。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "kinds.epub", epub), "kinds.epub")
        assertBookInvariants(book)

        val byTitle = book.sections.associateBy { it.title }
        assertTrue("Leading preface before TOC must not be lost", book.text.contains("作者写给读者的几句话"))
        assertEquals("Preface must be BODY", BookSectionKind.BODY, byTitle.getValue("序言").kind)
        assertEquals("Cover must be SUPPLEMENT", BookSectionKind.SUPPLEMENT, byTitle.getValue("封面").kind)
        assertEquals("Copyright must be SUPPLEMENT", BookSectionKind.SUPPLEMENT, byTitle.getValue("版权页").kind)
        assertEquals("TOC page must be SUPPLEMENT", BookSectionKind.SUPPLEMENT, byTitle.getValue("目录").kind)
        assertEquals("Chapter 1 must be BODY", BookSectionKind.BODY, byTitle.getValue("第一章 开端").kind)
        assertEquals("Chapter 2 must be BODY", BookSectionKind.BODY, byTitle.getValue("第二章 发展").kind)
    }

    @Test
    fun imageOnlyCoverBeforeFirstBodyPageDoesNotMarkPrefaceOrChapterAsSupplement() {
        val nav = """
            <?xml version="1.0" encoding="UTF-8"?>
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
            <body>
              <nav epub:type="toc">
                <ol>
                  <li><a href="preface.xhtml">序言</a></li>
                  <li><a href="ch1.xhtml">第一章 正文</a></li>
                </ol>
              </nav>
            </body>
            </html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val epub = buildEpubBytes(
            manifest = listOf(
                EpubManifestItem("nav", "nav.xhtml", properties = "nav", inSpine = false),
                EpubManifestItem("cover", "cover.xhtml"),
                EpubManifestItem("preface", "preface.xhtml"),
                EpubManifestItem("c1", "ch1.xhtml"),
            ),
            guideReferences = listOf(Triple("cover", "Cover", "cover.xhtml")),
            files = listOf(
                "OEBPS/nav.xhtml" to nav,
                "OEBPS/cover.xhtml" to xhtmlPage("""<div><img src="cover.jpg" alt=""/></div>""", bodyAttr = """epub:type="cover""""),
                "OEBPS/preface.xhtml" to xhtmlPage("<h2>序言</h2><p>这是一篇正式的序言。</p>"),
                "OEBPS/ch1.xhtml" to xhtmlPage("<h2>第一章 正文</h2><p>真正的故事正文。</p>"),
            ),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "img-cover.epub", epub), "img-cover.epub")
        assertBookInvariants(book)
        val preface = book.sections.first { it.title == "序言" }
        val ch1 = book.sections.first { it.title == "第一章 正文" }
        assertEquals("Preface after image-only cover must stay BODY", BookSectionKind.BODY, preface.kind)
        assertEquals("Chapter 1 must stay BODY", BookSectionKind.BODY, ch1.kind)
    }

    @Test
    fun bodyExtractionPreservesParagraphsBreaksIndentsAndStripsNoiseAndMarkdown() {
        val page = xhtmlPage(
            """
            <style>.hidden { color: red; }</style>
            <script>var secret = "不应出现";</script>
            <h1>第一章 排版核对</h1>
            <p>　　他推开
            木门，听见院里传来
            一声轻叹。</p>
            <p>第一句<br/>第二句</p>
            <p>段落尾换行<br/></p>
            <p>紧接着下一段</p>
            <p>&nbsp;</p>
            <p>空行之后的段落</p>
            <p><br/></p>
            <p>再隔一个空行</p>
            <p>读音测试：<ruby>漢<rp>(</rp><rt>かん</rt><rp>)</rp></ruby><ruby>字<rt>じ</rt></ruby></p>
            <p><em>斜体</em>与<strong>粗体</strong>，还有<code>行内词</code></p>
            <blockquote><p>引用文字</p></blockquote>
            <ul><li>列表甲</li><li>列表乙</li></ul>
            <p hidden="hidden">隐藏属性内容</p>
            <div style="display: none"><p>样式隐藏内容</p></div>
            <p>English line
            wrap keeps space.</p>
            """.trimIndent(),
        )

        val epub = buildEpubBytes(
            manifest = listOf(EpubManifestItem("c1", "c1.xhtml")),
            files = listOf("OEBPS/c1.xhtml" to page),
        )

        val book = BookReader.read(writeTempFile(tempFolder.root, "markup.epub", epub), "markup.epub")
        assertBookInvariants(book)

        val expected = listOf(
            "第一章 排版核对",
            "　　他推开木门，听见院里传来一声轻叹。",
            "第一句",
            "第二句",
            "段落尾换行",
            "紧接着下一段",
            "",
            "空行之后的段落",
            "",
            "再隔一个空行",
            "读音测试：漢字",
            "斜体与粗体，还有行内词",
            "引用文字",
            "列表甲",
            "列表乙",
            "English line wrap keeps space.",
        ).joinToString("\n")

        assertEquals(expected, book.text)
        assertFalse("Must not synthesize Markdown symbols", book.text.contains("#"))
        assertFalse("Must not synthesize Markdown symbols", book.text.contains("*"))
        assertFalse("Must not synthesize Markdown symbols", book.text.contains(">"))
        assertFalse("Must not synthesize Markdown symbols", book.text.contains("`"))
        assertFalse("Script content must be stripped", book.text.contains("不应出现"))
        assertFalse("Style content must be stripped", book.text.contains("color: red"))
        assertFalse("Ruby rt/rp must be stripped", book.text.contains("かん") || book.text.contains("じ"))
        assertFalse("Hidden attribute must be stripped", book.text.contains("隐藏属性内容"))
        assertFalse("display:none must be stripped", book.text.contains("样式隐藏内容"))
    }
}
