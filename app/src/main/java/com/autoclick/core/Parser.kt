package com.autoclick.core

data class ParseError(val line: Int, val message: String)

data class ParseResult(val commands: List<Command>, val errors: List<ParseError>) {
    val ok: Boolean get() = errors.isEmpty()
}

/**
 * Turns script text into commands. It never throws: all problems are collected
 * in ParseResult.errors with their line numbers, so the editor can mark
 * them while the user types.
 */
object Parser {
    private val OPS = setOf("==", "!=", "<", ">", "<=", ">=")
    private val COLOR = Regex("#[0-9A-Fa-f]{6}")

    fun parse(source: String): ParseResult = Impl().run(source)

    /**
     * Removes a trailing '# comment'. A '#' starts a comment only at the start of the line
     * or after whitespace, and a '#' followed by exactly six hex digits in the middle of a
     * line is a color (as in 'pixel 5 5 #FF0000'), not a comment.
     */
    private fun stripComment(s: String): String {
        for (i in s.indices) {
            if (s[i] != '#') continue
            val atStart = s.substring(0, i).isBlank()
            val afterSpace = i > 0 && s[i - 1].isWhitespace()
            if (!atStart && !afterSpace) continue
            if (!atStart && looksLikeColor(s, i)) continue
            return s.substring(0, i)
        }
        return s
    }

    private fun looksLikeColor(s: String, hash: Int): Boolean {
        if (hash + 7 > s.length) return false
        for (k in hash + 1..hash + 6) {
            if (!(s[k].isDigit() || s[k] in 'a'..'f' || s[k] in 'A'..'F')) return false
        }
        return hash + 7 == s.length || !s[hash + 7].isLetterOrDigit()
    }

    private abstract class Frame(val line: Int)
    private abstract class Block(line: Int) : Frame(line) {
        abstract val body: MutableList<Command>
    }

    private class Root : Block(0) {
        override val body = mutableListOf<Command>()
    }

    private class RepeatFrame(line: Int, val count: Num) : Block(line) {
        override val body = mutableListOf<Command>()
    }

    private class WhileFrame(line: Int, val cond: Condition) : Block(line) {
        override val body = mutableListOf<Command>()
    }

    private class IfFrame(line: Int, val cond: Condition) : Block(line) {
        val thenBody = mutableListOf<Command>()
        val elseBody = mutableListOf<Command>()
        var inElse = false
        override val body: MutableList<Command> get() = if (inElse) elseBody else thenBody
    }

    private class PathFrame(line: Int, val ms: Num) : Frame(line) {
        val points = mutableListOf<Point>()
    }

    private class MultiFrame(line: Int, val ms: Num) : Frame(line) {
        val fingers = mutableListOf<Finger>()
    }

    private class Impl {
        val errors = mutableListOf<ParseError>()
        val stack = ArrayList<Frame>().apply { add(Root()) }

        fun run(source: String): ParseResult {
            source.lines().forEachIndexed { idx, raw ->
                val n = idx + 1
                val text = stripComment(raw).trim()
                if (text.isEmpty()) return@forEachIndexed
                val t = text.split(Regex("\\s+"))
                when (val top = stack.last()) {
                    is PathFrame -> pathLine(top, t, n)
                    is MultiFrame -> multiLine(top, t, n)
                    is Block -> commandLine(top, t, n)
                }
            }
            for (f in stack.drop(1)) err(f.line, "this block is never closed with 'end'")
            return ParseResult((stack[0] as Root).body, errors)
        }

        // ---------- helpers ----------

        fun err(line: Int, msg: String) {
            errors.add(ParseError(line, msg))
        }

        fun pop() {
            stack.removeAt(stack.lastIndex)
        }

        fun emit(parent: Block, c: Command) {
            parent.body.add(c)
        }

        /** Parses every token as a literal or $variable. */
        fun nums(tokens: List<String>, n: Int): List<Num>? {
            val out = ArrayList<Num>(tokens.size)
            for (tok in tokens) {
                val v = Num.parse(tok)
                if (v == null) {
                    err(n, "'$tok' is not a number or \$variable")
                    return null
                }
                out.add(v)
            }
            return out
        }

        /** Expects exactly [count] numbers after the command word. */
        fun numArgs(t: List<String>, count: Int, n: Int, usage: String): List<Num>? {
            if (t.size != count + 1) {
                err(n, "usage: $usage")
                return null
            }
            return nums(t.drop(1), n)
        }

        /** Plain integers only (used inside path / multi blocks). */
        fun lits(tokens: List<String>, n: Int): IntArray? {
            val out = IntArray(tokens.size)
            for (i in tokens.indices) {
                val v = tokens[i].toIntOrNull()
                if (v == null) {
                    err(n, "'${tokens[i]}' is not a whole number")
                    return null
                }
                out[i] = v
            }
            return out
        }

        fun positive(v: Num, n: Int, what: String = "duration"): Boolean {
            if (v is Num.Lit && v.value <= 0) {
                err(n, "$what must be greater than 0")
                return false
            }
            return true
        }

        fun isNegative(v: Num) = v is Num.Lit && v.value < 0

        // ---------- conditions ----------

        fun parseCondition(tokens: List<String>, n: Int): Condition? {
            if (tokens.isEmpty()) {
                err(n, "missing condition")
                return null
            }
            if (tokens[0].equals("not", ignoreCase = true)) {
                return parseCondition(tokens.drop(1), n)?.let { Condition.Not(it) }
            }
            if (tokens[0].equals("pixel", ignoreCase = true)) {
                val usage = "pixel x y #RRGGBB [tol N]"
                if ((tokens.size != 4 && tokens.size != 6) ||
                    (tokens.size == 6 && !tokens[4].equals("tol", ignoreCase = true))
                ) {
                    err(n, "usage: $usage")
                    return null
                }
                val x = Num.parse(tokens[1])
                val y = Num.parse(tokens[2])
                if (x == null || y == null) {
                    err(n, "pixel coordinates must be numbers or \$variables")
                    return null
                }
                if (!COLOR.matches(tokens[3])) {
                    err(n, "color must look like #RRGGBB")
                    return null
                }
                val rgb = tokens[3].substring(1).toInt(16)
                var tol = 0
                if (tokens.size == 6) {
                    val parsed = tokens[5].toIntOrNull()
                    if (parsed == null || parsed < 0) {
                        err(n, "tolerance must be a whole number >= 0")
                        return null
                    }
                    tol = parsed
                }
                return Condition.Pixel(x, y, rgb, tol)
            }
            if (tokens.size == 3 && tokens[1] in OPS) {
                val left = Num.parse(tokens[0])
                val right = Num.parse(tokens[2])
                if (left == null || right == null) {
                    err(n, "comparison values must be numbers or \$variables")
                    return null
                }
                return Condition.Compare(left, tokens[1], right)
            }
            err(n, "bad condition; use  \$a < 5   or   pixel x y #RRGGBB [tol N]   (optionally after 'not')")
            return null
        }

        // ---------- normal lines ----------

        fun commandLine(parent: Block, t: List<String>, n: Int) {
            when (t[0].lowercase()) {
                "tap" -> {
                    if (t.size != 3 && t.size != 4) {
                        err(n, "usage: tap x y [ms]")
                        return
                    }
                    val v = nums(t.drop(1), n) ?: return
                    if (v.size == 3 && !positive(v[2], n)) return
                    emit(parent, Command.Tap(n, v[0], v[1], v.getOrNull(2)))
                }

                "hold" -> numArgs(t, 3, n, "hold x y ms")?.let {
                    if (positive(it[2], n)) emit(parent, Command.Hold(n, it[0], it[1], it[2]))
                }

                "swipe" -> numArgs(t, 5, n, "swipe x1 y1 x2 y2 ms")?.let {
                    if (positive(it[4], n)) {
                        emit(parent, Command.Swipe(n, it[0], it[1], it[2], it[3], it[4]))
                    }
                }

                "bezier" -> numArgs(t, 7, n, "bezier x1 y1 cx cy x2 y2 ms")?.let {
                    if (positive(it[6], n)) {
                        emit(parent, Command.Bezier(n, it[0], it[1], it[2], it[3], it[4], it[5], it[6]))
                    }
                }

                "arc" -> {
                    if (t.size != 8 || t[5].lowercase() != "bend") {
                        err(n, "usage: arc x1 y1 x2 y2 bend <percent> <ms>")
                        return
                    }
                    val v = nums(listOf(t[1], t[2], t[3], t[4], t[6], t[7]), n) ?: return
                    if (positive(v[5], n)) {
                        emit(parent, Command.Arc(n, v[0], v[1], v[2], v[3], v[4], v[5]))
                    }
                }

                "wait" -> {
                    if (t.size != 2) {
                        err(n, "usage: wait ms   |   wait min..max")
                        return
                    }
                    val v = nums(t[1].split(".."), n) ?: return
                    when (v.size) {
                        1 ->
                            if (isNegative(v[0])) err(n, "wait time cannot be negative")
                            else emit(parent, Command.Wait(n, v[0], v[0]))
                        2 -> {
                            val lo = v[0]
                            val hi = v[1]
                            if (isNegative(lo) || (lo is Num.Lit && hi is Num.Lit && hi.value < lo.value)) {
                                err(n, "range must be min..max with min <= max")
                            } else {
                                emit(parent, Command.Wait(n, lo, hi))
                            }
                        }
                        else -> err(n, "usage: wait ms   |   wait min..max")
                    }
                }

                "jitter" -> numArgs(t, 1, n, "jitter px")?.let {
                    if (isNegative(it[0])) err(n, "jitter cannot be negative")
                    else emit(parent, Command.Jitter(n, it[0]))
                }

                "set", "add" -> {
                    if (t.size != 3) {
                        err(n, "usage: ${t[0]} name value")
                        return
                    }
                    if (!Num.isName(t[1])) {
                        err(n, "'${t[1]}' is not a valid variable name")
                        return
                    }
                    val v = Num.parse(t[2])
                    if (v == null) {
                        err(n, "'${t[2]}' is not a number or \$variable")
                        return
                    }
                    emit(
                        parent,
                        if (t[0].lowercase() == "set") Command.SetVar(n, t[1], v) else Command.AddVar(n, t[1], v)
                    )
                }

                "random" -> {
                    if (t.size != 4 || !Num.isName(t[1])) {
                        err(n, "usage: random name min max")
                        return
                    }
                    val v = nums(listOf(t[2], t[3]), n) ?: return
                    emit(parent, Command.RandomVar(n, t[1], v[0], v[1]))
                }

                "repeat" -> {
                    if (t.size != 2) {
                        err(n, "usage: repeat <count>   |   repeat forever")
                        return
                    }
                    val forever = t[1].equals("forever", ignoreCase = true)
                    val count: Num? = if (forever) Num.Lit(-1) else Num.parse(t[1])
                    if (count == null || (!forever && count is Num.Lit && count.value < 1)) {
                        err(n, "usage: repeat <count>   |   repeat forever")
                    } else {
                        stack.add(RepeatFrame(n, count))
                    }
                }

                "if", "while" -> {
                    val cond = parseCondition(t.drop(1), n) ?: return
                    if (t[0].lowercase() == "if") stack.add(IfFrame(n, cond)) else stack.add(WhileFrame(n, cond))
                }

                "else" -> {
                    if (parent !is IfFrame) {
                        err(n, "'else' without a matching 'if'")
                        return
                    }
                    if (parent.inElse) {
                        err(n, "duplicate 'else'")
                        return
                    }
                    parent.inElse = true
                }

                "stop" ->
                    if (t.size == 1) emit(parent, Command.Stop(n)) else err(n, "'stop' takes no values")

                "path" -> numArgs(t, 1, n, "path ms")?.let {
                    if (positive(it[0], n)) stack.add(PathFrame(n, it[0]))
                }

                "multi" -> numArgs(t, 1, n, "multi ms")?.let {
                    if (positive(it[0], n)) stack.add(MultiFrame(n, it[0]))
                }

                "end" -> {
                    if (parent is Root) {
                        err(n, "'end' without an open block")
                        return
                    }
                    pop()
                    val outer = stack.last() as Block
                    when (parent) {
                        is RepeatFrame ->
                            if (parent.body.isEmpty()) err(parent.line, "repeat block is empty")
                            else emit(outer, Command.Repeat(parent.line, parent.count, parent.body))
                        is WhileFrame ->
                            if (parent.body.isEmpty()) err(parent.line, "while block is empty")
                            else emit(outer, Command.While(parent.line, parent.cond, parent.body))
                        is IfFrame ->
                            if (parent.thenBody.isEmpty() && parent.elseBody.isEmpty()) {
                                err(parent.line, "if block is empty")
                            } else {
                                emit(outer, Command.If(parent.line, parent.cond, parent.thenBody, parent.elseBody))
                            }
                        else -> {}
                    }
                }

                else -> err(n, "unknown command '${t[0]}'")
            }
        }

        // ---------- inside "path ... end" ----------

        fun pathLine(f: PathFrame, t: List<String>, n: Int) {
            if (t[0].lowercase() == "end") {
                pop()
                if (f.points.size < 2) err(f.line, "path needs at least 2 points")
                else emit(stack.last() as Block, Command.Path(f.line, f.points, f.ms))
                return
            }
            if (t.size != 2) {
                err(n, "a path point must be: x y")
                return
            }
            val v = lits(t, n) ?: return
            f.points.add(Point(v[0].toFloat(), v[1].toFloat()))
        }

        // ---------- inside "multi ... end" ----------

        fun multiLine(f: MultiFrame, t: List<String>, n: Int) {
            when (t[0].lowercase()) {
                "end" -> {
                    pop()
                    if (f.fingers.isEmpty()) err(f.line, "multi needs at least 1 finger")
                    else emit(stack.last() as Block, Command.Multi(f.line, f.ms, f.fingers))
                }
                "finger" -> {
                    if (t.size != 5) {
                        err(n, "usage: finger x1 y1 x2 y2")
                        return
                    }
                    val v = lits(t.drop(1), n) ?: return
                    f.fingers.add(
                        Finger(Point(v[0].toFloat(), v[1].toFloat()), Point(v[2].toFloat(), v[3].toFloat()))
                    )
                }
                else -> err(n, "inside 'multi' only 'finger x1 y1 x2 y2' and 'end' are allowed")
            }
        }
    }
}
