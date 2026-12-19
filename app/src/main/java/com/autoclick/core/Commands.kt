package com.autoclick.core

data class Point(val x: Float, val y: Float) {
    fun shift(dx: Int, dy: Int) = Point(x + dx, y + dy)
}

data class Finger(val from: Point, val to: Point)

/** A number in a script: either a literal (540) or a variable reference ($n). */
sealed class Num {
    data class Lit(val value: Int) : Num() {
        override fun toString() = value.toString()
    }

    data class Var(val name: String) : Num() {
        override fun toString() = "\$$name"
    }

    companion object {
        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        fun isName(s: String) = NAME.matches(s)

        fun parse(token: String): Num? =
            if (token.startsWith('$')) {
                token.substring(1).takeIf { isName(it) }?.let { Var(it) }
            } else {
                token.toIntOrNull()?.let { Lit(it) }
            }
    }
}

sealed class Condition {
    /** op is one of: == != < > <= >= */
    data class Compare(val left: Num, val op: String, val right: Num) : Condition()

    /** True when the screen pixel is within [tolerance] (per channel) of [rgb]. */
    data class Pixel(val x: Num, val y: Num, val rgb: Int, val tolerance: Int) : Condition()

    data class Not(val inner: Condition) : Condition()
}

/**
 * Every command carries its source line number so the UI can
 * highlight the running line and point at errors precisely.
 */
sealed class Command {
    abstract val line: Int

    /** durationMs == null means a normal quick tap; otherwise the finger stays down that long. */
    data class Tap(
        override val line: Int,
        val x: Num,
        val y: Num,
        val durationMs: Num? = null
    ) : Command()

    data class Hold(override val line: Int, val x: Num, val y: Num, val durationMs: Num) : Command()

    data class Swipe(
        override val line: Int,
        val x1: Num, val y1: Num, val x2: Num, val y2: Num,
        val durationMs: Num
    ) : Command()

    /** Free-form stroke through the given points (smoothed with a spline). */
    data class Path(override val line: Int, val points: List<Point>, val durationMs: Num) : Command()

    /** Curved swipe; bend is a percentage of the chord length (+ = left of travel direction). */
    data class Arc(
        override val line: Int,
        val x1: Num, val y1: Num, val x2: Num, val y2: Num,
        val bend: Num, val durationMs: Num
    ) : Command()

    /** Quadratic Bezier: start, control point, end. */
    data class Bezier(
        override val line: Int,
        val x1: Num, val y1: Num, val cx: Num, val cy: Num, val x2: Num, val y2: Num,
        val durationMs: Num
    ) : Command()

    data class Multi(override val line: Int, val durationMs: Num, val fingers: List<Finger>) : Command()

    data class Wait(override val line: Int, val min: Num, val max: Num) : Command()

    data class Jitter(override val line: Int, val px: Num) : Command()

    /** count == Lit(-1) means forever. */
    data class Repeat(override val line: Int, val count: Num, val body: List<Command>) : Command()

    data class SetVar(override val line: Int, val name: String, val value: Num) : Command()

    data class AddVar(override val line: Int, val name: String, val delta: Num) : Command()

    data class RandomVar(override val line: Int, val name: String, val min: Num, val max: Num) : Command()

    data class If(
        override val line: Int,
        val cond: Condition,
        val thenBody: List<Command>,
        val elseBody: List<Command>
    ) : Command()

    data class While(override val line: Int, val cond: Condition, val body: List<Command>) : Command()

    data class Stop(override val line: Int) : Command()
}
