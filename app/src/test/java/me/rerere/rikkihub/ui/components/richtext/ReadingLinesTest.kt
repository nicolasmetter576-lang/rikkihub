package me.rerere.rikkihub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingLinesTest {

    @Test
    fun readingLinesStoresConstraintsMaxWidthDistinctFromRenderedWidthAndMetadata() {
        val lines = ReadingLines(
            text = "Hello world\nSecond line",
            constraintsMaxWidth = 1080,
            height = 96,
            density = 2.75f,
            fontScale = 1.15f,
            starts = intArrayOf(0, 12),
            tops = floatArrayOf(0f, 48f),
            bottoms = floatArrayOf(44f, 96f),
        )

        assertEquals("Hello world\nSecond line", lines.text)
        assertEquals(1080, lines.constraintsMaxWidth)
        assertEquals(96, lines.height)
        assertEquals(2.75f, lines.density, 0f)
        assertEquals(1.15f, lines.fontScale, 0f)
        assertEquals(2, lines.lineCount)
        assertEquals(0, lines.getLineStart(0))
        assertEquals(12, lines.getLineStart(1))
        assertEquals(0f, lines.getLineTop(0), 0f)
        assertEquals(48f, lines.getLineTop(1), 0f)
        assertEquals(44f, lines.getLineBottom(0), 0f)
        assertEquals(96f, lines.getLineBottom(1), 0f)
    }

    @Test
    fun getLineForOffsetHandlesNormalBoundariesAndOutOfRangeOffsets() {
        val lines = ReadingLines(
            text = "alpha\nbeta\ngamma",
            constraintsMaxWidth = 720,
            height = 120,
            density = 2f,
            fontScale = 1f,
            starts = intArrayOf(0, 6, 11),
            tops = floatArrayOf(0f, 40f, 80f),
            bottoms = floatArrayOf(40f, 80f, 120f),
        )

        assertEquals(0, lines.getLineForOffset(-5))
        assertEquals(0, lines.getLineForOffset(0))
        assertEquals(0, lines.getLineForOffset(5))
        assertEquals(1, lines.getLineForOffset(6))
        assertEquals(1, lines.getLineForOffset(10))
        assertEquals(2, lines.getLineForOffset(11))
        assertEquals(2, lines.getLineForOffset(lines.text.length))
        assertEquals(2, lines.getLineForOffset(lines.text.length + 50))
    }

    @Test
    fun getLineForOffsetHandlesTrailingEmptyLineAndConsecutiveNewlines() {
        // "a\nb\n" produces 3 layout lines with starts [0, 2, 4] (line 2 is the trailing empty line).
        val trailing = ReadingLines(
            text = "a\nb\n",
            constraintsMaxWidth = 540,
            height = 90,
            density = 2f,
            fontScale = 1f,
            starts = intArrayOf(0, 2, 4),
            tops = floatArrayOf(0f, 30f, 60f),
            bottoms = floatArrayOf(30f, 60f, 90f),
        )

        assertEquals(0, trailing.getLineForOffset(0))
        assertEquals(0, trailing.getLineForOffset(1))
        assertEquals(1, trailing.getLineForOffset(2))
        assertEquals(1, trailing.getLineForOffset(3))
        assertEquals(2, trailing.getLineForOffset(4))
        assertEquals(2, trailing.getLineForOffset(10))

        // "\n\n" produces 3 empty lines with starts [0, 1, 2].
        val blanks = ReadingLines(
            text = "\n\n",
            constraintsMaxWidth = 540,
            height = 90,
            density = 2f,
            fontScale = 1f,
            starts = intArrayOf(0, 1, 2),
            tops = floatArrayOf(0f, 30f, 60f),
            bottoms = floatArrayOf(30f, 60f, 90f),
        )
        assertEquals(0, blanks.getLineForOffset(0))
        assertEquals(1, blanks.getLineForOffset(1))
        assertEquals(2, blanks.getLineForOffset(2))
    }

    @Test
    fun getLineForVerticalPositionHandlesInteriorBoundariesNaNAndLineSpacingGaps() {
        // Line spacing creates explicit gaps: [20..26), [46..52).
        val lines = ReadingLines(
            text = "line0\nline1\nline2",
            constraintsMaxWidth = 800,
            height = 72,
            density = 2f,
            fontScale = 1f,
            starts = intArrayOf(0, 6, 12),
            tops = floatArrayOf(0f, 26f, 52f),
            bottoms = floatArrayOf(20f, 46f, 72f),
        )

        assertEquals(0, lines.getLineForVerticalPosition(Float.NaN))
        assertEquals(0, lines.getLineForVerticalPosition(-10f))
        assertEquals(0, lines.getLineForVerticalPosition(0f))
        assertEquals(0, lines.getLineForVerticalPosition(19.9f))
        // Gap between line 0 bottom (20f) and line 1 top (26f) snaps cleanly to line 0.
        assertEquals(0, lines.getLineForVerticalPosition(20f))
        assertEquals(0, lines.getLineForVerticalPosition(23f))
        assertEquals(0, lines.getLineForVerticalPosition(25.99f))
        // Inside line 1.
        assertEquals(1, lines.getLineForVerticalPosition(26f))
        assertEquals(1, lines.getLineForVerticalPosition(45.5f))
        // Gap between line 1 bottom (46f) and line 2 top (52f) snaps cleanly to line 1.
        assertEquals(1, lines.getLineForVerticalPosition(46f))
        assertEquals(1, lines.getLineForVerticalPosition(51.9f))
        // Inside line 2 and below bottom.
        assertEquals(2, lines.getLineForVerticalPosition(52f))
        assertEquals(2, lines.getLineForVerticalPosition(72f))
        assertEquals(2, lines.getLineForVerticalPosition(500f))
    }

    @Test
    fun emptyReadingLinesReturnsSafeDefaults() {
        val empty = ReadingLines(
            text = "",
            constraintsMaxWidth = 0,
            height = 0,
            density = 1f,
            fontScale = 1f,
            starts = IntArray(0),
            tops = FloatArray(0),
            bottoms = FloatArray(0),
        )

        assertEquals(0, empty.lineCount)
        assertEquals(0, empty.getLineStart(0))
        assertEquals(0f, empty.getLineTop(0), 0f)
        assertEquals(0f, empty.getLineBottom(0), 0f)
        assertEquals(0, empty.getLineForOffset(5))
        assertEquals(0, empty.getLineForVerticalPosition(25f))
    }
}
