package com.autoclick.core

data class Point(val x: Float, val y: Float) {
    fun shift(dx: Int, dy: Int) = Point(x + dx, y + dy)
}

data class Finger(val from: Point, val to: Point)

/**
 * Every command carries its source line number so the UI can
 * highlight the running line and point at errors precisely.
 */
sealed class Command {
    abstract val line: Int

    data class Tap(override val line: Int, val x: Int, val y: Int) : Command()

    data class Hold(override val line: Int, val x: Int, val y: Int, val durationMs: Int) : Command()

    data class Swipe(
        override val line: Int,
        val x1: Int, val y1: Int, val x2: Int, val y2: Int,
        val durationMs: Int
    ) : Command()

    /** Free-form stroke through the given points (smoothed with a spline). */
    data class Path(override val line: Int, val points: List<Point>, val durationMs: Int) : Command()

    /** Curved swipe; bend is a percentage of the chord length (+ = left of travel direction). */
    data class Arc(
        override val line: Int,
        val x1: Int, val y1: Int, val x2: Int, val y2: Int,
        val bend: Int, val durationMs: Int
    ) : Command()

    /** Quadratic Bezier: start, control point, end. */
    data class Bezier(
        override val line: Int,
        val x1: Int, val y1: Int, val cx: Int, val cy: Int, val x2: Int, val y2: Int,
        val durationMs: Int
    ) : Command()

    data class Multi(override val line: Int, val durationMs: Int, val fingers: List<Finger>) : Command()

    data class Wait(override val line: Int, val minMs: Long, val maxMs: Long) : Command()

    data class Jitter(override val line: Int, val px: Int) : Command()

    /** count == -1 means forever. */
    data class Repeat(override val line: Int, val count: Int, val body: List<Command>) : Command()
}
