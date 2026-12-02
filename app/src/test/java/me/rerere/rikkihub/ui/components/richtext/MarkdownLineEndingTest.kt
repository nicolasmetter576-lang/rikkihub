package me.rerere.rikkihub.ui.components.richtext

import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** With CRLF the closing code fence was not recognized and everything after it rendered as code. */
class MarkdownLineEndingTest {
    private val parser = MarkdownParser(GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true))

    private fun topLevelTypes(text: String): List<String> =
        parser.buildMarkdownTreeFromString(text).children
            .map { it.type.name }
            .filter { it != "EOL" && it != "WHITE_SPACE" }

    private fun ASTNode.paragraphTexts(text: String): List<String> =
        children.filter { it.type == MarkdownElementTypes.PARAGRAPH }
            .map { text.substring(it.startOffset, it.endOffset) }

    @Test
    fun `crlf is normalized to lf`() {
        assertEquals("a\nb\nc\n", normalizeMarkdownLineEndings("a\r\nb\rc\r\n"))
        assertEquals("plain\ntext", normalizeMarkdownLineEndings("plain\ntext"))
    }

    @Test
    fun `code fence closes and the following paragraph is not code after normalization`() {
        val crlf = "```kotlin\r\nval a = 1\r\n```\r\nafter the code\r\n"

        val normalized = normalizeMarkdownLineEndings(crlf)
        assertFalse('\r' in normalized)
        val tree = parser.buildMarkdownTreeFromString(normalized)
        assertEquals(listOf("CODE_FENCE", "PARAGRAPH"), topLevelTypes(normalized))
        assertEquals(listOf("after the code"), tree.paragraphTexts(normalized))
    }

    @Test
    fun `parseMarkdown is thread safe under concurrent multi-thread load`() {
        val samples = listOf(
            "# Heading\n\nParagraph one with **bold** and `code`.\n\n| A | B |\n| - | - |\n| 1 | 2 |",
            "```rust\r\nfn main() { println!(\"hi\"); }\r\n```\r\nTrailing \$x + y = z\$",
            "<div>Inline <b>HTML</b> with \$a < b\$</div>",
            "1. Item one\n2. Item two with https://example.com\n\n> Blockquote line",
        )
        val expected = samples.map { s ->
            val res = parseMarkdown(s)
            Triple(res.preprocessed, res.hasHtml, res.astTree.children.map { it.type.name })
        }

        val threads = 8
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (0 until threads).map { worker ->
                pool.submit(Callable {
                    barrier.await()
                    repeat(25) { round ->
                        val idx = (worker + round) % samples.size
                        val actual = parseMarkdown(samples[idx])
                        assertEquals(expected[idx].first, actual.preprocessed)
                        assertEquals(expected[idx].second, actual.hasHtml)
                        assertEquals(expected[idx].third, actual.astTree.children.map { it.type.name })
                    }
                })
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `settled markdown ast cache stores bounded entries and skips oversize inputs`() {
        SettledMarkdownAstCache.clear()
        try {
            val text = "Cached **paragraph**"
            val parsed = parseMarkdown(text)
            SettledMarkdownAstCache.put(text, parsed)
            assertSame(parsed, SettledMarkdownAstCache.get(text))

            val oversize = "a".repeat(33_000)
            SettledMarkdownAstCache.put(oversize, parseMarkdown("short"))
            assertNull(SettledMarkdownAstCache.get(oversize))

            SettledMarkdownAstCache.clear()
            assertNull(SettledMarkdownAstCache.get(text))
            assertNotNull(parsed)
        } finally {
            SettledMarkdownAstCache.clear()
        }
    }
}
