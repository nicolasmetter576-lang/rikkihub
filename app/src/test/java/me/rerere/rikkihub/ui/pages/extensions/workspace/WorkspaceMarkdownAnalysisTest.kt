package me.rerere.rikkihub.ui.pages.extensions.workspace

import org.junit.Assert.*
import org.junit.Test
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

class WorkspaceMarkdownAnalysisTest {
    private fun analyze(text: String) = WorkspaceMarkdownAnalyzer.analyze(text)
    private fun has(result: WorkspaceMarkdownAnalysis, style: WorkspaceMarkdownStyle, offset: Int) = result.spans.any { it.style == style && offset in it.start until it.end }

    @Test fun `nested emphasis keeps ancestor weight and child italic`() {
        val source = "**粗*斜😀*体** and ~~gone~~"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.BOLD, source.indexOf("斜")))
        assertTrue(has(result, WorkspaceMarkdownStyle.ITALIC, source.indexOf("斜")))
        assertTrue(has(result, WorkspaceMarkdownStyle.STRIKE, source.indexOf("gone")))
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, 0))
        assertEquals(source, result.source)
    }
    @Test fun `unfinished and escaped emphasis do not invent bold`() {
        listOf("**unfinished", "\\*\\*literal\\*\\*", "ordinary text").forEach {
            assertFalse(analyze(it).spans.any { span -> span.style == WorkspaceMarkdownStyle.BOLD })
        }
    }
    @Test fun `atx and setext headings plus distinct raw markers`() {
        val source = "### 中文😀\n\nTitle\n=====\n\nOther\n-----\n"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.HEADING, source.indexOf("中文")))
        assertEquals(3, result.spans.first { it.style == WorkspaceMarkdownStyle.HEADING }.level)
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, 0))
        assertTrue(has(result, WorkspaceMarkdownStyle.HEADING, source.indexOf("Title")))
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, source.indexOf("=====")))
        assertTrue(has(result, WorkspaceMarkdownStyle.HEADING, source.indexOf("Other")))
    }
    @Test fun `fenced code is opaque and closing fence does not swallow next paragraph`() {
        val source = "```kt\n**literal**\n```\n\n**real**\n"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.CODE, source.indexOf("literal")))
        assertFalse(has(result, WorkspaceMarkdownStyle.BOLD, source.indexOf("literal")))
        assertFalse(has(result, WorkspaceMarkdownStyle.CODE, source.indexOf("real")))
        assertTrue(has(result, WorkspaceMarkdownStyle.BOLD, source.indexOf("real")))
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, source.indexOf("```")))
    }
    @Test fun `unfinished fence and indented code stay opaque`() {
        listOf("```\n**literal**", "    **literal**\n").forEach { source ->
            val result = analyze(source)
            assertTrue(has(result, WorkspaceMarkdownStyle.CODE, source.indexOf("literal")))
            assertFalse(has(result, WorkspaceMarkdownStyle.BOLD, source.indexOf("literal")))
        }
    }
    @Test fun `inline code escaped delimiter does not produce emphasis`() {
        val source = "`**literal**` and \\*escaped\\*"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.CODE, source.indexOf("literal")))
        assertFalse(result.spans.any { it.style == WorkspaceMarkdownStyle.BOLD || it.style == WorkspaceMarkdownStyle.ITALIC })
    }
    @Test fun `ordered unordered task and quote nodes style source`() {
        val source = "> quote\n\n- [x] done\n- [ ] pending\n\n1. ordered\n"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.QUOTE, source.indexOf("quote")))
        assertTrue(has(result, WorkspaceMarkdownStyle.LIST, source.indexOf("done")))
        assertTrue(has(result, WorkspaceMarkdownStyle.LIST, source.indexOf("ordered")))
        assertTrue(has(result, WorkspaceMarkdownStyle.TASK, source.indexOf("[x]")))
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, source.indexOf("[ ]")))
    }
    @Test fun `gfm table retains pipes separator and header weight`() {
        val source = "| a | b |\n|---|---|\n| c | d |\n"
        val result = analyze(source)
        assertTrue(has(result, WorkspaceMarkdownStyle.TABLE, source.indexOf("c")))
        assertTrue(has(result, WorkspaceMarkdownStyle.BOLD, source.indexOf("a")))
        assertTrue(has(result, WorkspaceMarkdownStyle.MARKER, source.indexOf("---")))
        assertEquals(source, result.source)
    }
    @Test fun `raw intellij offsets are UTF16 half open and preserve CJK emoji CRLF exact identity`() {
        val source = "中文😀\r\n\r\n**粗体😀**\r\n"
        val root = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source)
        assertEquals(0, root.startOffset)
        assertEquals(source.length, root.endOffset)
        val result = analyze(source)
        val strong = result.spans.first { it.style == WorkspaceMarkdownStyle.BOLD }
        assertEquals("**粗体😀**", source.substring(strong.start, strong.end))
        assertEquals(source.indexOf("**"), strong.start)
        assertEquals(source, result.source)
        assertTrue(result.spans.all { it.start >= 0 && it.end <= source.length })
        assertEquals(2, "😀".length)
    }
    @Test fun `oversized source and line budgets explicitly fall back without partial styling`() {
        for (source in listOf("x".repeat(WorkspaceMarkdownAnalyzer.MAX_SOURCE_CHARS + 1), "\n".repeat(WorkspaceMarkdownAnalyzer.MAX_LINES))) {
            val result = analyze(source)
            assertTrue(result.plainFallback)
            assertTrue(result.spans.isEmpty())
            assertEquals(source, result.source)
        }
    }
    @Test fun `span node and depth budgets never exceed bounded results`() {
        val result = analyze("*x* ".repeat(12_000))
        assertTrue(result.plainFallback)
        assertTrue(result.spans.isEmpty())
    }
    @Test fun `cancellation hook can interrupt parser and traversal`() {
        var checks = 0
        try {
            WorkspaceMarkdownAnalyzer.analyze("**x**\n".repeat(100)) { if (++checks > 5) throw InterruptedException("cancel") }
            fail("did not cancel")
        } catch (_: InterruptedException) { assertTrue(checks > 5) }
    }
    @Test fun `safe link preview excludes image links dangerous schemes html and userinfo`() {
        val source = "[ok](https://example.com/path) [bad](javascript:alert) ![img](https://example.com/image) <img src='https://example.com/a'>"
        val result = analyze(source)
        assertEquals(1, result.links.size)
        assertEquals("https://example.com/path", result.links.single().url)
        assertNull(safeWorkspaceMarkdownUrl("intent://evil"))
        assertNull(safeWorkspaceMarkdownUrl("file:///etc/passwd"))
        assertNull(safeWorkspaceMarkdownUrl("content://evil/a"))
        assertNull(safeWorkspaceMarkdownUrl("data:text/html,x"))
        assertNull(safeWorkspaceMarkdownUrl("https://user:password@example.com"))
        assertNull(safeWorkspaceMarkdownUrl("https://example.com/\nanything"))
        assertNull(safeWorkspaceMarkdownUrl("https://example.com\\@evil"))
        assertEquals("http://example.com", safeWorkspaceMarkdownUrl("http://example.com"))
    }

    private fun bold(start: Int, end: Int) = WorkspaceMarkdownSpan(start, end, WorkspaceMarkdownStyle.BOLD)

    @Test fun `typing inside a span extends it and typing after it does not`() {
        val spans = listOf(bold(0, 6)) // **ab**
        assertEquals(listOf(bold(0, 7)), spans.rebased("**ab** z", "**aXb** z"))
        assertEquals(listOf(bold(0, 6)), spans.rebased("**ab** z", "**ab**X z"))
    }

    @Test fun `spans after the edit shift and spans before it stay`() {
        val spans = listOf(bold(0, 2), bold(6, 8)) // "ab", "ef"
        assertEquals(listOf(bold(0, 2), bold(9, 11)), spans.rebased("ab cd ef", "ab XYZcd ef"))
        assertEquals(listOf(bold(0, 2), bold(3, 5)), spans.rebased("ab cd ef", "ab ef"))
    }

    @Test fun `a boundary inside deleted text snaps to the edit and empty spans vanish`() {
        // "34567" loses "3456": only "7" stays bold.
        assertEquals(listOf(bold(2, 3)), listOf(bold(3, 8)).rebased("0123456789", "01789"))
        assertEquals(emptyList<WorkspaceMarkdownSpan>(), listOf(bold(3, 5)).rebased("0123456789", "0156789"))
        assertEquals(emptyList<WorkspaceMarkdownSpan>(), listOf(bold(0, 4)).rebased("abcd", "wxyz"))
    }

    @Test fun `unchanged text keeps the very same spans`() {
        val spans = listOf(bold(0, 3))
        assertSame(spans, spans.rebased("abc", StringBuilder("abc")))
    }

    private fun quoted(text: String, code: List<WorkspaceMarkdownSpan> = emptyList()) =
        workspaceQuotedSpans(text, code).map { assertEquals(WorkspaceMarkdownStyle.QUOTED, it.style); text.substring(it.start, it.end) }

    @Test fun `quoted text keeps its quote marks and the chat pairs`() {
        assertEquals(listOf("“风很温柔。”", "「好。」", "\"gentle\"", "『书』"), quoted("她说：“风很温柔。”他答：「好。」She said \"gentle\" 『书』"))
        // Single quotes are apostrophes as often as quotes; 《》 is a title, not speech
        assertEquals(emptyList<String>(), quoted("don’t ‘this’ 《书名》"))
    }

    @Test fun `quotes pair within a line, so a stray one spoils only its own line`() {
        val text = "他说：“没写完\n她说：“好。”\n“第二段开头，跨段引语不闭合\n“最后一段闭合。”\n"
        assertEquals(listOf("“好。”", "“最后一段闭合。”"), quoted(text))
    }

    @Test fun `quotes inside code neither open nor close`() {
        val text = "用 `\"a\"` 或 “真的”"
        val code = analyze(text).spans.filter { it.style == WorkspaceMarkdownStyle.CODE }
        assertTrue(code.isNotEmpty())
        assertEquals(listOf("“真的”"), quoted(text, code))
        // A code span that starts on an earlier line still covers this one
        val block = "```\n\"x\n\"\n```\n“外面”"
        assertEquals(listOf("“外面”"), quoted(block, analyze(block).spans))
    }

    @Test fun `empty text, empty lines and a trailing newline give no quotes`() {
        assertEquals(emptyList<String>(), quoted(""))
        assertEquals(emptyList<String>(), quoted("\n\n"))
        assertEquals(listOf("“a”"), quoted("“a”\n"))
    }

    @Test fun `horizontal rules exclude setext headings table delimiters and code fences`() {
        val source = "Setext\n---\n\n---\n\n| a | b |\n|---|---|\n\n```\n---\n```\n\n***\n"
        val result = analyze(source)
        val ruleSlices = result.rules.map { source.substring(it.first, it.last + 1).trim() }
        assertEquals(listOf("---", "***"), ruleSlices)
    }

    @Test fun `rebasedRanges shifts and trims ranges across edits`() {
        val ranges = listOf(0 until 3, 5 until 9)
        assertEquals(listOf(0 until 3, 9 until 13), ranges.rebasedRanges("abc\n\n|12|", "abc\nXYZ\n\n|12|"))
        assertEquals(emptyList<IntRange>(), listOf(3 until 6).rebasedRanges("012345678", "012678"))
    }

    @Test fun `typing at document end returns identical span list instance via maxSpanEnd shortcut`() {
        val source = "# 标题\n\n前文 **粗体** 与 “引语” 段落。\n\n末尾普通正文"
        val result = analyze(source)
        assertTrue(result.maxSpanEnd > 0 && result.maxSpanEnd < source.length)
        val appended = source + "继续输入的新句子"
        assertSame(result.spans, result.spans.rebased(result.source, appended, result.maxSpanEnd))
        assertSame(result.spans, result.spans.rebased(result.source, appended))
    }

    @Test fun `middle edit reuses unchanged prefix span instances without copying`() {
        val first = bold(0, 2)
        val second = bold(6, 8)
        val spans = listOf(first, second)
        val rebased = spans.rebased("ab cd ef", "ab XYZcd ef")
        assertSame(first, rebased[0])
        assertEquals(bold(9, 11), rebased[1])
    }

    @Test fun `rebaseMemo avoids recomputation on matching source and repeated snapshots`() {
        val memo = RebaseMemo<WorkspaceMarkdownSpan>()
        val spans = listOf(bold(0, 2), bold(6, 8))
        var calls = 0
        val compute: (String, CharSequence, List<WorkspaceMarkdownSpan>) -> List<WorkspaceMarkdownSpan> = { old, new, items ->
            calls++
            items.rebased(old, new)
        }
        assertSame(spans, memo.get("ab cd ef", spans, StringBuilder("ab cd ef"), compute))
        assertEquals(0, calls)

        val firstEdit = memo.get("ab cd ef", spans, StringBuilder("ab Xcd ef"), compute)
        assertEquals(1, calls)
        assertEquals(listOf(bold(0, 2), bold(7, 9)), firstEdit)

        // Pure cursor movement creates a new CharSequence with identical characters: 0 extra rebases.
        val cursorMove = memo.get("ab cd ef", spans, StringBuilder("ab Xcd ef"), compute)
        assertSame(firstEdit, cursorMove)
        assertEquals(1, calls)
    }

    @Test fun `rebaseHalfOpenRange shifts before edit keeps after edit and drops deleted table`() {
        assertEquals(14 until 24, rebaseHalfOpenRange(10, 20, "0123456789|table123|", "0123XXXX456789|table123|"))
        assertEquals(0 until 10, rebaseHalfOpenRange(0, 10, "|table123|\nafter", "|table123|\nafter more"))
        assertNull(rebaseHalfOpenRange(4, 10, "0123|tabl|abc", "0123abc"))
    }
}
