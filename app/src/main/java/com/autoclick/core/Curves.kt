package com.autoclick.core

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
}
