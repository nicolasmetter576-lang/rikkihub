package me.rerere.rikkihub.ui.components.richtext

import org.intellij.markdown.MarkdownTokenTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamDocumentDifferentialTest {

    private data class RenderedBlockSignature(
        val type: String,
        val absoluteStart: Int,
        val absoluteEnd: Int,
        val text: String,
        val hasNext: Boolean,
    )

    private fun extractFullSignatures(source: String): Pair<Boolean, List<RenderedBlockSignature>> {
        val parsed = parseMarkdown(source)
        if (parsed.hasHtml) return true to emptyList()
        val children = parsed.astTree.children
        val sigs = children.mapNotNull { child ->
            if (child.type == MarkdownTokenTypes.EOL && child.children.isEmpty()) {
                null
            } else {
                RenderedBlockSignature(
                    type = child.type.name,
                    absoluteStart = child.startOffset,
                    absoluteEnd = child.endOffset,
                    text = parsed.preprocessed.substring(child.startOffset, child.endOffset),
                    hasNext = child !== children.last(),
                )
            }
        }
        return false to sigs
    }

    private fun extractPlanSignatures(plan: StreamRenderPlan): Pair<Boolean, List<RenderedBlockSignature>> {
        if (plan.hasHtml) return true to emptyList()
        val sigs = plan.blocks.map { block ->
            RenderedBlockSignature(
                type = block.node.type.name,
                absoluteStart = block.absoluteStart,
                absoluteEnd = block.absoluteEnd,
                text = block.localText.substring(block.node.startOffset, block.node.endOffset),
                hasNext = block.hasNext,
            )
        }
        return false to sigs
    }

    private fun assertFrameMatchesFull(
        doc: StreamDocument,
        owner: Any,
        seq: Long,
        source: String,
        streaming: Boolean,
    ): StreamRenderPlan {
        val plan = doc.advance(StreamFrame(owner = owner, seq = seq, source = source, streaming = streaming))
        val expected = extractFullSignatures(source)
        val actual = extractPlanSignatures(plan)
        assertEquals("hasHtml mismatch at seq=$seq (streaming=$streaming)", expected.first, actual.first)
        if (!expected.first) {
            assertEquals("normalizedSource mismatch at seq=$seq", parseMarkdown(source).preprocessed, plan.normalizedSource)
            assertEquals("block signatures mismatch at seq=$seq for source:\n$source", expected.second, actual.second)
        }
        return plan
    }

    @Test
    fun differentialStreamingNormalParagraphsAndHeadingsMatchesParseMarkdownAndReducesWork() {
        val full = buildString {
            append("# Title One\n\n")
            append("First paragraph with **bold** and `inline code`.\n\n")
            append("## Section Two\n\n")
            append("Second paragraph with enough prose to verify incremental sealing.\n\n")
            append("Third paragraph streaming gradually at the tail.")
        }

        val doc = StreamDocument()
        val owner = "msg-1"
        var seq = 1L
        var sawIncremental = false
        var minParsedFraction = 1.0

        val step = 7
        var len = step
        while (len < full.length) {
            val prefix = full.substring(0, len)
            val plan = assertFrameMatchesFull(doc, owner, seq++, prefix, streaming = true)
            if (plan.incrementalUsed) {
                sawIncremental = true
                minParsedFraction = minOf(minParsedFraction, plan.parsedCharsThisStep.toDouble() / prefix.length)
            }
            len += step
        }
        val finalStreamPlan = assertFrameMatchesFull(doc, owner, seq++, full, streaming = true)
        if (finalStreamPlan.incrementalUsed) {
            sawIncremental = true
            minParsedFraction = minOf(minParsedFraction, finalStreamPlan.parsedCharsThisStep.toDouble() / full.length)
        }
        assertTrue("Expected StreamDocument to use incremental parsing on long multi-paragraph stream", sawIncremental)
        assertTrue("Expected incremental step to parse fewer chars than full source", minParsedFraction < 0.85)

        // Settled frame must match parseMarkdown identically.
        assertFrameMatchesFull(doc, owner, seq, full, streaming = false)
    }

    @Test
    fun isolatedBlockTrailingEolPreservesHasNextSpacingEquivalence() {
        val doc = StreamDocument()
        val owner = "msg-eol"

        val withoutTrailingNewline = "First paragraph.\n\nSecond paragraph.\n\nThird paragraph"
        val planNoEol = assertFrameMatchesFull(doc, owner, 1L, withoutTrailingNewline, streaming = true)
        assertFalse("Last block without trailing EOL must have hasNext=false", planNoEol.blocks.last().hasNext)
        assertTrue("Non-last sealed block must have hasNext=true", planNoEol.blocks.first().hasNext)

        val withTrailingNewline = "$withoutTrailingNewline\n"
        val planWithEol = assertFrameMatchesFull(doc, owner, 2L, withTrailingNewline, streaming = true)
        assertTrue("Last block followed by trailing EOL must preserve hasNext=true", planWithEol.blocks.last().hasNext)

        val withTwoNewlines = "$withoutTrailingNewline\n\n"
        val planWithTwoEol = assertFrameMatchesFull(doc, owner, 3L, withTwoNewlines, streaming = true)
        assertTrue("Last block followed by trailing blank line must preserve hasNext=true", planWithTwoEol.blocks.last().hasNext)
    }

    @Test
    fun crlfLineEndingsNeverSplitCrLfAndMatchParseMarkdownOffsets() {
        val full = "# Heading\r\n\r\nParagraph one.\r\n\r\nParagraph two.\r\n\r\nTail line."
        val doc = StreamDocument()
        val owner = "msg-crlf"

        // Stream char-by-char so every intermediate boundary hits right between \r and \n.
        for (len in 1..full.length) {
            assertFrameMatchesFull(doc, owner, len.toLong(), full.substring(0, len), streaming = true)
        }
        assertFrameMatchesFull(doc, owner, full.length + 1L, full, streaming = false)
    }

    @Test
    fun latexBackslashDelimitersWithOddTripleBackticksForcesFullPreprocess() {
        // Sealed prefix contains an inline triple backtick sequence (odd count of ``` across prefix)
        // followed later by \( ... \) and \[ ... \]. F6 requires full preProcess fallback.
        val full = buildString {
            append("Prefix mentions literal ``` inline.\n\n")
            append("Middle paragraph separates blocks.\n\n")
            append("Math appears later: \\(a + b\\) and \\[E = mc^2\\].")
        }
        val doc = StreamDocument()
        val owner = "msg-f6"
        var seq = 1L
        for (cut in listOf(36, 72, 95, 105, full.length)) {
            assertFrameMatchesFull(doc, owner, seq++, full.substring(0, cut), streaming = true)
        }
        assertFrameMatchesFull(doc, owner, seq, full, streaming = false)
    }

    @Test
    fun globalWriteBacksAndCrossBlockConstructsMatchParseMarkdownFrameByFrame() {
        val samples = listOf(
            // Late link reference definition affecting an earlier paragraph.
            "See [docs][ref] for details.\n\nMiddle paragraph.\n\nThird block.\n\n[ref]: https://example.com\n",
            // Late footnote definition.
            "Body with note[^1].\n\nAnother paragraph.\n\nThird paragraph.\n\n[^1]: Footnote body.\n",
            // Late HTML tag flipping hasHtml from false to true.
            "Plain paragraph one.\n\nPlain paragraph two.\n\nNow <b>bold html</b> arrives.",
            // Setext heading underline converting preceding paragraph.
            "Intro paragraph.\n\nBecomes heading\n---",
            // GFM table separator turning header row into TABLE.
            "Intro paragraph.\n\n| Col A | Col B |\n| --- | --- |\n| 1 | 2 |",
            // Fenced code blocks (backticks and tildes).
            "Before fence.\n\n```kotlin\nval a = 1\n\nval b = 2\n```\n\nAfter fence.",
            "Before tilde.\n\n~~~\nline 1\n\nline 2\n~~~\n\nAfter tilde.",
            // Block math across blank-like content.
            "Before math.\n\n\$\$\nx = 1 + 2\n\$\$\n\nAfter math.",
            // Loose list continuing across blank lines.
            "Intro.\n\n- item 1\n\n- item 2\n\n  continuation\n\nDone.",
        )

        for ((sampleIndex, sample) in samples.withIndex()) {
            val doc = StreamDocument()
            val owner = "sample-$sampleIndex"
            var seq = 1L
            var len = 4
            while (len < sample.length) {
                assertFrameMatchesFull(doc, owner, seq++, sample.substring(0, len), streaming = true)
                len += 5
            }
            assertFrameMatchesFull(doc, owner, seq++, sample, streaming = true)
            assertFrameMatchesFull(doc, owner, seq, sample, streaming = false)
        }
    }

    @Test
    fun nonPrefixEditsOwnerSwitchAndSettledCacheMatchParseMarkdown() {
        val doc = StreamDocument()
        val ownerA = "owner-a"
        val ownerB = "owner-b"

        val base = "Para one.\n\nPara two.\n\nPara three."
        assertFrameMatchesFull(doc, ownerA, 1L, base, streaming = true)

        // Same-length replacement in earlier block.
        val replaced = "Para ONE.\n\nPara two.\n\nPara three."
        assertFrameMatchesFull(doc, ownerA, 2L, replaced, streaming = true)

        // Shrink.
        val shrunk = "Para ONE."
        assertFrameMatchesFull(doc, ownerA, 3L, shrunk, streaming = true)

        // Owner switch with identical text.
        assertFrameMatchesFull(doc, ownerB, 4L, shrunk, streaming = true)

        // Settled twice with same owner and text should be zero-work cache hit.
        val settled1 = assertFrameMatchesFull(doc, ownerB, 5L, base, streaming = false)
        val settled2 = doc.advance(StreamFrame(owner = ownerB, seq = 6L, source = base, streaming = false))
        assertEquals(0, settled2.parsedCharsThisStep)
        assertEquals(settled1.normalizedSource, settled2.normalizedSource)
        assertEquals(settled1.blocks.size, settled2.blocks.size)
    }
}
