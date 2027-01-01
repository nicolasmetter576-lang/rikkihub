package me.rerere.rikkihub.ui.components.richtext

import androidx.compose.ui.unit.Constraints
import me.rerere.rikkihub.ui.components.table.allocateColumns
import me.rerere.rikkihub.ui.components.table.columnPhysicalBoundaries
import me.rerere.rikkihub.ui.components.table.columnPhysicalRanges
import org.jsoup.Jsoup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTablePlanTest {

    @Test
    fun buildTablePlanTrimsCellWhitespaceTokensAndPreservesLocalStartZero() {
        val markdown = """
            |   Name   |   Details   |   Repeat   |
            | -------- | ----------- | ---------- |
            |   Alice  |   **bold** and `code`   |   Alice    |
            |          |   inline ${'$'}x^2${'$'}   |   [link](https://example.com) |
        """.trimIndent()

        val parsed = parseMarkdown(markdown)
        assertEquals(1, parsed.tablePlans.size)
        val plan = parsed.tablePlans.values.single()

        assertEquals(3, plan.columnCount)
        assertEquals(listOf("Name", "Details", "Repeat"), plan.headers)
        assertEquals(2, plan.bodyCells.size)

        val alice0 = plan.bodyCells[0][0]
        val alice2 = plan.bodyCells[0][2]
        assertTrue(alice0 is CellPlan.PlainText)
        assertEquals("Alice", alice0.raw)
        assertEquals(0, (alice0 as CellPlan.PlainText).localStart)
        assertSame("Identical cells in a table batch should share the same CellPlan", alice0, alice2)

        val inlineCell = plan.bodyCells[0][1]
        assertTrue("Inline bold/code cell should use InlineAst fast path", inlineCell is CellPlan.InlineAst)
        val inlineAst = inlineCell as CellPlan.InlineAst
        assertEquals("**bold** and `code`", inlineAst.raw)
        assertEquals(0, inlineAst.localStart)
        assertFalse(inlineAst.hasInlineMath)
        assertEquals(
            "**bold** and `code`",
            inlineAst.content.substring(inlineAst.inlineNodes.first().startOffset, inlineAst.inlineNodes.last().endOffset),
        )

        assertSame(CellPlan.Empty, plan.bodyCells[1][0])

        val mathCell = plan.bodyCells[1][1]
        assertTrue("Inline math cell should stay on InlineAst fast path", mathCell is CellPlan.InlineAst)
        assertTrue((mathCell as CellPlan.InlineAst).hasInlineMath)

        val linkCell = plan.bodyCells[1][2]
        assertTrue("Inline link cell should stay on InlineAst fast path", linkCell is CellPlan.InlineAst)
        assertFalse(linkCell.needsWidthHint)
    }

    @Test
    fun buildTablePlanHandlesEscapedPipeAndCsvFormatting() {
        val markdown = """
            | Expr | Note |
            | ---- | ---- |
            | a\|b | "quoted", value |
        """.trimIndent()

        val parsed = parseMarkdown(markdown)
        val plan = parsed.tablePlans.values.single()
        assertEquals(2, plan.columnCount)
        assertEquals("a\\|b", plan.rows[0][0])

        val escapedCell = plan.bodyCells[0][0]
        assertTrue("Escaped pipe should stay on fast path", escapedCell is CellPlan.PlainText || escapedCell is CellPlan.InlineAst)
        assertFalse(escapedCell.needsWidthHint)

        val csv = buildTableCsv(plan.headers, plan.rows)
        val expectedCsv = "Expr,Note\na\\|b,\"\"\"quoted\"\", value\"\n"
        assertEquals(expectedCsv, csv)
    }

    @Test
    fun buildTablePlanFallsBackToPreParsedForBlockLevelAndComplexCells() {
        assertTrue(startsWithBlockLevelSyntax("# Heading"))
        assertTrue(startsWithBlockLevelSyntax("- item"))
        assertTrue(startsWithBlockLevelSyntax("1. ordered"))
        assertTrue(startsWithBlockLevelSyntax("> quote"))
        assertTrue(startsWithBlockLevelSyntax("```kotlin"))
        assertTrue(startsWithBlockLevelSyntax("---"))
        assertFalse(startsWithBlockLevelSyntax("plain text"))
        assertFalse(startsWithBlockLevelSyntax("2027-01-01"))
        assertFalse(startsWithBlockLevelSyntax("-negative"))

        val markdown = """
            | Heading | List | Quote | BlockMath | Image |
            | ------- | ---- | ----- | --------- | ----- |
            | # Title | - item | > quoted | ${'$'}${'$'}a+b${'$'}${'$'} | ![pic](https://example.com/a.png) |
        """.trimIndent()

        val parsed = parseMarkdown(markdown)
        val plan = parsed.tablePlans.values.single()
        val row = plan.bodyCells[0]

        for (col in 0 until 5) {
            assertTrue("Column $col must fall back to pre-parsed CellPlan.Parsed", row[col] is CellPlan.Parsed)
        }
        assertTrue("Block math cell must request width hint", row[3].needsWidthHint)
        assertTrue("Image cell must request width hint", row[4].needsWidthHint)
    }

    @Test
    fun allocateColumnsIsOverflowSafeRespectsMinMaxPreStretchAndPreservesHorizontalScroll() {
        // Overflow safety with very large column widths.
        val large = allocateColumns(
            natural = intArrayOf(Int.MAX_VALUE / 2, Int.MAX_VALUE / 2, Int.MAX_VALUE / 2),
            min = intArrayOf(0, 0, 0),
            max = intArrayOf(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE),
            viewport = 1000,
            stretch = true,
        )
        assertArrayEquals(intArrayOf(Int.MAX_VALUE / 2, Int.MAX_VALUE / 2, Int.MAX_VALUE / 2), large)

        // Pre-stretch min/max clamp + proportional stretch with rounding remainder to last column.
        val stretched = allocateColumns(
            natural = intArrayOf(10, 500, 100),
            min = intArrayOf(50, 50, 50),
            max = intArrayOf(200, 200, 200),
            viewport = 500,
            stretch = true,
        )
        // Clamped natural = [50, 200, 100], sum = 350, extra = 150.
        // col 0 += (150*50)/350 = 21 -> 71
        // col 1 += (150*200)/350 = 85 -> 285
        // col 2 += 150 - 106 = 44 -> 144
        assertArrayEquals(intArrayOf(71, 285, 144), stretched)
        assertEquals(500, stretched.sum())

        // Infinite viewport never stretches.
        val infinite = allocateColumns(
            natural = intArrayOf(80, 120),
            min = intArrayOf(60, 60),
            max = intArrayOf(300, 300),
            viewport = Constraints.Infinity,
            stretch = true,
        )
        assertArrayEquals(intArrayOf(80, 120), infinite)

        // Viewport smaller than natural sum must NOT compress columns (preserves horizontal scroll).
        val overflowViewport = allocateColumns(
            natural = intArrayOf(200, 250, 180),
            min = intArrayOf(60, 60, 60),
            max = intArrayOf(400, 400, 400),
            viewport = 320,
            stretch = true,
        )
        assertArrayEquals(intArrayOf(200, 250, 180), overflowViewport)
    }

    @Test
    fun columnPhysicalRangesAndBoundariesMirrorCorrectlyInRtlForUnequalWidths() {
        val widths = intArrayOf(100, 220, 80)
        val total = widths.sum()

        val ltrRanges = columnPhysicalRanges(widths, total, isRtl = false)
        assertEquals(0 until 100, ltrRanges[0])
        assertEquals(100 until 320, ltrRanges[1])
        assertEquals(320 until 400, ltrRanges[2])
        assertArrayEquals(intArrayOf(0, 100, 320, 400), columnPhysicalBoundaries(widths, total, isRtl = false))

        val rtlRanges = columnPhysicalRanges(widths, total, isRtl = true)
        assertEquals(300 until 400, rtlRanges[0])
        assertEquals(80 until 300, rtlRanges[1])
        assertEquals(0 until 80, rtlRanges[2])
        assertArrayEquals(intArrayOf(400, 300, 80, 0), columnPhysicalBoundaries(widths, total, isRtl = true))
    }

    @Test
    fun htmlRenderPlanMarksComplexTableCellsWithNeedsWidthHint() {
        val html = """
            <table>
              <thead>
                <tr><th>Simple</th><th>Nested</th><th>Details</th><th>Image</th><th>Code</th><th>Math</th></tr>
              </thead>
              <tbody>
                <tr>
                  <td><b>Bold</b> and <code>code</code></td>
                  <td><table><tr><td>inner</td></tr></table></td>
                  <td><details><summary>More</summary><p>Body</p></details></td>
                  <td><img src="https://example.com/a.png" /></td>
                  <td><pre><code>val x = 1</code></pre></td>
                  <td><span class="math" inline="false">x^2</span></td>
                </tr>
              </tbody>
            </table>
        """.trimIndent()

        val plan = buildHtmlRenderPlan(Jsoup.parse(html))
        val tableElement = plan.bodyChildren.filterIsInstance<HtmlPlanElement>().firstOrNull { it.tag == "table" }
        assertNotNull(tableElement)
        val tablePlan = tableElement!!.tablePlan
        assertNotNull(tablePlan)

        val row = tablePlan!!.rows[0]
        assertFalse("Pure inline cell should not require width hint", row[0].needsWidthHint)
        assertTrue("Nested table cell must require width hint", row[1].needsWidthHint)
        assertTrue("Details cell must require width hint", row[2].needsWidthHint)
        assertTrue("Image cell must require width hint", row[3].needsWidthHint)
        assertTrue("Pre/code block cell must require width hint", row[4].needsWidthHint)
        assertTrue("Block math cell must require width hint", row[5].needsWidthHint)
    }
}
