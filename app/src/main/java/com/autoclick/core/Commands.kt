package com.autoclick.core

data class Point(val x: Float, val y: Float) {
    fun shift(dx: Int, dy: Int) = Point(x + dx, y + dy)
}

/**
 * A number in a script: a literal (540), a variable ($n) or an expression
 * (($a * 2) + 10). Expressions are built from + - * / % and parentheses.
 */
sealed class Num {
    data class Lit(val value: Int) : Num() {
        override fun toString() = value.toString()
    }

    data class Var(val name: String) : Num() {
        override fun toString() = "\$$name"
    }

    /** op is one of + - * / % (integer arithmetic). */
    data class Bin(val op: Char, val left: Num, val right: Num) : Num() {
        override fun toString() = "($left $op $right)"
    }

    companion object {
        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        fun isName(s: String) = NAME.matches(s)

        /** One token: 540, $n, (expression) or an operator form without spaces like $a*2+10. */
        fun parse(token: String): Num? {
            if (token.startsWith('$') && isName(token.substring(1))) return Var(token.substring(1))
            val literal = token.toIntOrNull()
            if (literal != null) return Lit(literal)
            return ExprParser.parse(token)
        }
    }
}

/** Parses arithmetic: numbers, $variables, parentheses, unary minus, * / % before + -. */
object ExprParser {
    fun parse(text: String): Num? {
        val p = P(text)
        val v = p.expr() ?: return null
        p.skipWs()
        return if (p.atEnd()) v else null
    }

    private class P(private val s: String) {
        private var pos = 0

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun atEnd() = pos >= s.length

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        private fun isNameStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_'

        private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9'

        fun expr(): Num? {
            var left = term() ?: return null
            while (true) {
                skipWs()
                val c = peek()
                if (c != '+' && c != '-') break
                pos++
                val right = term() ?: return null
                left = Num.Bin(c, left, right)
            }
            return left
        }

        private fun term(): Num? {
            var left = unary() ?: return null
            while (true) {
                skipWs()
                val c = peek()
                if (c != '*' && c != '/' && c != '%') break
                pos++
                val right = unary() ?: return null
                left = Num.Bin(c, left, right)
            }
            return left
        }

        private fun unary(): Num? {
            skipWs()
            if (peek() == '-') {
                pos++
                val v = unary() ?: return null
                return if (v is Num.Lit) Num.Lit(-v.value) else Num.Bin('-', Num.Lit(0), v)
            }
            return primary()
        }

        private fun primary(): Num? {
            skipWs()
            val c = peek()
            if (c == '(') {
                pos++
                val v = expr() ?: return null
                skipWs()
                if (peek() != ')') return null
                pos++
                return v
            }
            if (c == '$') {
                pos++
                val start = pos
                if (!isNameStart(peek())) return null
                while (isNameChar(peek())) pos++
                return Num.Var(s.substring(start, pos))
            }
            if (c in '0'..'9') {
                val start = pos
                while (peek() in '0'..'9') pos++
                return s.substring(start, pos).toIntOrNull()?.let { Num.Lit(it) }
            }
            return null
        }
    }
}

data class NumPoint(val x: Num, val y: Num)

sealed class Condition {
    /** op is one of: == != < > <= >= */
    data class Compare(val left: Num, val op: String, val right: Num) : Condition()

    /** True when the screen pixel is within [tolerance] (per channel) of [rgb]. */
    data class Pixel(val x: Num, val y: Num, val rgb: Int, val tolerance: Int) : Condition()

    data class Not(val inner: Condition) : Condition()

    /**
     * Looks for a saved template image on the screen. [sim] is the minimum similarity in
     * percent (default 90), [area] is x, y, width, height (default: whole screen).
     * On success the center is stored in found_x / found_y.
     */
    data class FindImage(val name: String, val sim: Num?, val area: List<Num>?) : Condition()

    /** Looks for pixels of a color in an area; on success the center of all matches is stored in found_x / found_y. */
    data class FindColor(val rgb: Int, val tol: Num?, val area: List<Num>?) : Condition()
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
    data class Path(override val line: Int, val points: List<NumPoint>, val durationMs: Num) : Command()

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

    /**
     * Several gestures at the same time, one finger each. Every gesture keeps its own
     * duration and the multi block ends when the longest one is done. [durationMs] is only
     * used by 'finger' lines.
     */
    data class Multi(override val line: Int, val durationMs: Num?, val body: List<Command>) : Command()

    /** A straight finger line; only valid inside multi, where it lasts the multi duration. */
    data class FingerLine(
        override val line: Int,
        val x1: Num, val y1: Num, val x2: Num, val y2: Num
    ) : Command()

    data class Wait(override val line: Int, val min: Num, val max: Num) : Command()

    data class Jitter(override val line: Int, val px: Num) : Command()

    /** count == Lit(-1) means forever. */
    data class Repeat(override val line: Int, val count: Num, val body: List<Command>) : Command()

    data class SetVar(override val line: Int, val name: String, val value: Num) : Command()

    data class AddVar(override val line: Int, val name: String, val delta: Num) : Command()

    /** sub, mul, div, mod: name = name op value. */
    data class ArithVar(override val line: Int, val name: String, val op: Char, val value: Num) : Command()

    data class RandomVar(override val line: Int, val name: String, val min: Num, val max: Num) : Command()

    data class If(
        override val line: Int,
        val cond: Condition,
        val thenBody: List<Command>,
        val elseBody: List<Command>
    ) : Command()

    data class While(override val line: Int, val cond: Condition, val body: List<Command>) : Command()

    data class Break(override val line: Int) : Command()

    data class Continue(override val line: Int) : Command()

    data class Stop(override val line: Int) : Command()

    /** def name params ... end (top level only). */
    data class Def(
        override val line: Int,
        val name: String,
        val params: List<String>,
        val body: List<Command>
    ) : Command()

    data class Call(override val line: Int, val name: String, val args: List<Num>) : Command()

    /** Imports the functions (def blocks) of another saved script. */
    data class Include(override val line: Int, val name: String) : Command()

    /** Presses a hardware/navigation key (Android key code). */
    data class Key(override val line: Int, val code: Int, val name: String) : Command()

    /** Types text into the focused field. $name inside the text is replaced by the variable's value. */
    data class Type(override val line: Int, val text: String) : Command()

    /** Two fingers move toward / away from (cx, cy). angle (degrees) rotates the pinch axis. */
    data class Pinch(
        override val line: Int,
        val cx: Num, val cy: Num, val r1: Num, val r2: Num,
        val durationMs: Num, val angle: Num?
    ) : Command()

    /** Two fingers on opposite sides rotate around (cx, cy) from one angle to another (degrees). */
    data class Rotate(
        override val line: Int,
        val cx: Num, val cy: Num, val r: Num, val from: Num, val to: Num,
        val durationMs: Num
    ) : Command()

    data class Circle(
        override val line: Int,
        val cx: Num, val cy: Num, val r: Num, val durationMs: Num
    ) : Command()

    data class Rect(
        override val line: Int,
        val x: Num, val y: Num, val w: Num, val h: Num, val durationMs: Num
    ) : Command()

    /** Draws text with strokes (letters, digits and a few symbols). */
    data class Write(
        override val line: Int,
        val text: String, val x: Num, val y: Num, val height: Num, val durationMs: Num
    ) : Command()

    /** Replays a precise recording; speed is a percentage and scales time only. */
    data class Replay(override val line: Int, val speed: Int, val trace: Trace) : Command()

    /** Reads a number from the screen with OCR into a variable (-1 if none was found). */
    data class ReadNum(
        override val line: Int,
        val name: String, val x: Num, val y: Num, val w: Num, val h: Num
    ) : Command()
}
