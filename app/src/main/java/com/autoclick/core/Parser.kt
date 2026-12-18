package com.autoclick.core

data class ParseError(val line: Int, val message: String)

data class ParseResult(val commands: List<Command>, val errors: List<ParseError>) {
    val ok: Boolean get() = errors.isEmpty()
}

/**
 * Turns script text into commands. It never throws: all problems are collected
 * in ParseResult.errors with their line numbers, so the editor can underline
 * them while the user types.
 */
object Parser {
    fun parse(source: String): ParseResult = Impl().run(source)

    private abstract class Frame(val line: Int)
    private abstract class Block(line: Int) : Frame(line) { val body = mutableListOf<Command>() }
    private class Root : Block(0)
    private class RepeatFrame(line: Int, val count: Int) : Block(line)
    private class PathFrame(line: Int, val ms: Int) : Frame(line) { val points = mutableListOf<Point>() }
    private class MultiFrame(line: Int, val ms: Int) : Frame(line) { val fingers = mutableListOf<Finger>() }

    private class Impl {
        val errors = mutableListOf<ParseError>()
        val stack = ArrayList<Frame>().apply { add(Root()) }

        fun run(source: String): ParseResult {
            source.lines().forEachIndexed { idx, raw ->
                val n = idx + 1
                val text = raw.substringBefore('#').trim()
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

        fun err(line: Int, msg: String) { errors.add(ParseError(line, msg)) }

        fun pop() { stack.removeAt(stack.lastIndex) }

        fun emit(parent: Block, c: Command) { parent.body.add(c) }

        fun nums(tokens: List<String>, n: Int): IntArray? {
            val out = IntArray(tokens.size)
            for (i in tokens.indices) {
                out[i] = tokens[i].toIntOrNull() ?: run {
                    err(n, "'${tokens[i]}' is not a whole number")
                    return null
                }
            }
            return out
        }

        /** Expects exactly [count] integers after the command word. */
        fun args(t: List<String>, count: Int, n: Int, usage: String): IntArray? {
            if (t.size != count + 1) { err(n, "usage: $usage"); return null }
            return nums(t.drop(1), n)
        }

        fun positive(v: Int, n: Int, what: String = "duration"): Boolean {
            if (v <= 0) { err(n, "$what must be greater than 0"); return false }
            return true
        }

        // ---------- normal lines ----------

        fun commandLine(parent: Block, t: List<String>, n: Int) {
            when (t[0].lowercase()) {
                "tap" -> args(t, 2, n, "tap x y")?.let {
                    emit(parent, Command.Tap(n, it[0], it[1]))
                }

                "hold" -> args(t, 3, n, "hold x y ms")?.let {
                    if (positive(it[2], n)) emit(parent, Command.Hold(n, it[0], it[1], it[2]))
                }

                "swipe" -> args(t, 5, n, "swipe x1 y1 x2 y2 ms")?.let {
                    if (positive(it[4], n)) emit(parent, Command.Swipe(n, it[0], it[1], it[2], it[3], it[4]))
                }

                "bezier" -> args(t, 7, n, "bezier x1 y1 cx cy x2 y2 ms")?.let {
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
                    if (positive(v[5], n)) emit(parent, Command.Arc(n, v[0], v[1], v[2], v[3], v[4], v[5]))
                }

                "wait" -> {
                    if (t.size != 2) { err(n, "usage: wait ms   |   wait min..max"); return }
                    val v = nums(t[1].split(".."), n) ?: return
                    when (v.size) {
                        1 ->
                            if (v[0] < 0) err(n, "wait time cannot be negative")
                            else emit(parent, Command.Wait(n, v[0].toLong(), v[0].toLong()))
                        2 ->
                            if (v[0] < 0 || v[1] < v[0]) err(n, "range must be min..max with min <= max")
                            else emit(parent, Command.Wait(n, v[0].toLong(), v[1].toLong()))
                        else -> err(n, "usage: wait ms   |   wait min..max")
                    }
                }

                "jitter" -> args(t, 1, n, "jitter px")?.let {
                    if (it[0] < 0) err(n, "jitter cannot be negative")
                    else emit(parent, Command.Jitter(n, it[0]))
                }

                "repeat" -> {
                    if (t.size != 2) { err(n, "usage: repeat <count>   |   repeat forever"); return }
                    val forever = t[1].equals("forever", ignoreCase = true)
                    val count = if (forever) -1 else (t[1].toIntOrNull() ?: 0)
                    if (!forever && count < 1) err(n, "usage: repeat <count>   |   repeat forever")
                    else stack.add(RepeatFrame(n, count))
                }

                "path" -> args(t, 1, n, "path ms")?.let {
                    if (positive(it[0], n)) stack.add(PathFrame(n, it[0]))
                }

                "multi" -> args(t, 1, n, "multi ms")?.let {
                    if (positive(it[0], n)) stack.add(MultiFrame(n, it[0]))
                }

                "end" -> {
                    if (parent is Root) { err(n, "'end' without an open block"); return }
                    val rf = parent as RepeatFrame
                    pop()
                    val outer = stack.last() as Block
                    if (rf.body.isEmpty()) err(rf.line, "repeat block is empty")
                    else emit(outer, Command.Repeat(rf.line, rf.count, rf.body))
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
            if (t.size != 2) { err(n, "a path point must be: x y"); return }
            val v = nums(t, n) ?: return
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
                "finger" -> args(t, 4, n, "finger x1 y1 x2 y2")?.let {
                    f.fingers.add(
                        Finger(Point(it[0].toFloat(), it[1].toFloat()), Point(it[2].toFloat(), it[3].toFloat()))
                    )
                }
                else -> err(n, "inside 'multi' only 'finger x1 y1 x2 y2' and 'end' are allowed")
            }
        }
    }
}
