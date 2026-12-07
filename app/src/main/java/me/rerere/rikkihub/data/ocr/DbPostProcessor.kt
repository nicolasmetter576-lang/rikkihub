package me.rerere.rikkihub.data.ocr

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

object DbPostProcessor {
    const val DEFAULT_THRESH = 0.2f
    const val DEFAULT_BOX_THRESH = 0.4f
    const val DEFAULT_UNCLIP_RATIO = 1.4f
    const val DEFAULT_MAX_CANDIDATES = 3000

    private const val MIN_SIZE_BEFORE_UNCLIP = 3.0
    private const val MIN_SIZE_AFTER_UNCLIP = 5.0
    private const val MIN_COMPONENT_PIXELS = 4
    private const val MIN_SCALED_SIDE = 3.0

    fun process(
        pred: FloatArray,
        predHeight: Int,
        predWidth: Int,
        originalHeight: Int,
        originalWidth: Int,
        thresh: Float = DEFAULT_THRESH,
        boxThresh: Float = DEFAULT_BOX_THRESH,
        unclipRatio: Float = DEFAULT_UNCLIP_RATIO,
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
    ): List<List<OcrPoint>> {
        if (predHeight <= 0 || predWidth <= 0 || originalHeight <= 0 || originalWidth <= 0) {
            return emptyList()
        }
        val pixelCount = predHeight * predWidth
        if (pred.size < pixelCount || maxCandidates <= 0) {
            return emptyList()
        }

        val mask = ByteArray(pixelCount)
        for (i in 0 until pixelCount) {
            if (pred[i] > thresh) mask[i] = 1
        }

        val queue = IntArray(pixelCount)
        val rowMinX = IntArray(predHeight)
        val rowMaxX = IntArray(predHeight)
        val boxes = mutableListOf<List<OcrPoint>>()
        val scaleX = originalWidth.toDouble() / predWidth.toDouble()
        val scaleY = originalHeight.toDouble() / predHeight.toDouble()
        var candidates = 0

        outer@ for (sy in 0 until predHeight) {
            val seedRowOffset = sy * predWidth
            for (sx in 0 until predWidth) {
                val seedIdx = seedRowOffset + sx
                if (mask[seedIdx].toInt() != 1) continue
                if (candidates >= maxCandidates) break@outer
                candidates++

                var head = 0
                var tail = 0
                queue[tail++] = seedIdx
                mask[seedIdx] = 2

                var minY = sy
                var maxY = sy
                rowMinX[sy] = sx
                rowMaxX[sy] = sx
                var count = 0

                while (head < tail) {
                    val cur = queue[head++]
                    val cy = cur / predWidth
                    val cx = cur - cy * predWidth
                    count++

                    if (cy < minY) {
                        for (y in cy until minY) {
                            rowMinX[y] = predWidth
                            rowMaxX[y] = -1
                        }
                        minY = cy
                    }
                    if (cy > maxY) {
                        for (y in (maxY + 1)..cy) {
                            rowMinX[y] = predWidth
                            rowMaxX[y] = -1
                        }
                        maxY = cy
                    }
                    if (cx < rowMinX[cy]) rowMinX[cy] = cx
                    if (cx > rowMaxX[cy]) rowMaxX[cy] = cx

                    for (dy in -1..1) {
                        val ny = cy + dy
                        if (ny < 0 || ny >= predHeight) continue
                        val rowOff = ny * predWidth
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = cx + dx
                            if (nx < 0 || nx >= predWidth) continue
                            val nIdx = rowOff + nx
                            if (mask[nIdx].toInt() == 1) {
                                mask[nIdx] = 2
                                queue[tail++] = nIdx
                            }
                        }
                    }
                }

                if (count < MIN_COMPONENT_PIXELS) continue

                val boundary = ArrayList<Point2D>((maxY - minY + 1) * 2)
                for (y in minY..maxY) {
                    val leftX = rowMinX[y]
                    val rightX = rowMaxX[y]
                    if (rightX >= leftX) {
                        boundary.add(Point2D(leftX.toDouble(), y.toDouble()))
                        if (rightX != leftX) {
                            boundary.add(Point2D(rightX.toDouble(), y.toDouble()))
                        }
                    }
                }

                val rect = QuadGeometry.minAreaRect(boundary)
                if (rect == null || rect.minSide < MIN_SIZE_BEFORE_UNCLIP) continue

                val score = computeBoxScoreFast(pred, predWidth, predHeight, rect.corners)
                if (score < boxThresh) continue

                val expanded = PolygonUnclip.unclip(rect.corners, unclipRatio)
                val expandedRect = QuadGeometry.minAreaRect(expanded)
                if (expandedRect == null || expandedRect.minSide < MIN_SIZE_AFTER_UNCLIP) continue

                val scaled = expandedRect.corners.map { corner ->
                    OcrPoint(
                        x = roundHalfToEven(corner.x * scaleX).coerceIn(0, originalWidth).toFloat(),
                        y = roundHalfToEven(corner.y * scaleY).coerceIn(0, originalHeight).toFloat(),
                    )
                }

                val boxW = hypot(
                    (scaled[1].x - scaled[0].x).toDouble(),
                    (scaled[1].y - scaled[0].y).toDouble(),
                )
                val boxH = hypot(
                    (scaled[3].x - scaled[0].x).toDouble(),
                    (scaled[3].y - scaled[0].y).toDouble(),
                )
                if (boxW <= MIN_SCALED_SIDE || boxH <= MIN_SCALED_SIDE) continue

                boxes.add(scaled)
            }
        }

        return BoxSorter.sortQuads(boxes)
    }

    private fun computeBoxScoreFast(
        pred: FloatArray,
        predWidth: Int,
        predHeight: Int,
        quad: List<Point2D>,
    ): Float {
        var xmin = predWidth - 1
        var xmax = 0
        var ymin = predHeight - 1
        var ymax = 0
        for (p in quad) {
            xmin = minOf(xmin, floor(p.x).toInt().coerceAtLeast(0))
            xmax = maxOf(xmax, ceil(p.x).toInt().coerceAtMost(predWidth - 1))
            ymin = minOf(ymin, floor(p.y).toInt().coerceAtLeast(0))
            ymax = maxOf(ymax, ceil(p.y).toInt().coerceAtMost(predHeight - 1))
        }

        var sum = 0.0
        var count = 0
        for (y in ymin..ymax) {
            val rowOff = y * predWidth
            val py = y + 0.5
            for (x in xmin..xmax) {
                if (pointInQuad(x + 0.5, py, quad)) {
                    sum += pred[rowOff + x]
                    count++
                }
            }
        }
        return if (count > 0) (sum / count).toFloat() else 0f
    }

    private fun pointInQuad(px: Double, py: Double, quad: List<Point2D>): Boolean {
        var inside = false
        var j = quad.lastIndex
        for (i in quad.indices) {
            val xi = quad[i].x
            val yi = quad[i].y
            val xj = quad[j].x
            val yj = quad[j].y
            if (((yi > py) != (yj > py)) && (px < (xj - xi) * (py - yi) / (yj - yi) + xi)) {
                inside = !inside
            }
            j = i
        }
        return inside
    }
}
