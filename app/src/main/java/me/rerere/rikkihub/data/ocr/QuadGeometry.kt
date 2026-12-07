package me.rerere.rikkihub.data.ocr

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot

internal data class Point2D(
    val x: Double,
    val y: Double,
)

internal data class MinAreaRect(
    val corners: List<Point2D>,
    val minSide: Double,
)

internal fun roundHalfToEven(value: Double): Int {
    val floored = floor(value)
    val diff = value - floored
    val flooredInt = floored.toInt()
    return when {
        diff < 0.5 -> flooredInt
        diff > 0.5 -> flooredInt + 1
        flooredInt % 2 == 0 -> flooredInt
        else -> flooredInt + 1
    }
}

internal object QuadGeometry {
    private const val EPS = 1e-9
    private const val DEGENERATE_CROSS_EPS = 1e-3

    fun cross(o: Point2D, a: Point2D, b: Point2D): Double =
        (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

    fun signedArea(points: List<Point2D>): Double {
        if (points.size < 3) return 0.0
        var sum = 0.0
        for (i in points.indices) {
            val p1 = points[i]
            val p2 = points[(i + 1) % points.size]
            sum += p1.x * p2.y - p2.x * p1.y
        }
        return sum / 2.0
    }

    fun convexHull(points: List<Point2D>): List<Point2D> {
        if (points.size <= 1) return points
        val sorted = points.sortedWith(compareBy<Point2D>({ it.x }, { it.y }))
        val lower = ArrayList<Point2D>(sorted.size)
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0.0) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Point2D>(sorted.size)
        for (i in sorted.lastIndex downTo 0) {
            val p = sorted[i]
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0.0) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        lower.removeAt(lower.lastIndex)
        upper.removeAt(upper.lastIndex)
        lower.addAll(upper)
        return if (lower.isEmpty()) listOf(sorted.first()) else lower
    }

    fun minAreaRect(points: List<Point2D>): MinAreaRect? {
        val hull = convexHull(points)
        val n = hull.size
        if (n == 0) return null
        if (n == 1) {
            val p = hull[0]
            return MinAreaRect(corners = listOf(p, p, p, p), minSide = 0.0)
        }
        if (n == 2) {
            val a = hull[0]
            val b = hull[1]
            return MinAreaRect(corners = orderMinAreaRectPoints(listOf(a, b, b, a)), minSide = 0.0)
        }

        var bestArea = Double.POSITIVE_INFINITY
        var bestCorners: List<Point2D>? = null
        var bestMinSide = 0.0

        for (i in 0 until n) {
            val p1 = hull[i]
            val p2 = hull[(i + 1) % n]
            val ex = p2.x - p1.x
            val ey = p2.y - p1.y
            val len = hypot(ex, ey)
            if (len < EPS) continue

            val ux = ex / len
            val uy = ey / len
            val vx = -uy
            val vy = ux

            var minU = Double.POSITIVE_INFINITY
            var maxU = Double.NEGATIVE_INFINITY
            var minV = Double.POSITIVE_INFINITY
            var maxV = Double.NEGATIVE_INFINITY
            for (p in hull) {
                val u = p.x * ux + p.y * uy
                val v = p.x * vx + p.y * vy
                if (u < minU) minU = u
                if (u > maxU) maxU = u
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            val w = maxU - minU
            val h = maxV - minV
            val area = w * h
            if (area < bestArea) {
                bestArea = area
                bestMinSide = minOf(w, h)
                bestCorners = listOf(
                    Point2D(minU * ux + minV * vx, minU * uy + minV * vy),
                    Point2D(maxU * ux + minV * vx, maxU * uy + minV * vy),
                    Point2D(maxU * ux + maxV * vx, maxU * uy + maxV * vy),
                    Point2D(minU * ux + maxV * vx, minU * uy + maxV * vy),
                )
            }
        }
        val corners = bestCorners ?: return null
        return MinAreaRect(
            corners = orderMinAreaRectPoints(corners),
            minSide = bestMinSide,
        )
    }

    /**
     * Orders 4 rectangle corners into fixed clockwise image order: TL, TR, BR, BL.
     */
    fun orderMinAreaRectPoints(points: List<Point2D>): List<Point2D> {
        require(points.size == 4) { "Expected 4 points, got ${points.size}" }
        val sorted = points.sortedWith(compareBy<Point2D>({ it.x }, { it.y }))
        val topLeft: Point2D
        val bottomLeft: Point2D
        if (sorted[1].y > sorted[0].y) {
            topLeft = sorted[0]
            bottomLeft = sorted[1]
        } else {
            topLeft = sorted[1]
            bottomLeft = sorted[0]
        }

        val topRight: Point2D
        val bottomRight: Point2D
        if (sorted[3].y > sorted[2].y) {
            topRight = sorted[2]
            bottomRight = sorted[3]
        } else {
            topRight = sorted[3]
            bottomRight = sorted[2]
        }
        return listOf(topLeft, topRight, bottomRight, bottomLeft)
    }

    /**
     * Orders an arbitrary 4-point quad into clockwise TL, TR, BR, BL order, repairing
     * misordered or twisted point lists that could self-intersect under left/right pairing.
     */
    fun orderQuadPoints(points: List<Point2D>): List<Point2D> {
        require(points.size == 4) { "Expected 4 points, got ${points.size}" }
        val rectOrdered = orderMinAreaRectPoints(points)
        if (isStrictlyConvexClockwise(rectOrdered)) {
            return rectOrdered
        }
        val cx = points.sumOf { it.x } / 4.0
        val cy = points.sumOf { it.y } / 4.0
        val clockwise = points.sortedBy { atan2(it.y - cy, it.x - cx) }
        var topLeftIdx = 0
        var bestSum = clockwise[0].x + clockwise[0].y
        for (i in 1 until 4) {
            val s = clockwise[i].x + clockwise[i].y
            if (s < bestSum) {
                bestSum = s
                topLeftIdx = i
            }
        }
        return List(4) { offset -> clockwise[(topLeftIdx + offset) % 4] }
    }

    fun isDegenerateQuad(points: List<Point2D>): Boolean {
        if (points.size != 4) return true
        for (p in points) {
            if (!p.x.isFinite() || !p.y.isFinite()) return true
        }
        if (abs(signedArea(points)) <= DEGENERATE_CROSS_EPS) return true
        for (i in 0 until 4) {
            val c = cross(points[i], points[(i + 1) % 4], points[(i + 2) % 4])
            if (abs(c) <= DEGENERATE_CROSS_EPS) return true
        }
        return false
    }

    private fun isStrictlyConvexClockwise(points: List<Point2D>): Boolean {
        for (i in 0 until 4) {
            if (cross(points[i], points[(i + 1) % 4], points[(i + 2) % 4]) <= 0.0) {
                return false
            }
        }
        return true
    }
}
