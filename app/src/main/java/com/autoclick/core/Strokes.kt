package com.autoclick.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * One finger's path (sampled points, in screen pixels) and how long it takes.
 * [startMs] is the delay before this stroke begins (only used for strokes that follow
 * each other, like the letters of 'write').
 */
class TimedStroke(val points: List<Point>, val durationMs: Int, val startMs: Int = 0)

/**
 * Turns gesture commands into the paths fingers follow. The engine uses it for multi and
 * the drawing commands, the previews use it for everything, so both always agree.
 */
object StrokePlanner {
    const val DEFAULT_TAP_MS = 30
    const val LIFT_GAP_MS = 40

    /**
     * One-finger gestures. Returns null if [c] is not one. [num] resolves a number (it may
     * throw if a variable is not set), [steps] says how many sample points a duration gets,
     * and [multiMs] is the duration of the surrounding multi block (used by 'finger' lines).
     * Throws IllegalArgumentException for invalid values such as a zero duration.
     */
    fun plan(
        c: Command,
        multiMs: Int?,
        steps: (Int) -> Int,
        dx: Int,
        dy: Int,
        num: (Num) -> Int
    ): TimedStroke? {
        fun pt(x: Num, y: Num) = Point((num(x) + dx).toFloat(), (num(y) + dy).toFloat())

        fun ms(n: Num): Int = positive(num(n), "duration")

        return when (c) {
            is Command.Tap -> {
                val p = pt(c.x, c.y)
                TimedStroke(listOf(p), c.durationMs?.let { ms(it) } ?: DEFAULT_TAP_MS)
            }

            is Command.Hold -> {
                val p = pt(c.x, c.y)
                TimedStroke(listOf(p), ms(c.durationMs))
            }

            is Command.Swipe -> {
                val a = pt(c.x1, c.y1)
                val b = pt(c.x2, c.y2)
                val d = ms(c.durationMs)
                TimedStroke(Curves.line(a, b, steps(d)), d)
            }

            is Command.Arc -> {
                val a = pt(c.x1, c.y1)
                val b = pt(c.x2, c.y2)
                val bend = num(c.bend)
                val d = ms(c.durationMs)
                TimedStroke(Curves.quadratic(a, Curves.arcControl(a, b, bend), b, steps(d)), d)
            }

            is Command.Bezier -> {
                val a = pt(c.x1, c.y1)
                val ctrl = pt(c.cx, c.cy)
                val b = pt(c.x2, c.y2)
                val d = ms(c.durationMs)
                TimedStroke(Curves.quadratic(a, ctrl, b, steps(d)), d)
            }

            is Command.Path -> {
                val pts = c.points.map { pt(it.x, it.y) }
                val d = ms(c.durationMs)
                TimedStroke(Curves.spline(pts, steps(d)), d)
            }

            is Command.FingerLine -> {
                val d = multiMs ?: throw IllegalArgumentException("'finger' needs a duration: multi <ms>")
                val a = pt(c.x1, c.y1)
                val b = pt(c.x2, c.y2)
                TimedStroke(Curves.line(a, b, steps(d)), d)
            }

            is Command.Circle -> {
                val center = pt(c.cx, c.cy)
                val r = positive(num(c.r), "radius")
                val d = ms(c.durationMs)
                val n = max(steps(d), 24)
                val pts = List(n) { i ->
                    val a = -PI / 2 + 2 * PI * i / (n - 1) // start at the top, go clockwise
                    Point((center.x + r * cos(a)).toFloat(), (center.y + r * sin(a)).toFloat())
                }
                TimedStroke(pts, d)
            }

            is Command.Rect -> {
                val topLeft = pt(c.x, c.y)
                val w = positive(num(c.w), "width").toFloat()
                val h = positive(num(c.h), "height").toFloat()
                val d = ms(c.durationMs)
                val corners = listOf(
                    topLeft,
                    Point(topLeft.x + w, topLeft.y),
                    Point(topLeft.x + w, topLeft.y + h),
                    Point(topLeft.x, topLeft.y + h),
                    topLeft
                )
                TimedStroke(Curves.resample(corners, max(steps(d), 40)), d)
            }

            else -> null
        }
    }

    /**
     * Every gesture command as a list of strokes: one for simple gestures, one per finger
     * for multi / pinch / rotate, and one per letter stroke (one after the other) for write.
     * Returns null for commands that are not gestures.
     */
    fun planAll(
        c: Command,
        multiMs: Int?,
        steps: (Int) -> Int,
        dx: Int,
        dy: Int,
        num: (Num) -> Int
    ): List<TimedStroke>? {
        return when (c) {
            is Command.Multi -> {
                val m = c.durationMs?.let { positive(num(it), "duration") }
                c.body.map {
                    plan(it, m, steps, dx, dy, num)
                        ?: throw IllegalArgumentException("only gestures can be used inside 'multi'")
                }
            }

            is Command.Pinch -> {
                val cx = num(c.cx) + dx
                val cy = num(c.cy) + dy
                val r1 = positive(num(c.r1), "radius")
                val r2 = positive(num(c.r2), "radius")
                val d = positive(num(c.durationMs), "duration")
                val angle = c.angle?.let { num(it) } ?: 0
                val ux = cos(Math.toRadians(angle.toDouble())).toFloat()
                val uy = sin(Math.toRadians(angle.toDouble())).toFloat()
                val n = steps(d)
                listOf(-1f, 1f).map { side ->
                    val a = Point(cx + side * ux * r1, cy + side * uy * r1)
                    val b = Point(cx + side * ux * r2, cy + side * uy * r2)
                    TimedStroke(Curves.line(a, b, n), d)
                }
            }

            is Command.Rotate -> {
                val cx = num(c.cx) + dx
                val cy = num(c.cy) + dy
                val r = positive(num(c.r), "radius")
                val from = num(c.from)
                val to = num(c.to)
                val d = positive(num(c.durationMs), "duration")
                val n = max(steps(d), 24)
                listOf(0, 180).map { offset ->
                    val pts = List(n) { i ->
                        val deg = from + offset + (to - from) * i.toDouble() / (n - 1)
                        val rad = Math.toRadians(deg)
                        Point((cx + r * cos(rad)).toFloat(), (cy + r * sin(rad)).toFloat())
                    }
                    TimedStroke(pts, d)
                }
            }

            is Command.Replay -> c.trace.strokes(c.speed)

            is Command.Write -> {
                val x = num(c.x) + dx
                val y = num(c.y) + dy
                val h = positive(num(c.height), "height")
                val total = positive(num(c.durationMs), "duration")
                val letters = StrokeFont.layout(c.text, x, y, h)
                require(letters.isNotEmpty()) { "there is nothing to write (unsupported characters?)" }
                val lengths = letters.map { Curves.length(it) }
                val totalLength = max(lengths.sum(), 1f)
                var start = 0
                letters.mapIndexed { i, pts ->
                    val d = max(20, (total * lengths[i] / totalLength).toInt())
                    val dense = Curves.densify(pts, max(4f, h / 10f))
                    val stroke = TimedStroke(dense, d, start)
                    start += d + LIFT_GAP_MS
                    stroke
                }
            }

            else -> plan(c, multiMs, steps, dx, dy, num)?.let { listOf(it) }
        }
    }

    private fun positive(v: Int, what: String): Int {
        require(v > 0) { "$what must be greater than 0" }
        return v
    }
}
