package me.rerere.rikkihub.data.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DbPostProcessorTest {
    private fun fillRect(
        pred: FloatArray,
        width: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        value: Float,
    ) {
        for (y in y0..y1) {
            for (x in x0..x1) {
                pred[y * width + x] = value
            }
        }
    }

    private fun blockOf(
        text: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): OcrTextBlock = OcrTextBlock(
        text = text,
        confidence = 0.95f,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        quad = listOf(
            OcrPoint(left, top),
            OcrPoint(right, top),
            OcrPoint(right, bottom),
            OcrPoint(left, bottom),
        ),
    )

    @Test
    fun emptyOrSubThresholdMapReturnsNoBoxes() {
        val zeros = FloatArray(64 * 64)
        assertTrue(DbPostProcessor.process(zeros, 64, 64, 128, 128).isEmpty())

        val belowThresh = FloatArray(64 * 64) { 0.19f }
        assertTrue(DbPostProcessor.process(belowThresh, 64, 64, 128, 128).isEmpty())

        // Above pixel thresh (0.2f) but below boxThresh (0.4f) must be rejected.
        val belowBoxThresh = FloatArray(64 * 64)
        fillRect(belowBoxThresh, 64, 16, 20, 44, 30, 0.30f)
        assertTrue(DbPostProcessor.process(belowBoxThresh, 64, 64, 128, 128).isEmpty())
    }

    @Test
    fun detectsSyntheticBoxUnclipsAndScalesToOriginalDimensions() {
        val pW = 64
        val pH = 64
        val pred = FloatArray(pW * pH)
        fillRect(pred, pW, x0 = 16, y0 = 20, x1 = 40, y1 = 30, value = 0.92f)

        val boxes = DbPostProcessor.process(
            pred = pred,
            predHeight = pH,
            predWidth = pW,
            originalHeight = 256,
            originalWidth = 128,
        )

        assertEquals(1, boxes.size)
        val quad = boxes[0]
        assertEquals(4, quad.size)
        // Fixed clockwise TL, TR, BR, BL order
        assertTrue(quad[0].x < quad[1].x)
        assertTrue(quad[0].y < quad[3].y)
        assertTrue(quad[1].y < quad[2].y)
        assertTrue(quad[3].x < quad[2].x)

        // Unclip must expand beyond raw scaled bounds [32..80, 80..120] while clamped to image.
        val minX = quad.minOf { it.x }
        val maxX = quad.maxOf { it.x }
        val minY = quad.minOf { it.y }
        val maxY = quad.maxOf { it.y }
        assertTrue("Expected unclipped minX < 32, got $minX", minX < 32f)
        assertTrue("Expected unclipped maxX > 80, got $maxX", maxX > 80f)
        assertTrue("Expected unclipped minY < 80, got $minY", minY < 80f)
        assertTrue("Expected unclipped maxY > 120, got $maxY", maxY > 120f)
        assertTrue(minX >= 0f && maxX <= 128f && minY >= 0f && maxY <= 256f)
    }

    @Test
    fun detectsMultipleBoxesSortedInReadingOrder() {
        val pW = 96
        val pH = 96
        val pred = FloatArray(pW * pH)
        // Top-right slightly higher (y=12..20) than top-left (y=14..22), within 10px row band.
        fillRect(pred, pW, x0 = 56, y0 = 12, x1 = 80, y1 = 20, value = 0.9f)
        fillRect(pred, pW, x0 = 10, y0 = 14, x1 = 34, y1 = 22, value = 0.9f)
        // Second row well below.
        fillRect(pred, pW, x0 = 20, y0 = 60, x1 = 60, y1 = 70, value = 0.9f)

        val boxes = DbPostProcessor.process(
            pred = pred,
            predHeight = pH,
            predWidth = pW,
            originalHeight = 96,
            originalWidth = 96,
        )

        assertEquals(3, boxes.size)
        // Top-left must come before top-right despite slightly larger y.
        assertTrue(boxes[0][0].x < boxes[1][0].x)
        // Bottom row comes last.
        assertTrue(boxes[2][0].y > boxes[0][0].y + 20f)
    }

    @Test
    fun boxSorterIsStableUnderStaircaseYWithoutIntransitiveComparatorFailure() {
        // 40 boxes whose y rises by 4px each while x decreases; would crash TimSort with an intransitive Comparator.
        val staircase = (0 until 40).map { i ->
            blockOf(
                text = "B$i",
                left = (500 - i * 10).toFloat(),
                top = (i * 4).toFloat(),
                right = (540 - i * 10).toFloat(),
                bottom = (i * 4 + 20).toFloat(),
            )
        }.reversed()

        val sorted = BoxSorter.sortBlocks(staircase)
        assertEquals(40, sorted.size)

        // Two items within < 10px row band swap to left-to-right; item >= 10px lower stays below.
        val rowTest = listOf(
            blockOf("Right", left = 200f, top = 10f, right = 260f, bottom = 30f),
            blockOf("Left", left = 20f, top = 16f, right = 80f, bottom = 36f),
            blockOf("NextRow", left = 10f, top = 28f, right = 90f, bottom = 48f),
        )
        val sortedRow = BoxSorter.sortBlocks(rowTest)
        assertEquals(listOf("Left", "Right", "NextRow"), sortedRow.map { it.text })
    }

    @Test
    fun joinOcrLinesJoinsSameRowWithSpaceAndSeparateRowsWithNewline() {
        val blocks = listOf(
            blockOf("World", left = 120f, top = 104f, right = 210f, bottom = 134f),
            blockOf("Hello", left = 20f, top = 100f, right = 100f, bottom = 130f),
            blockOf("   ", left = 220f, top = 100f, right = 240f, bottom = 130f),
            // Slightly overlapping vertically from unclip, but wraps back to left margin on line 2.
            blockOf("Second", left = 20f, top = 131f, right = 110f, bottom = 161f),
            blockOf("Line", left = 125f, top = 132f, right = 190f, bottom = 162f),
        )

        assertEquals("Hello World\nSecond Line", joinOcrLines(blocks))
        assertEquals("", joinOcrLines(emptyList()))
    }

    @Test
    fun quadGeometryOrdersMisorderedPointsAndFlagsDegenerateQuads() {
        // Skewed trapezoid whose naive left/right pairing would self-intersect.
        val skewed = listOf(
            Point2D(10.0, 10.0),
            Point2D(0.0, 0.0),
            Point2D(10.0, 0.2),
            Point2D(9.0, 0.1),
        )
        val ordered = QuadGeometry.orderQuadPoints(skewed)
        assertEquals(4, ordered.size)
        assertTrue(QuadGeometry.signedArea(ordered) > 0.0)
        assertFalse(QuadGeometry.isDegenerateQuad(ordered))

        // Collinear points must be flagged degenerate.
        val collinear = listOf(
            Point2D(0.0, 0.0),
            Point2D(5.0, 0.0),
            Point2D(10.0, 0.0),
            Point2D(10.0, 10.0),
        )
        assertTrue(QuadGeometry.isDegenerateQuad(collinear))

        val withNaN = listOf(
            Point2D(Double.NaN, 0.0),
            Point2D(10.0, 0.0),
            Point2D(10.0, 10.0),
            Point2D(0.0, 10.0),
        )
        assertTrue(QuadGeometry.isDegenerateQuad(withNaN))
    }

    @Test
    fun polygonUnclipExpandsByAreaTimesRatioOverPerimeter() {
        // 20 x 10 rectangle: area = 200, perimeter = 60, ratio = 1.5 -> distance = 200 * 1.5 / 60 = 5.0
        val rect = listOf(
            Point2D(10.0, 10.0),
            Point2D(30.0, 10.0),
            Point2D(30.0, 20.0),
            Point2D(10.0, 20.0),
        )
        val expanded = PolygonUnclip.unclip(rect, 1.5f)
        val minX = expanded.minOf { it.x }
        val maxX = expanded.maxOf { it.x }
        val minY = expanded.minOf { it.y }
        val maxY = expanded.maxOf { it.y }

        assertEquals(5.0, minX, 0.1)
        assertEquals(35.0, maxX, 0.1)
        assertEquals(5.0, minY, 0.1)
        assertEquals(25.0, maxY, 0.1)
    }
}
