package me.rerere.rikkihub.data.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.hypot
import kotlin.math.max

object QuadTextCrop {
    private const val VERTICAL_CROP_RATIO = 1.5
    private const val MAX_CROP_DIMENSION = 4096

    /**
     * Perspective-crops [quad] (4 corners) from [src]. Returns null when the quad is
     * degenerate/collinear or [Matrix.setPolyToPoly] rejects it. Rotates 90° CCW when
     * the cropped aspect ratio `dstH / dstW >= 1.5`.
     */
    fun crop(src: Bitmap, quad: List<OcrPoint>): Bitmap? {
        if (quad.size != 4) return null
        val pts = quad.map { Point2D(it.x.toDouble(), it.y.toDouble()) }
        if (pts.any { !it.x.isFinite() || !it.y.isFinite() }) return null

        val ordered = QuadGeometry.orderQuadPoints(pts)
        if (QuadGeometry.isDegenerateQuad(ordered)) return null

        val widthTop = hypot(ordered[0].x - ordered[1].x, ordered[0].y - ordered[1].y)
        val widthBottom = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
        val heightLeft = hypot(ordered[0].x - ordered[3].x, ordered[0].y - ordered[3].y)
        val heightRight = hypot(ordered[1].x - ordered[2].x, ordered[1].y - ordered[2].y)

        val maxW = max(widthTop, widthBottom)
        val maxH = max(heightLeft, heightRight)
        if (!maxW.isFinite() || !maxH.isFinite() || maxW < 1.0 || maxH < 1.0) return null

        val dstW = maxW.toInt().coerceIn(1, MAX_CROP_DIMENSION)
        val dstH = maxH.toInt().coerceIn(1, MAX_CROP_DIMENSION)

        val matrix = Matrix()
        val srcPts = floatArrayOf(
            ordered[0].x.toFloat(), ordered[0].y.toFloat(),
            ordered[1].x.toFloat(), ordered[1].y.toFloat(),
            ordered[2].x.toFloat(), ordered[2].y.toFloat(),
            ordered[3].x.toFloat(), ordered[3].y.toFloat(),
        )
        val dstPts = floatArrayOf(
            0f, 0f,
            dstW.toFloat(), 0f,
            dstW.toFloat(), dstH.toFloat(),
            0f, dstH.toFloat(),
        )
        if (!matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
            return null
        }

        val dst = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(dst)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, matrix, paint)

            if (dstH.toDouble() / dstW.toDouble() >= VERTICAL_CROP_RATIO) {
                val rot = Matrix().apply { postRotate(-90f) }
                val rotated = Bitmap.createBitmap(dst, 0, 0, dstW, dstH, rot, true)
                if (rotated !== dst) {
                    dst.recycle()
                }
                return rotated
            }
            return dst
        } catch (t: Throwable) {
            dst.recycle()
            throw t
        }
    }
}
