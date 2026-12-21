package com.autoclick.core

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

object Curves {
    /** How many sample points a gesture gets, given what the injector can keep up with. */
    fun steps(durationMs: Int, minStepMs: Int): Int =
        (durationMs / max(minStepMs, 1)).coerceIn(2, 240)

    fun line(a: Point, b: Point, n: Int): List<Point> =
        List(n) { i ->
            val t = i / (n - 1f)
            Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
        }

    fun quadratic(a: Point, c: Point, b: Point, n: Int): List<Point> =
        List(n) { i ->
            val t = i / (n - 1f)
            val u = 1 - t
            Point(
                u * u * a.x + 2 * u * t * c.x + t * t * b.x,
                u * u * a.y + 2 * u * t * c.y + t * t * b.y
            )
        }

    /**
     * Control point for an arc. bendPercent is the maximum sag of the curve
     * relative to the chord length. Positive = left of the travel direction
     * as seen on screen, negative = right.
     */
    fun arcControl(a: Point, b: Point, bendPercent: Int): Point {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val k = 2f * bendPercent / 100f
        return Point((a.x + b.x) / 2 + dy * k, (a.y + b.y) / 2 - dx * k)
    }

    /** Smooth curve passing through every given point (Catmull-Rom). */
    fun spline(pts: List<Point>, n: Int): List<Point> {
        if (pts.size == 2) return line(pts[0], pts[1], n)
        val segs = pts.size - 1
        return List(n) { i ->
            val u = segs * i / (n - 1f)
            val s = min(u.toInt(), segs - 1)
            val t = u - s
            val p0 = pts[max(s - 1, 0)]
            val p1 = pts[s]
            val p2 = pts[s + 1]
            val p3 = pts[min(s + 2, pts.size - 1)]
            Point(
                catmull(p0.x, p1.x, p2.x, p3.x, t),
                catmull(p0.y, p1.y, p2.y, p3.y, t)
            )
        }
    }

    private fun catmull(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5f * (
            2 * p1 +
                (-p0 + p2) * t +
                (2 * p0 - 5 * p1 + 4 * p2 - p3) * t2 +
                (-p0 + 3 * p1 - 3 * p2 + p3) * t3
            )
    }

    /** Total length of a polyline. */
    fun length(pts: List<Point>): Float {
        var total = 0f
        for (i in 1 until pts.size) {
            total += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        return total
    }

    /** Inserts points so no segment is longer than [maxSeg]; the original corners stay. */
    fun densify(pts: List<Point>, maxSeg: Float): List<Point> {
        if (pts.size < 2) return pts
        val out = ArrayList<Point>()
        out.add(pts[0])
        for (i in 1 until pts.size) {
            val a = pts[i - 1]
            val b = pts[i]
            val len = hypot(b.x - a.x, b.y - a.y)
            val parts = max(1, kotlin.math.ceil(len / maxSeg).toInt())
            for (k in 1..parts) {
                val t = k / parts.toFloat()
                out.add(Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }
        return out
    }

    /** [n] points spaced evenly along the polyline (by distance). */
    fun resample(pts: List<Point>, n: Int): List<Point> {
        val total = length(pts)
        if (pts.size < 2 || total <= 0f) return List(n) { pts.first() }
        val out = ArrayList<Point>(n)
        var seg = 0
        var segStart = 0f
        for (k in 0 until n) {
            val target = total * k / (n - 1)
            while (seg < pts.size - 2) {
                val segLen = hypot(pts[seg + 1].x - pts[seg].x, pts[seg + 1].y - pts[seg].y)
                if (segStart + segLen >= target) break
                segStart += segLen
                seg++
            }
            val a = pts[seg]
            val b = pts[seg + 1]
            val segLen = hypot(b.x - a.x, b.y - a.y)
            val t = if (segLen <= 0f) 0f else ((target - segStart) / segLen).coerceIn(0f, 1f)
            out.add(Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
        }
        return out
    }
}
