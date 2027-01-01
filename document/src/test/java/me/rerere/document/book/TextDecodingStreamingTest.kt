package me.rerere.document.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

class TextDecodingStreamingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun referenceStrictUtf8(bytes: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    private fun bytesOf(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    @Test
    fun isStrictUtf8MatchesCharsetDecoderExhaustivelyOnEdgeCases() {
        val vectors: List<Pair<String, ByteArray>> = listOf(
            "empty" to ByteArray(0),
            "ascii" to "Hello, world!\r\n\t".toByteArray(Charsets.US_ASCII),
            "nul-byte" to bytesOf(0x00, 0x41, 0x00),
            "valid-2byte-min-U+0080" to bytesOf(0xC2, 0x80),
            "valid-2byte-max-U+07FF" to bytesOf(0xDF, 0xBF),
            "valid-3byte-E0-min-U+0800" to bytesOf(0xE0, 0xA0, 0x80),
            "valid-3byte-E0-max-U+0FFF" to bytesOf(0xE0, 0xBF, 0xBF),
            "valid-3byte-pre-surrogate-U+D7FF" to bytesOf(0xED, 0x9F, 0xBF),
            "valid-3byte-post-surrogate-U+E000" to bytesOf(0xEE, 0x80, 0x80),
            "valid-3byte-max-U+FFFF" to bytesOf(0xEF, 0xBF, 0xBF),
            "valid-4byte-min-U+10000" to bytesOf(0xF0, 0x90, 0x80, 0x80),
            "valid-4byte-mid-emoji" to "😀".toByteArray(Charsets.UTF_8),
            "valid-4byte-max-U+10FFFF" to bytesOf(0xF4, 0x8F, 0xBF, 0xBF),
            "overlong-2byte-C0-80" to bytesOf(0xC0, 0x80),
            "overlong-2byte-C1-BF" to bytesOf(0xC1, 0xBF),
            "overlong-3byte-E0-80-80" to bytesOf(0xE0, 0x80, 0x80),
            "overlong-3byte-E0-9F-BF" to bytesOf(0xE0, 0x9F, 0xBF),
            "overlong-4byte-F0-80-80-80" to bytesOf(0xF0, 0x80, 0x80, 0x80),
            "overlong-4byte-F0-8F-BF-BF" to bytesOf(0xF0, 0x8F, 0xBF, 0xBF),
            "surrogate-U+D800" to bytesOf(0xED, 0xA0, 0x80),
            "surrogate-U+DBFF" to bytesOf(0xED, 0xAF, 0xBF),
            "surrogate-U+DC00" to bytesOf(0xED, 0xB0, 0x80),
            "surrogate-U+DFFF" to bytesOf(0xED, 0xBF, 0xBF),
            "above-max-U+110000" to bytesOf(0xF4, 0x90, 0x80, 0x80),
            "invalid-lead-F5" to bytesOf(0xF5, 0x80, 0x80, 0x80),
            "invalid-lead-FE" to bytesOf(0xFE),
            "invalid-lead-FF" to bytesOf(0xFF),
            "stray-continuation-80" to bytesOf(0x80),
            "stray-continuation-BF" to bytesOf(0xBF),
            "bad-cont-2byte" to bytesOf(0xC2, 0x41),
            "bad-cont-3byte-second" to bytesOf(0xE4, 0x41, 0x80),
            "bad-cont-3byte-third" to bytesOf(0xE4, 0xB8, 0x41),
            "bad-cont-4byte-fourth" to bytesOf(0xF0, 0x9F, 0x98, 0x41),
            "truncated-2byte" to bytesOf(0xC2),
            "truncated-3byte-1" to bytesOf(0xE4),
            "truncated-3byte-2" to bytesOf(0xE4, 0xB8),
            "truncated-4byte-1" to bytesOf(0xF0),
            "truncated-4byte-2" to bytesOf(0xF0, 0x9F),
            "truncated-4byte-3" to bytesOf(0xF0, 0x9F, 0x98),
            "valid-prefix-then-surrogate" to ("中文正常".toByteArray(Charsets.UTF_8) + bytesOf(0xED, 0xA0, 0x80)),
            "valid-prefix-then-truncated" to ("中文正常".toByteArray(Charsets.UTF_8) + bytesOf(0xE4, 0xB8)),
        )

        for ((label, bytes) in vectors) {
            val expected = referenceStrictUtf8(bytes)
            val actual = TextDecoding.isStrictUtf8(bytes)
            assertEquals("isStrictUtf8 mismatch for $label", expected, actual)
        }
    }

    @Test
    fun streamingDetectAndDecodeHandleChunkBoundariesAcrossEncodings() {
        // Place CRLF, lone CR, CR+CR+LF, CR+NUL+LF, BOM, and 4-byte emoji right across 32 KiB / 64 KiB / 256 KiB boundaries.
        val block = buildString {
            append("第一章 烟雨\r\n")
            repeat(500) { idx ->
                append("那年春天，他独自走在青石街上😀，第${idx}段。\r\n")
            }
            // Place edge sequences around the 32 KiB char buffer boundary.
            append("a".repeat(32_767))
            append("\r\n")
            append("b".repeat(32_767))
            append("\r")
            append("c".repeat(32_766))
            append("\r\r\n")
            append("d".repeat(32_766))
            append("\r\u0000\n")
            append("e\uFEFFf\r")
        }
        val utf8Bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + block.toByteArray(Charsets.UTF_8)
        assertTrue("Fixture should exceed 64 KiB", utf8Bytes.size > 64 * 1024)

        val utf8File = writeTempFile(tempFolder.root, "chunk-boundary.txt", utf8Bytes)
        assertEquals(Charsets.UTF_8, TextDecoding.detect(utf8File))
        assertEquals(Charsets.UTF_8, TextDecoding.detect(utf8Bytes))

        val decodedFromBytes = TextDecoding.decode(utf8Bytes, Charsets.UTF_8)
        val decodedFromFile = TextDecoding.decode(utf8File, Charsets.UTF_8)
        val writer = StringWriter()
        TextDecoding.decodeTo(utf8File, Charsets.UTF_8, writer)

        assertEquals(decodedFromBytes, decodedFromFile)
        assertEquals(decodedFromBytes, writer.toString())
        assertTrue(decodedFromFile.contains("😀"))
        assertTrue(!decodedFromFile.contains('\r'))
        assertTrue(!decodedFromFile.contains('\uFEFF'))
        assertTrue(!decodedFromFile.contains('\u0000'))
        assertTrue(decodedFromFile.endsWith("ef\n"))
    }

    @Test
    fun streamingDetectLargeFilesBeyondSampleWindowHandlesLateNonAsciiAndCorruption() {
        val asciiPrefix = ("ASCII prologue line for large book streaming test.\n").repeat(6_000) // ~306 KiB > 256 KiB sample
        val cnParagraph = "那年春天，他一个人走在青石街上，心里想着家里的事，风吹过桥头，一切都慢了下来。\n"

        // 1. > 256 KiB ASCII prefix + GB18030 Chinese body must detect GB18030 (not falsely UTF-8).
        val gb18030 = Charset.forName("GB18030")
        val lateGbBytes = (asciiPrefix + cnParagraph.repeat(400)).toByteArray(gb18030)
        val lateGbFile = writeTempFile(tempFolder.root, "late-gb18030.txt", lateGbBytes)
        assertEquals(gb18030, TextDecoding.detect(lateGbFile))
        assertEquals(gb18030, TextDecoding.detect(lateGbBytes))

        // 2. > 256 KiB UTF-8 Chinese body with 2 corrupted bytes past 300 KiB stays UTF-8.
        val largeUtf8Prefix = cnParagraph.repeat(3_500).toByteArray(Charsets.UTF_8) // > 350 KiB
        val broken = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val lateBrokenUtf8Bytes = largeUtf8Prefix + broken + cnParagraph.repeat(50).toByteArray(Charsets.UTF_8)
        val lateBrokenUtf8File = writeTempFile(tempFolder.root, "late-broken-utf8.txt", lateBrokenUtf8Bytes)
        assertEquals(Charsets.UTF_8, TextDecoding.detect(lateBrokenUtf8File))
        assertEquals(Charsets.UTF_8, TextDecoding.detect(lateBrokenUtf8Bytes))

        // 3. > 256 KiB ASCII prefix + UTF-8 Chinese body with 1 corrupted byte stays UTF-8.
        val lateAsciiBrokenUtf8Bytes = asciiPrefix.toByteArray(Charsets.UTF_8) +
            cnParagraph.repeat(100).toByteArray(Charsets.UTF_8) +
            byteArrayOf(0xFF.toByte()) +
            cnParagraph.repeat(100).toByteArray(Charsets.UTF_8)
        val lateAsciiBrokenFile = writeTempFile(tempFolder.root, "late-ascii-broken-utf8.txt", lateAsciiBrokenUtf8Bytes)
        assertEquals(Charsets.UTF_8, TextDecoding.detect(lateAsciiBrokenFile))
        assertEquals(Charsets.UTF_8, TextDecoding.detect(lateAsciiBrokenUtf8Bytes))

        // 4. Large Big5 file (> 256 KiB) matches between file and byte-array detection & decoding.
        val big5 = Charset.forName("Big5")
        val tcBody = "第一章 初見\n　　那年春天，他一個人走在青石街上，心裡想著家裡的事。\n".repeat(4_500)
        val big5Bytes = tcBody.toByteArray(big5)
        val big5File = writeTempFile(tempFolder.root, "large-big5.txt", big5Bytes)
        assertEquals(big5, TextDecoding.detect(big5File))
        assertEquals(TextDecoding.decode(big5Bytes, big5), TextDecoding.decode(big5File, big5))

        // 5. Large HTML file (> 256 KiB) with declared GBK charset reads via streaming BookReader.read.
        val chapterTitles = listOf("第一章 起点", "第二章 渡口", "第三章 长街", "第四章 归途")
        val htmlText = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"GBK\"><title>长卷</title></head><body>")
            for (title in chapterTitles) {
                append("<h1>").append(title).append("</h1>")
                repeat(2_500) { append("<p>乌篷船穿过石桥，水波轻轻荡漾。</p>") }
            }
            append("</body></html>")
        }
        val htmlBytes = htmlText.toByteArray(Charset.forName("GBK"))
        assertTrue("HTML fixture should exceed 256 KiB, was ${htmlBytes.size}", htmlBytes.size > 256 * 1024)
        val htmlBook = BookReader.read(writeTempFile(tempFolder.root, "large.html", htmlBytes), "large.html")
        assertBookInvariants(htmlBook)
        assertEquals(BookFormat.HTML, htmlBook.format)
        assertEquals("GB18030", htmlBook.charset)
        assertEquals("长卷", htmlBook.title)
        assertEquals(chapterTitles, htmlBook.sections.map { it.title })
    }
}
