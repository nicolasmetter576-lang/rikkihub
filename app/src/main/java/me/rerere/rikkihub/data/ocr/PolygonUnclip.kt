package me.rerere.rikkihub.data.ocr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal object PolygonUnclip {
    private const val EPS = 1e-6
    private const val ARC_TOLERANCE = 0.25

    fun unclip(points: List<Point2D>, unclipRatio: Float): List<Point2D> {
        if (points.size < 3) return points

        val signedArea = QuadGeometry.signedArea(points)
        val area = abs(signedArea)
        val perimeter = perimeter(points)
        if (!area.isFinite() || !perimeter.isFinite() || area <= EPS || perimeter <= EPS) {
            return points
        }

        val distance = area * unclipRatio / perimeter
        if (!distance.isFinite() || distance <= EPS) return points

        val clockwiseInImageCoords = signedArea > 0.0
        val normals = ArrayList<Point2D>(points.size)
        for (i in points.indices) {
            val start = points[i]
            val end = points[(i + 1) % points.size]
            val dx = end.x - start.x
            val dy = end.y - start.y
            val len = hypot(dx, dy)
            if (!len.isFinite() || len <= EPS) return points

            val normal = if (clockwiseInImageCoords) {
                Point2D(dy / len, -dx / len)
            } else {
                Point2D(-dy / len, dx / len)
            }
            normals.add(normal)
        }

        val expanded = ArrayList<Point2D>(points.size * 4)
        val stepAngle = arcStepAngle(distance)
        for (i in points.indices) {
            appendRoundJoin(
                output = expanded,
                center = points[i],
                fromNormal = normals[(i - 1 + normals.size) % normals.size],
                toNormal = normals[i],
                distance = distance,
                stepAngle = stepAngle,
                clockwiseInImageCoords = clockwiseInImageCoords,
            )
        }
        return if (expanded.size >= 3) expanded else points
    }

    private fun appendRoundJoin(
        output: MutableList<Point2D>,
        center: Point2D,
        fromNormal: Point2D,
        toNormal: Point2D,
        distance: Double,
        stepAngle: Double,
        clockwiseInImageCoords: Boolean,
    ) {
        val startAngle = atan2(fromNormal.y, fromNormal.x)
        var endAngle = atan2(toNormal.y, toNormal.x)
        if (clockwiseInImageCoords) {
            while (endAngle < startAngle) endAngle += 2.0 * PI
        } else {
            while (endAngle > startAngle) endAngle -= 2.0 * PI
        }

        val sweep = endAngle - startAngle
        val steps = ceil(abs(sweep) / stepAngle).toInt().coerceAtLeast(1)
        for (step in 0..steps) {
            val angle = startAngle + sweep * step.toDouble() / steps.toDouble()
            appendPoint(
                output,
                Point2D(
                    center.x + cos(angle) * distance,
                    center.y + sin(angle) * distance,
                ),
            )
        }
    }

    private fun arcStepAngle(distance: Double): Double {
        val ratio = (1.0 - ARC_TOLERANCE / distance).coerceIn(-1.0, 1.0)
        val step = 2.0 * acos(ratio)
        return if (step.isFinite() && step > EPS) step else PI / 8.0
    }

    private fun appendPoint(output: MutableList<Point2D>, point: Point2D) {
        val last = output.lastOrNull()
        if (last == null || hypot(point.x - last.x, point.y - last.y) > EPS) {
            output.add(point)
        }
    }

    private fun perimeter(points: List<Point2D>): Double {
        var length = 0.0
        for (i in points.indices) {
            val p1 = points[i]
            val p2 = points[(i + 1) % points.size]
            length += hypot(p2.x - p1.x, p2.y - p1.y)
        }
        return length
    }
}
