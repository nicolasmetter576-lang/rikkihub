package me.rerere.rikkihub.service.autotranslate

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

internal data class ColorSampleGrid(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ColorSampleGrid) return false
        return width == other.width && height == other.height && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + pixels.contentHashCode()
        return result
    }

    companion object {
        const val DEFAULT_MAX_SIDE = 240

        fun downsample(
            srcPixels: IntArray,
            srcWidth: Int,
            srcHeight: Int,
            maxSide: Int = DEFAULT_MAX_SIDE,
        ): ColorSampleGrid {
            require(srcWidth > 0 && srcHeight > 0) { "Source dimensions must be positive" }
            require(srcPixels.size >= srcWidth * srcHeight) { "Source pixels too small" }
            val longest = maxOf(srcWidth, srcHeight)
            if (longest <= maxSide) {
                return ColorSampleGrid(srcWidth, srcHeight, srcPixels.copyOf(srcWidth * srcHeight))
            }
            val scale = maxSide.toFloat() / longest.toFloat()
            val dstW = (srcWidth * scale).roundToInt().coerceAtLeast(1)
            val dstH = (srcHeight * scale).roundToInt().coerceAtLeast(1)
            val out = IntArray(dstW * dstH)
            for (y in 0 until dstH) {
                val sy = ((y.toLong() * srcHeight) / dstH).toInt().coerceIn(0, srcHeight - 1)
                val srcRow = sy * srcWidth
                val dstRow = y * dstW
                for (x in 0 until dstW) {
                    val sx = ((x.toLong() * srcWidth) / dstW).toInt().coerceIn(0, srcWidth - 1)
                    out[dstRow + x] = srcPixels[srcRow + sx]
                }
            }
            return ColorSampleGrid(dstW, dstH, out)
        }
    }
}

internal data class SampledColors(
    val backgroundColor: Int,
    val textColor: Int,
)

internal object BlockColorSampler {
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val NEAR_BLACK = 0xFF111111.toInt()
    private const val MIN_FG_BG_DISTANCE = 42.0
    private const val WCAG_AA_CONTRAST = 4.5

    /**
     * Samples background & contrasting foreground color for a block expressed in pixel coordinates
     * of [grid].
     */
    fun sampleBlock(
        grid: ColorSampleGrid,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): SampledColors {
        val w = grid.width
        val h = grid.height
        val l = floor(left).toInt().coerceIn(0, w - 1)
        val t = floor(top).toInt().coerceIn(0, h - 1)
        val r = ceil(right).toInt().coerceIn(l + 1, w)
        val b = ceil(bottom).toInt().coerceIn(t + 1, h)

        val bg = sampleOuterRingBackground(grid.pixels, w, h, l, t, r, b)
        val fg = sampleInteriorForeground(grid.pixels, w, h, l, t, r, b, bg)
        return SampledColors(backgroundColor = bg, textColor = fg)
    }

    /**
     * Samples background & contrasting foreground color for a block expressed in normalized
     * 0..1000 coordinates relative to [grid].
     */
    fun sampleNormalizedBlock(
        grid: ColorSampleGrid,
        leftNorm: Int,
        topNorm: Int,
        rightNorm: Int,
        bottomNorm: Int,
    ): SampledColors = sampleBlock(
        grid = grid,
        left = (leftNorm / 1000f) * grid.width,
        top = (topNorm / 1000f) * grid.height,
        right = (rightNorm / 1000f) * grid.width,
        bottom = (bottomNorm / 1000f) * grid.height,
    )

    fun sampleWholeRegion(grid: ColorSampleGrid): SampledColors =
        sampleBlock(grid, 0f, 0f, grid.width.toFloat(), grid.height.toFloat())

    private fun sampleOuterRingBackground(
        pixels: IntArray,
        w: Int,
        h: Int,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
    ): Int {
        val ring = 3
        val bucketCounts = HashMap<Int, Int>()
        val bucketR = HashMap<Int, Long>()
        val bucketG = HashMap<Int, Long>()
        val bucketB = HashMap<Int, Long>()

        fun addPixel(x: Int, y: Int) {
            if (x !in 0 until w || y !in 0 until h) return
            val argb = pixels[y * w + x]
            val red = (argb ushr 16) and 0xFF
            val green = (argb ushr 8) and 0xFF
            val blue = argb and 0xFF
            val key = ((red ushr 3) shl 10) or ((green ushr 3) shl 5) or (blue ushr 3)
            bucketCounts[key] = (bucketCounts[key] ?: 0) + 1
            bucketR[key] = (bucketR[key] ?: 0L) + red
            bucketG[key] = (bucketG[key] ?: 0L) + green
            bucketB[key] = (bucketB[key] ?: 0L) + blue
        }

        val outerL = (l - ring).coerceAtLeast(0)
        val outerT = (t - ring).coerceAtLeast(0)
        val outerR = (r + ring).coerceAtMost(w)
        val outerB = (b + ring).coerceAtMost(h)

        val stepX = ((outerR - outerL) / 48).coerceAtLeast(1)
        val stepY = ((outerB - outerT) / 48).coerceAtLeast(1)

        // Top and bottom outer strips
        for (y in outerT until t) {
            var x = outerL
            while (x < outerR) {
                addPixel(x, y)
                x += stepX
            }
        }
        for (y in b until outerB) {
            var x = outerL
            while (x < outerR) {
                addPixel(x, y)
                x += stepX
            }
        }
        // Left and right outer strips
        for (x in outerL until l) {
            var y = t
            while (y < b) {
                addPixel(x, y)
                y += stepY
            }
        }
        for (x in r until outerR) {
            var y = t
            while (y < b) {
                addPixel(x, y)
                y += stepY
            }
        }

        // Fallback when box touches all 4 image edges (e.g. whole-region mode): sample 3px inner border
        if (bucketCounts.isEmpty()) {
            val innerRing = minOf(3, maxOf(1, minOf(r - l, b - t) / 2))
            for (y in t until (t + innerRing).coerceAtMost(b)) {
                var x = l
                while (x < r) {
                    addPixel(x, y)
                    x += stepX
                }
            }
            for (y in (b - innerRing).coerceAtLeast(t) until b) {
                var x = l
                while (x < r) {
                    addPixel(x, y)
                    x += stepX
                }
            }
            for (x in l until (l + innerRing).coerceAtMost(r)) {
                var y = t
                while (y < b) {
                    addPixel(x, y)
                    y += stepY
                }
            }
            for (x in (r - innerRing).coerceAtLeast(l) until r) {
                var y = t
                while (y < b) {
                    addPixel(x, y)
                    y += stepY
                }
            }
        }

        val bestKey = bucketCounts.maxByOrNull { it.value }?.key ?: return NEAR_BLACK
        val count = bucketCounts[bestKey] ?: 1
        val avgR = ((bucketR[bestKey] ?: 0L) / count).toInt().coerceIn(0, 255)
        val avgG = ((bucketG[bestKey] ?: 0L) / count).toInt().coerceIn(0, 255)
        val avgB = ((bucketB[bestKey] ?: 0L) / count).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
    }

    private fun sampleInteriorForeground(
        pixels: IntArray,
        w: Int,
        h: Int,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        bgColor: Int,
    ): Int {
        val bgR = (bgColor ushr 16) and 0xFF
        val bgG = (bgColor ushr 8) and 0xFF
        val bgB = bgColor and 0xFF

        val bw = (r - l).coerceAtLeast(1)
        val bh = (b - t).coerceAtLeast(1)
        val area = bw.toLong() * bh.toLong()
        val stride = if (area > 400L) kotlin.math.sqrt(area.toDouble() / 400.0).toInt().coerceAtLeast(1) else 1

        val bucketCounts = HashMap<Int, Int>()
        val bucketR = HashMap<Int, Long>()
        val bucketG = HashMap<Int, Long>()
        val bucketB = HashMap<Int, Long>()

        var y = t
        var rowIdx = 0
        while (y < b) {
            val rowOff = y * w
            var x = l + (rowIdx % stride)
            while (x < r) {
                val argb = pixels[rowOff + x]
                val red = (argb ushr 16) and 0xFF
                val green = (argb ushr 8) and 0xFF
                val blue = argb and 0xFF
                if (colorDistance(red, green, blue, bgR, bgG, bgB) >= MIN_FG_BG_DISTANCE) {
                    val key = ((red ushr 3) shl 10) or ((green ushr 3) shl 5) or (blue ushr 3)
                    bucketCounts[key] = (bucketCounts[key] ?: 0) + 1
                    bucketR[key] = (bucketR[key] ?: 0L) + red
                    bucketG[key] = (bucketG[key] ?: 0L) + green
                    bucketB[key] = (bucketB[key] ?: 0L) + blue
                }
                x += stride
            }
            y += stride
            rowIdx++
        }

        var bestColor: Int? = null
        var bestScore = -1.0
        for ((key, count) in bucketCounts) {
            val avgR = ((bucketR[key] ?: 0L) / count).toInt().coerceIn(0, 255)
            val avgG = ((bucketG[key] ?: 0L) / count).toInt().coerceIn(0, 255)
            val avgB = ((bucketB[key] ?: 0L) / count).toInt().coerceIn(0, 255)
            val dist = colorDistance(avgR, avgG, avgB, bgR, bgG, bgB)
            val score = count.toDouble() * dist
            if (score > bestScore) {
                bestScore = score
                bestColor = (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
            }
        }

        if (bestColor != null && contrastRatio(bestColor, bgColor) >= WCAG_AA_CONTRAST) {
            return bestColor
        }
        return bestFallbackContrastColor(bgColor)
    }

    internal fun bestFallbackContrastColor(bgColor: Int): Int {
        val whiteRatio = contrastRatio(WHITE, bgColor)
        val blackRatio = contrastRatio(NEAR_BLACK, bgColor)
        return if (whiteRatio >= blackRatio) WHITE else NEAR_BLACK
    }

    internal fun contrastRatio(color1: Int, color2: Int): Double {
        val l1 = relativeLuminance(color1)
        val l2 = relativeLuminance(color2)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = channel((color ushr 16) and 0xFF)
        val g = channel((color ushr 8) and 0xFF)
        val b = channel(color and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun colorDistance(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Double {
        val dr = (r1 - r2).toDouble()
        val dg = (g1 - g2).toDouble()
        val db = (b1 - b2).toDouble()
        return kotlin.math.sqrt(2.0 * dr * dr + 4.0 * dg * dg + 3.0 * db * db) / 3.0
    }
}

/**
 * Deterministic 4x2 pixel 96-bit RGB sentinel drawn strictly on API <= 33 overlay borders when visible.
 * If a full-screen capture after hiding still contains this sentinel at the top-left corner, the
 * captured frame provably precedes the hide commit and is rejected as [NoNewFrame].
 */
internal object CleanFrameMarker {
    val SENTINEL_COLORS: IntArray = intArrayOf(
        0xFFFE01A2.toInt(),
        0xFF02FD5C.toInt(),
        0xFFA304FE.toInt(),
        0xFF5BFE03.toInt(),
    )
    const val MARKER_WIDTH = 4
    const val MARKER_HEIGHT = 2

    fun containsSentinel(
        pixels: IntArray,
        width: Int,
        height: Int,
        tolerancePerChannel: Int = 6,
    ): Boolean {
        if (width < MARKER_WIDTH || height < MARKER_HEIGHT) return false
        if (pixels.size < width * MARKER_HEIGHT) return false
        for (y in 0 until MARKER_HEIGHT) {
            val rowOff = y * width
            for (x in 0 until MARKER_WIDTH) {
                val expected = SENTINEL_COLORS[x]
                val actual = pixels[rowOff + x]
                if (!rgbClose(actual, expected, tolerancePerChannel)) {
                    return false
                }
            }
        }
        return true
    }

    private fun rgbClose(a: Int, b: Int, tol: Int): Boolean {
        val dr = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF))
        val dg = abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return dr <= tol && dg <= tol && db <= tol
    }
}
