package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceMarkdownTablesTest {
    private fun apply(source: String, edit: WorkspaceSourceEdit) =
        source.substring(0, edit.start) + edit.replacement + source.substring(edit.end)

    @Test fun `row split handles outer pipes escapes and code spans`() {
        assertEquals(listOf("a", "b"), WorkspaceMarkdownTables.splitRow("| a | b |"))
        assertEquals(listOf("a", "b"), WorkspaceMarkdownTables.splitRow("a|b"))
        assertEquals(listOf("x \\| y", "`p | q`"), WorkspaceMarkdownTables.splitRow("| x \\| y | `p | q` |"))
        assertEquals(listOf("", "z"), WorkspaceMarkdownTables.splitRow("|  | z |"))
    }

    @Test fun `alignment and ragged rows follow GFM`() {
        val table = checkNotNull(WorkspaceMarkdownTables.parse("| a | b | c | d |\n|---|:--|:-:|--:|\n| 1 |\n| 1 | 2 | 3 | 4 | 5 |\n"))
        assertEquals(listOf(WorkspaceTableAlign.NONE, WorkspaceTableAlign.LEFT, WorkspaceTableAlign.CENTER, WorkspaceTableAlign.RIGHT), table.aligns)
        assertEquals(listOf("1", "", "", ""), table.rows[0])
        assertEquals(listOf("1", "2", "3", "4"), table.rows[1])
        assertNull(WorkspaceMarkdownTables.parse("| a | b |\n| c | d |"))
        assertNull(WorkspaceMarkdownTables.parse("| a | b |\n|---|"))
    }

    @Test fun `display width counts CJK and emoji as two columns`() {
        assertEquals(3, WorkspaceMarkdownTables.displayWidth("abc"))
        assertEquals(4, WorkspaceMarkdownTables.displayWidth("中文"))
        assertEquals(2, WorkspaceMarkdownTables.displayWidth("😀"))
    }

    @Test fun `format pads every column to its display width and keeps alignment`() {
        val table = checkNotNull(WorkspaceMarkdownTables.parse("|名称|n|\n|:-:|--:|\n|a|12345|"))
        assertEquals(
            "| 名称 |     n |\n" +
                "| :--: | ----: |\n" +
                "|  a   | 12345 |",
            WorkspaceMarkdownTables.format(table),
        )
    }

    @Test fun `table command formats the table under the caret as one edit`() {
        val source = "intro\n\n|a|bb|\n|-|-|\n|ccc|d|\n\nafter"
        val caret = source.indexOf("ccc")
        val edit = workspaceMarkdownCommand(source, caret, caret, WorkspaceMarkdownCommand.TABLE)
        val result = apply(source, edit)
        assertEquals("intro\n\n| a   | bb  |\n| --- | --- |\n| ccc | d   |\n\nafter", result)
        assertEquals(result.indexOf("ccc"), edit.selectionStart)
        // Idempotent.
        val again = workspaceMarkdownCommand(result, edit.selectionStart, edit.selectionStart, WorkspaceMarkdownCommand.TABLE)
        assertEquals(result, apply(result, again))
    }

    @Test fun `table command inserts a template as its own block`() {
        val source = "para\nnext"
        val caret = source.indexOf("\n")
        val edit = workspaceMarkdownCommand(source, caret, caret, WorkspaceMarkdownCommand.TABLE)
        val result = apply(source, edit)
        assertEquals("para\n\n" + WorkspaceMarkdownTables.template() + "\n\nnext", result)
        assertEquals("Column 1", result.substring(edit.selectionStart, edit.selectionEnd))
        assertEquals(1, WorkspaceMarkdownAnalyzer.analyze(result).tables.size)

        val crlf = workspaceMarkdownCommand("", 0, 0, WorkspaceMarkdownCommand.TABLE).replacement
        assertEquals(WorkspaceMarkdownTables.template(), crlf)
    }

    @Test fun `analyzer reports table ranges header and delimiter but not tables inside code`() {
        val source = "```\n| a | b |\n|---|---|\n```\n\n| h | i |\n|:--|--:|\n| x | y |\n"
        val analysis = WorkspaceMarkdownAnalyzer.analyze(source)
        val range = analysis.tables.single()
        assertTrue(source.substring(range.first, range.last + 1).startsWith("| h | i |"))
        assertTrue(analysis.spans.any { it.style == WorkspaceMarkdownStyle.TABLE_HEADER && source.indexOf("h |") in it.start until it.end })
        assertTrue(analysis.spans.any { it.style == WorkspaceMarkdownStyle.TABLE_DELIMITER && source.indexOf(":--") in it.start until it.end })
    }

    @Test fun `cell rendering unescapes pipes and keeps code literal`() {
        assertEquals("a | b", WorkspaceMarkdownTables.renderCell("a \\| b").text)
        val bold = WorkspaceMarkdownTables.renderCell("**b**")
        assertEquals("b", bold.text)
        assertTrue(bold.spans.any { it.style == WorkspaceMarkdownStyle.BOLD && it.start == 0 && it.end == 1 })
        val link = WorkspaceMarkdownTables.renderCell("[site](https://example.com)")
        assertEquals("site", link.text)
        assertEquals("https://example.com", link.links.single().url)
        val code = WorkspaceMarkdownTables.renderCell("`x*y*`")
        assertEquals("x*y*", code.text)
        assertTrue(code.spans.any { it.style == WorkspaceMarkdownStyle.CODE })
        assertFalse(code.spans.any { it.style == WorkspaceMarkdownStyle.ITALIC })
        val image = WorkspaceMarkdownTables.renderCell("![alt](https://example.com/x.png)")
        assertEquals("alt", image.text)
        assertTrue(image.links.isEmpty())
    }

    @Test fun `unescapeCell and escapeCell round-trip pipes newlines and code spans`() {
        assertEquals("a | b", WorkspaceMarkdownTables.unescapeCell("a \\| b"))
        assertEquals("`a \\| b` | c", WorkspaceMarkdownTables.unescapeCell("`a \\| b` \\| c"))
        assertEquals("a \\| b", WorkspaceMarkdownTables.escapeCell("a | b"))
        assertEquals("a \\| b", WorkspaceMarkdownTables.escapeCell("a \\| b"))
        assertEquals("`a | b` \\| c d", WorkspaceMarkdownTables.escapeCell("`a | b` | c\nd"))
    }

    @Test fun `direct cell and row-column mutations preserve structure and alignment`() {
        val base = checkNotNull(WorkspaceMarkdownTables.parse("| A | B |\n|:--|--:|\n| 1 | 2 |\n"))
        val updatedHeader = WorkspaceMarkdownTables.updateCell(base, -1, 0, "Title | 1")
        assertEquals("Title \\| 1", updatedHeader.header[0])
        val updatedBody = WorkspaceMarkdownTables.updateCell(updatedHeader, 0, 1, "99")
        assertEquals("99", updatedBody.rows[0][1])

        val withRow = WorkspaceMarkdownTables.insertRow(updatedBody, 0)
        assertEquals(2, withRow.rows.size)
        assertEquals(listOf("", ""), withRow.rows[1])
        val deletedRow = WorkspaceMarkdownTables.deleteRow(withRow, 0)
        assertEquals(1, deletedRow.rows.size)
        // Single remaining data row is preserved so GFM table stays valid.
        assertEquals(1, WorkspaceMarkdownTables.deleteRow(deletedRow, 0).rows.size)

        val withCol = WorkspaceMarkdownTables.insertColumn(updatedBody, 0)
        assertEquals(3, withCol.columnCount)
        assertEquals(listOf(WorkspaceTableAlign.LEFT, WorkspaceTableAlign.NONE, WorkspaceTableAlign.RIGHT), withCol.aligns)
        val deletedCol = WorkspaceMarkdownTables.deleteColumn(withCol, 1)
        assertEquals(2, deletedCol.columnCount)
        assertEquals(listOf(WorkspaceTableAlign.LEFT, WorkspaceTableAlign.RIGHT), deletedCol.aligns)
    }

    @Test fun `markdown file detection matches md and markdown case-insensitively`() {
        assertTrue(isWorkspaceMarkdownFile("README.md"))
        assertTrue(isWorkspaceMarkdownFile("notes/chapter.MARKDOWN"))
        assertFalse(isWorkspaceMarkdownFile("index.html"))
        assertFalse(isWorkspaceMarkdownFile("plain.txt"))
    }

    @Test fun `renderCell plain fast path and cache preserve autolinks markers and escaped pipes`() {
        val plain = WorkspaceMarkdownTables.renderCell("千早爱音 2026-12-01 3.14")
        assertEquals("千早爱音 2026-12-01 3.14", plain.text)
        assertTrue(plain.spans.isEmpty())
        assertTrue(plain.links.isEmpty())

        val autolink = WorkspaceMarkdownTables.renderCell("<https://example.com/anon>")
        assertTrue(autolink.spans.any { it.style == WorkspaceMarkdownStyle.LINK })

        val ordered = WorkspaceMarkdownTables.renderCell("1. 吉他手")
        assertEquals("吉他手", ordered.text)

        val cachedFirst = WorkspaceMarkdownTables.renderCell("**粗体** \\| `code | x`")
        val cachedSecond = WorkspaceMarkdownTables.renderCell("**粗体** \\| `code | x`")
        assertSame(cachedFirst, cachedSecond)
        assertEquals("粗体 | code | x", cachedFirst.text)
    }

    @Test fun `indented list item GFM table extracts line indent and formats with preserved indent`() {
        val source = "- 角色设定：\n    | 项目 | 说明 |\n    | --- | --- |\n    | 担当 | 节奏吉他 |\n\n后续段落"
        val analysis = WorkspaceMarkdownAnalyzer.analyze(source)
        assertEquals(1, analysis.tables.size)
        val rawRange = analysis.tables.single()
        val trimmedEnd = WorkspaceMarkdownTables.trimTableEnd(source, rawRange.last + 1)
        val extracted = checkNotNull(WorkspaceMarkdownTables.extractLeadingLineIndent(source, rawRange.first, trimmedEnd))
        val (lineStart, indent) = extracted
        assertEquals("    ", indent)
        assertEquals('\n', source[lineStart - 1])

        val parsed = checkNotNull(WorkspaceMarkdownTables.parse(source.substring(lineStart, trimmedEnd)))
        val updated = WorkspaceMarkdownTables.updateCell(parsed, 0, 1, "节奏吉他与作曲")
        val formatted = WorkspaceMarkdownTables.format(updated, "\n", indent)
        assertTrue(formatted.lines().all { it.startsWith("    | ") })
        assertEquals(updated, WorkspaceMarkdownTables.parse(formatted))

        // Non-whitespace prefix on the header line must not be accepted as a standalone table block.
        assertNull(WorkspaceMarkdownTables.extractLeadingLineIndent("- | a | b |\n  |---|---|\n", 2, 23))
    }

    @Test fun `debounced cell edit updates slot table immediately and coalesces outer source edit`() = runTest {
        val initial = "前言\n\n| 姓名 | 乐器 |\n| --- | --- |\n| 爱音 | 吉他 |\n\n尾声"
        val state = TextFieldState(initial, TextRange(0))
        val flush = WorkspaceEditorFlushController()
        val appliedSources = mutableListOf<String>()
        val coord = WorkspaceLiveTableCoordinator(
            state = state,
            initialScope = backgroundScope,
            initialFlushController = flush,
            onSourceApplied = { appliedSources += it },
        )
        val analysis = WorkspaceMarkdownAnalyzer.analyze(initial)
        coord.syncFromRanges(analysis.tables, initial)
        val slot = coord.slots.single()

        coord.onCellEdited(slot, 0, 1, "粉红电吉他")
        // In-memory table updates immediately for live column width, while outer TextFieldState waits 120ms.
        assertEquals("粉红电吉他", slot.table.rows[0][1])
        assertTrue(flush.hasPendingEdits)
        assertEquals(initial, state.text.toString())

        advanceTimeBy(80)
        coord.onCellEdited(slot, 0, 1, "粉红电吉他 ESP")
        assertEquals("粉红电吉他 ESP", slot.table.rows[0][1])
        assertEquals(initial, state.text.toString())

        advanceTimeBy(119)
        runCurrent()
        assertEquals(initial, state.text.toString())

        advanceTimeBy(1)
        runCurrent()
        assertFalse(flush.hasPendingEdits)
        assertTrue(state.text.toString().contains("粉红电吉他 ESP"))
        assertEquals(1, appliedSources.size)
        // Outer caret at offset 0 (outside table) stays preserved.
        assertEquals(TextRange(0), state.selection)
    }

    @Test fun `flush barrier commits pending cell edit before format or undo without corrupting offsets`() = runTest {
        val initial = "第一段\n\n| A | B |\n| --- | --- |\n| 1 | 2 |\n\n第二段"
        val state = TextFieldState(initial)
        val flush = WorkspaceEditorFlushController()
        val coord = WorkspaceLiveTableCoordinator(state = state, initialScope = backgroundScope, initialFlushController = flush)
        coord.syncFromRanges(WorkspaceMarkdownAnalyzer.analyze(initial).tables, initial)
        val slot = coord.slots.single()

        coord.onCellEdited(slot, 0, 0, "长单元格内容不丢字")
        assertTrue(flush.hasPendingEdits)

        // Simulate clicking toolbar Format ("段间空行" / "首行缩进") BEFORE 120ms expires:
        flush.flushNow()
        assertFalse(flush.hasPendingEdits)
        assertTrue(state.text.toString().contains("长单元格内容不丢字"))

        val fmt = checkNotNull(
            WorkspaceWritingFormat.apply(
                state.text.toString(),
                0,
                0,
                WorkspaceFormatCommand.INDENT,
                WorkspaceFormatKind.MARKDOWN,
            )
        )
        state.edit { replace(fmt.start, fmt.end, fmt.replacement) }
        coord.onObservedTextChange(state.text.toString(), markdown = true)

        // Advancing past 120ms must NOT fire any stale timer or corrupt surrounding prose.
        advanceTimeBy(250)
        runCurrent()
        val finalDoc = state.text.toString()
        assertTrue(finalDoc.startsWith("　　第一段"))
        assertTrue(finalDoc.endsWith("　　第二段"))
        assertTrue(finalDoc.contains("长单元格内容不丢字"))
    }

    @Test fun `typing above table synchronously shifts slot offsets and external revert cancels pending timer`() = runTest {
        val initial = "### 经历\n\n| 时期 | 事件 |\n| --- | --- |\n| 春 | 入学 |\n"
        val state = TextFieldState(initial)
        val flush = WorkspaceEditorFlushController()
        val coord = WorkspaceLiveTableCoordinator(state = state, initialScope = backgroundScope, initialFlushController = flush)
        coord.syncFromRanges(WorkspaceMarkdownAnalyzer.analyze(initial).tables, initial)
        val slot = coord.slots.single()
        val originalStart = slot.start

        // Frame 1: outer state inserts text above the table before LaunchedEffect runs.
        val inserted = "新增导语行\n"
        state.edit { replace(0, 0, inserted) }
        val frame1Range = checkNotNull(coord.effectiveRange(slot, state.text))
        assertEquals(originalStart + inserted.length, frame1Range.first)

        coord.onObservedTextChange(state.text.toString(), markdown = true)
        assertSame(slot, coord.slots.single())
        assertEquals(originalStart + inserted.length, slot.start)

        // Pending cell edit cancelled if an external source replacement arrives.
        coord.onCellEdited(slot, 0, 1, "组乐队")
        assertTrue(flush.hasPendingEdits)
        // Background analyzer arriving while dirty keeps in-memory edited cell intact.
        coord.syncFromRanges(listOf(slot.start until slot.endExclusive), state.text)
        assertEquals("组乐队", slot.table.rows[0][1])

        // External revert wipes pending debounce cleanly.
        state.revertWorkspaceEditorTo(initial)
        coord.onObservedTextChange(state.text.toString(), markdown = true)
        assertFalse(flush.hasPendingEdits)
        advanceTimeBy(250)
        runCurrent()
        assertEquals(initial, state.text.toString())
    }

    @Test fun `undo back to the last self edited source still rebases table offsets`() = runTest {
        val initial = "第一段\n\n| A | B |\n| --- | --- |\n| 1 | 2 |\n\n第二段"
        val state = TextFieldState(initial)
        val flush = WorkspaceEditorFlushController()
        val coord = WorkspaceLiveTableCoordinator(state = state, initialScope = backgroundScope, initialFlushController = flush)
        coord.syncFromRanges(WorkspaceMarkdownAnalyzer.analyze(initial).tables, initial)
        val slot = coord.slots.single()

        // Edit the table: S1 is the coordinator's own write.
        coord.onCellEdited(slot, 0, 0, "x")
        flush.flushNow()
        val s1 = state.text.toString()
        coord.onObservedTextChange(s1, markdown = true)

        // Type above the table (S2), then undo that typing: the text is S1 again.
        state.edit { replace(0, 0, "前面加的一行\n") }
        coord.onObservedTextChange(state.text.toString(), markdown = true)
        state.revertWorkspaceEditorTo(s1)
        coord.onObservedTextChange(state.text.toString(), markdown = true)
        assertEquals(s1.indexOf("| A"), slot.start)

        // Editing the table now must replace only the table.
        coord.onCellEdited(slot, 0, 1, "y")
        flush.flushNow()
        val doc = state.text.toString()
        assertTrue(doc, doc.startsWith("第一段\n\n| A"))
        assertTrue(doc, doc.endsWith("\n\n第二段"))
        assertEquals(listOf("x", "y"), checkNotNull(WorkspaceMarkdownAnalyzer.analyze(doc).tables.singleOrNull()).let {
            checkNotNull(WorkspaceMarkdownTables.parse(doc.substring(it.first, it.last + 1))).rows[0]
        })
    }
}
