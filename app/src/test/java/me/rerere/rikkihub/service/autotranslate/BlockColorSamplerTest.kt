package me.rerere.rikkihub.service.autotranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockColorSamplerTest {

    @Test
    fun samplesOuterRingBackgroundAndHighContrastForeground() {
        val w = 100
        val h = 60
        val bg = 0xFF1E293B.toInt() // dark slate
        val fg = 0xFFFACC15.toInt() // bright yellow
        val pixels = IntArray(w * h) { bg }

        // Draw bright yellow strokes inside box (20..80, 15..45)
        for (y in 20 until 40) {
            for (x in 25 until 75 step 2) {
                pixels[y * w + x] = fg
            }
        }

        val grid = ColorSampleGrid(w, h, pixels)
        val sampled = BlockColorSampler.sampleBlock(grid, 20f, 15f, 80f, 45f)
        assertEquals(bg, sampled.backgroundColor)
        assertTrue(
            "Sampled text color must have WCAG contrast >= 4.5",
            BlockColorSampler.contrastRatio(sampled.textColor, sampled.backgroundColor) >= 4.5,
        )
        // Verify yellow channel dominance preserved
        val r = (sampled.textColor ushr 16) and 0xFF
        val g = (sampled.textColor ushr 8) and 0xFF
        val b = sampled.textColor and 0xFF
        assertTrue("Expected yellow-ish fg, got ($r,$g,$b)", r > 200 && g > 180 && b < 80)
    }

    @Test
    fun lowContrastForegroundFallsBackToWcagBlackOrWhite() {
        val w = 80
        val h = 40
        val bg = 0xFFE5E7EB.toInt() // light gray
        val lowContrastText = 0xFFCBD5E1.toInt() // pale gray
        val pixels = IntArray(w * h) { bg }
        for (y in 12 until 28) {
            for (x in 15 until 65) {
                pixels[y * w + x] = lowContrastText
            }
        }
        val sampled = BlockColorSampler.sampleBlock(ColorSampleGrid(w, h, pixels), 10f, 10f, 70f, 30f)
        assertEquals(0xFF111111.toInt(), sampled.textColor)
        assertTrue(BlockColorSampler.contrastRatio(sampled.textColor, sampled.backgroundColor) >= 4.5)
    }

    @Test
    fun edgeTouchingWholeRegionFallsBackToInnerBorderRing() {
        val w = 60
        val h = 40
        val bg = 0xFF0F172A.toInt()
        val pixels = IntArray(w * h) { bg }
        val sampled = BlockColorSampler.sampleWholeRegion(ColorSampleGrid(w, h, pixels))
        assertEquals(bg, sampled.backgroundColor)
        assertEquals(0xFFFFFFFF.toInt(), sampled.textColor)
    }

    @Test
    fun downsampleCapsMaxSideAndPreservesUltraNarrowShortSide() {
        val wide = IntArray(1200 * 3) { 0xFF334455.toInt() }
        val grid = ColorSampleGrid.downsample(wide, 1200, 3, maxSide = 240)
        assertEquals(240, grid.width)
        assertTrue("Short side must be >= 1, got ${grid.height}", grid.height >= 1)
        assertEquals(grid.width * grid.height, grid.pixels.size)
    }

    @Test
    fun cleanFrameMarkerDetectsExactAndSlightlyRoundedSentinelAndRejectsCleanFrame() {
        val w = 40
        val h = 20
        val clean = IntArray(w * h) { 0xFF222222.toInt() }
        assertFalse(CleanFrameMarker.containsSentinel(clean, w, h))

        val contaminated = clean.copyOf()
        for (y in 0 until CleanFrameMarker.MARKER_HEIGHT) {
            for (x in 0 until CleanFrameMarker.MARKER_WIDTH) {
                val base = CleanFrameMarker.SENTINEL_COLORS[x]
                // Shift green channel by +3 to simulate compositor rounding
                val r = (base ushr 16) and 0xFF
                val g = (((base ushr 8) and 0xFF) + 3).coerceAtMost(255)
                val b = base and 0xFF
                contaminated[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        assertTrue(CleanFrameMarker.containsSentinel(contaminated, w, h))
    }
}
