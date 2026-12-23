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
    private val MULTI_ALLOWED = setOf(
        "tap", "hold", "swipe", "arc", "bezier", "path", "finger", "circle", "rect", "end"
    )
    private val ARITH = mapOf("sub" to '-', "mul" to '*', "div" to '/', "mod" to '%')

    /** Android key codes for the 'key' command. */
    val KEYS: Map<String, Int> = mapOf(
        "back" to 4, "home" to 3, "recents" to 187, "enter" to 66, "menu" to 82,
        "power" to 26, "volup" to 24, "voldown" to 25, "delete" to 67, "tab" to 61,
        "space" to 62, "escape" to 111, "up" to 19, "down" to 20, "left" to 21,
        "right" to 22, "search" to 84, "camera" to 27, "mute" to 164, "notifications" to 83
    )

    fun parse(source: String): ParseResult = Impl().run(source)

    /**
     * Removes a trailing '# comment'. A '#' starts a comment only at the start of the line
     * or after whitespace, never inside "quotes", and a '#' followed by exactly six hex
     * digits in the middle of a line is a color (as in 'pixel 5 5 #FF0000'), not a comment.
     */
    private fun stripComment(s: String): String {
        var quoted = false
        for (i in s.indices) {
            val ch = s[i]
            if (ch == '"') {
                quoted = !quoted
                continue
            }
            if (quoted || ch != '#') continue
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

    /**
     * Splits on whitespace, but keeps a parenthesized group like ($a + 10) and a quoted
     * string like "hello world" in one token.
     */
    private fun tokenize(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var depth = 0
        var quoted = false
        for (ch in s) {
            when {
                ch == '"' -> {
                    quoted = !quoted
                    cur.append(ch)
                }
                quoted -> cur.append(ch)
                ch == '(' -> {
                    depth++
                    cur.append(ch)
                }
                ch == ')' -> {
                    if (depth > 0) depth--
                    cur.append(ch)
                }
                ch.isWhitespace() && depth == 0 -> {
                    if (cur.isNotEmpty()) {
                        out.add(cur.toString())
                        cur.clear()
                    }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun unquote(tok: String): String =
        if (tok.length >= 2 && tok.first() == '"' && tok.last() == '"') tok.substring(1, tok.length - 1) else tok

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

    private class DefFrame(line: Int, val name: String, val params: List<String>) : Block(line) {
        override val body = mutableListOf<Command>()
    }

    private class MultiFrame(line: Int, val ms: Num?) : Block(line) {
        override val body = mutableListOf<Command>()
    }

    private class TraceFrame(
        line: Int,
        val speed: Int,
        val maxX: Int,
        val maxY: Int,
        val width: Int,
        val height: Int,
        val rotation: Int
    ) : Frame(line) {
        val events = ArrayList<TraceEvent>()
        var down = 0 // bit mask of fingers that are down
        var full = false
        var phaseUs = -1L
    }

    private class PathFrame(line: Int, val ms: Num) : Frame(line) {
        val points = mutableListOf<NumPoint>()
    }

    private class Impl {
        val errors = mutableListOf<ParseError>()
        val stack = ArrayList<Frame>().apply { add(Root()) }

        fun run(source: String): ParseResult {
            source.lines().forEachIndexed { idx, raw ->
                val n = idx + 1
                val text = stripComment(raw).trim()
                if (text.isEmpty()) return@forEachIndexed
                val t = tokenize(text)
                if (t.isEmpty()) return@forEachIndexed
                when (val top = stack.last()) {
                    is PathFrame -> pathLine(top, t, n)
                    is TraceFrame -> traceLine(top, t, n)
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

        /** Parses every token as a number, $variable or expression. */
        fun nums(tokens: List<String>, n: Int): List<Num>? {
            val out = ArrayList<Num>(tokens.size)
            for (tok in tokens) {
                val v = Num.parse(tok)
                if (v == null) {
                    err(n, "'$tok' is not a number, \$variable or (expression)")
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

        fun positive(v: Num, n: Int, what: String = "duration"): Boolean {
            if (v is Num.Lit && v.value <= 0) {
                err(n, "$what must be greater than 0")
                return false
            }
            return true
        }

        fun isNegative(v: Num) = v is Num.Lit && v.value < 0

        /** True when the current position is inside a repeat/while of the current function. */
        fun inLoop(): Boolean {
            for (i in stack.indices.reversed()) {
                val f = stack[i]
                if (f is RepeatFrame || f is WhileFrame) return true
                if (f is DefFrame) return false
            }
            return false
        }

        // ---------- conditions ----------

        /** Parses  sim N  and  area x y w h  options after the name/color of a find condition. */
        fun findOptions(
            tokens: List<String>,
            from: Int,
            valueWord: String,
            n: Int
        ): Triple<Num?, List<Num>?, Boolean> {
            var value: Num? = null
            var area: List<Num>? = null
            var i = from
            while (i < tokens.size) {
                when (tokens[i].lowercase()) {
                    valueWord -> {
                        val v = tokens.getOrNull(i + 1)?.let { Num.parse(it) }
                        if (v == null || (v is Num.Lit && v.value < 0)) {
                            err(n, "'$valueWord' needs a number")
                            return Triple(null, null, false)
                        }
                        value = v
                        i += 2
                    }
                    "area" -> {
                        if (i + 4 >= tokens.size) {
                            err(n, "'area' needs x y width height")
                            return Triple(null, null, false)
                        }
                        val a = nums(tokens.subList(i + 1, i + 5), n) ?: return Triple(null, null, false)
                        area = a
                        i += 5
                    }
                    else -> {
                        err(n, "unexpected '${tokens[i]}' (expected '$valueWord' or 'area')")
                        return Triple(null, null, false)
                    }
                }
            }
            return Triple(value, area, true)
        }

        fun parseCondition(tokens: List<String>, n: Int): Condition? {
            if (tokens.isEmpty()) {
                err(n, "missing condition")
                return null
            }
            if (tokens[0].equals("not", ignoreCase = true)) {
                return parseCondition(tokens.drop(1), n)?.let { Condition.Not(it) }
            }
            if (tokens[0].equals("find", ignoreCase = true)) {
                if (tokens.size < 2) {
                    err(n, "usage: find <image> [sim N] [area x y w h]")
                    return null
                }
                val (sim, area, ok) = findOptions(tokens, 2, "sim", n)
                if (!ok) return null
                if (sim is Num.Lit && (sim.value < 1 || sim.value > 100)) {
                    err(n, "sim is a percentage from 1 to 100")
                    return null
                }
                return Condition.FindImage(unquote(tokens[1]), sim, area)
            }
            if (tokens[0].equals("findcolor", ignoreCase = true)) {
                if (tokens.size < 2 || !COLOR.matches(tokens[1])) {
                    err(n, "usage: findcolor #RRGGBB [tol N] [area x y w h]")
                    return null
                }
                val (tol, area, ok) = findOptions(tokens, 2, "tol", n)
                if (!ok) return null
                return Condition.FindColor(tokens[1].substring(1).toInt(16), tol, area)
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
                    err(n, "comparison values must be numbers, \$variables or (expressions)")
                    return null
                }
                return Condition.Compare(left, tokens[1], right)
            }
            err(
                n,
                "bad condition; use  \$a < 5  or  (\$a + 1) < 5  or  pixel x y #RRGGBB  or  " +
                    "find image.png  or  findcolor #RRGGBB  (optionally after 'not')"
            )
            return null
        }

        // ---------- variables ----------

        /** set / add / sub / mul / div / mod:  word name value   (set also accepts  set name = expression). */
        fun varCommand(parent: Block, t: List<String>, n: Int) {
            val word = t[0].lowercase()
            if (t.size < 3 || !Num.isName(t[1])) {
                err(n, "usage: $word name value")
                return
            }
            val value: Num? = when {
                t[2] == "=" -> {
                    if (word != "set" || t.size < 4) {
                        err(n, "usage: set name = expression")
                        return
                    }
                    ExprParser.parse(t.drop(3).joinToString(" "))
                }
                t.size == 3 -> Num.parse(t[2])
                else -> null
            }
            if (value == null) {
                err(n, "'${t.drop(2).joinToString(" ")}' is not a number, \$variable or (expression)")
                return
            }
            val c: Command = when (word) {
                "set" -> Command.SetVar(n, t[1], value)
                "add" -> Command.AddVar(n, t[1], value)
                else -> Command.ArithVar(n, t[1], ARITH.getValue(word), value)
            }
            emit(parent, c)
        }

        // ---------- normal lines ----------

        fun commandLine(parent: Block, t: List<String>, n: Int) {
            val word = t[0].lowercase()
            if (parent is MultiFrame && word !in MULTI_ALLOWED) {
                err(
                    n,
                    "inside 'multi' only gestures (tap, hold, swipe, arc, bezier, path, circle, rect, finger) are allowed"
                )
                return
            }
            when (word) {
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

                "circle" -> numArgs(t, 4, n, "circle cx cy radius ms")?.let {
                    if (positive(it[2], n, "radius") && positive(it[3], n)) {
                        emit(parent, Command.Circle(n, it[0], it[1], it[2], it[3]))
                    }
                }

                "rect" -> numArgs(t, 5, n, "rect x y width height ms")?.let {
                    if (positive(it[2], n, "width") && positive(it[3], n, "height") && positive(it[4], n)) {
                        emit(parent, Command.Rect(n, it[0], it[1], it[2], it[3], it[4]))
                    }
                }

                "pinch" -> {
                    if (t.size != 6 && t.size != 7) {
                        err(n, "usage: pinch cx cy radiusFrom radiusTo ms [angle]")
                        return
                    }
                    val v = nums(t.drop(1), n) ?: return
                    if (positive(v[2], n, "radius") && positive(v[3], n, "radius") && positive(v[4], n)) {
                        emit(parent, Command.Pinch(n, v[0], v[1], v[2], v[3], v[4], v.getOrNull(5)))
                    }
                }

                "rotate" -> numArgs(t, 6, n, "rotate cx cy radius fromDegrees toDegrees ms")?.let {
                    if (positive(it[2], n, "radius") && positive(it[5], n)) {
                        emit(parent, Command.Rotate(n, it[0], it[1], it[2], it[3], it[4], it[5]))
                    }
                }

                "write" -> {
                    if (t.size != 6) {
                        err(n, "usage: write \"text\" x y height ms")
                        return
                    }
                    val text = unquote(t[1])
                    if (text.isBlank()) {
                        err(n, "nothing to write")
                        return
                    }
                    val v = nums(t.drop(2), n) ?: return
                    if (positive(v[2], n, "height") && positive(v[3], n)) {
                        emit(parent, Command.Write(n, text, v[0], v[1], v[2], v[3]))
                    }
                }

                "finger" -> {
                    if (parent !is MultiFrame) {
                        err(n, "'finger' is only allowed inside 'multi'")
                        return
                    }
                    numArgs(t, 4, n, "finger x1 y1 x2 y2")?.let {
                        emit(parent, Command.FingerLine(n, it[0], it[1], it[2], it[3]))
                    }
                }

                "key" -> {
                    if (t.size != 2) {
                        err(n, "usage: key back|home|recents|enter|menu|power|volup|voldown|delete|tab|<code>")
                        return
                    }
                    val name = t[1].lowercase()
                    val code = Parser.KEYS[name] ?: name.toIntOrNull()
                    if (code == null || code <= 0) {
                        err(n, "unknown key '${t[1]}'")
                        return
                    }
                    emit(parent, Command.Key(n, code, name))
                }

                "text" -> {
                    if (t.size != 2) {
                        err(n, "usage: text \"what to type\"")
                        return
                    }
                    val s = unquote(t[1])
                    if (s.isEmpty()) {
                        err(n, "nothing to type")
                        return
                    }
                    emit(parent, Command.Type(n, s))
                }

                "read" -> {
                    if (t.size != 6 || !Num.isName(t[1])) {
                        err(n, "usage: read name x y width height")
                        return
                    }
                    val v = nums(t.drop(2), n) ?: return
                    if (positive(v[2], n, "width") && positive(v[3], n, "height")) {
                        emit(parent, Command.ReadNum(n, t[1], v[0], v[1], v[2], v[3]))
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

                "set", "add", "sub", "mul", "div", "mod" -> varCommand(parent, t, n)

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
                    if (word == "if") stack.add(IfFrame(n, cond)) else stack.add(WhileFrame(n, cond))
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

                "break", "continue" -> {
                    if (t.size != 1) {
                        err(n, "'$word' takes no values")
                        return
                    }
                    if (!inLoop()) {
                        err(n, "'$word' can only be used inside repeat or while")
                        return
                    }
                    emit(parent, if (word == "break") Command.Break(n) else Command.Continue(n))
                }

                "stop" ->
                    if (t.size == 1) emit(parent, Command.Stop(n)) else err(n, "'stop' takes no values")

                "def" -> {
                    if (stack.size != 1) {
                        err(n, "'def' is only allowed at the top level")
                        return
                    }
                    val names = t.drop(1)
                    if (names.isEmpty() || names.any { !Num.isName(it) }) {
                        err(n, "usage: def name [param ...]   (names use letters, digits and _)")
                        return
                    }
                    if (names.distinct().size != names.size) {
                        err(n, "a name is used twice in 'def'")
                        return
                    }
                    stack.add(DefFrame(n, names[0], names.drop(1)))
                }

                "call" -> {
                    if (t.size < 2 || !Num.isName(t[1])) {
                        err(n, "usage: call name [value ...]")
                        return
                    }
                    val args = nums(t.drop(2), n) ?: return
                    emit(parent, Command.Call(n, t[1], args))
                }

                "include" -> {
                    if (stack.size != 1) {
                        err(n, "'include' is only allowed at the top level")
                        return
                    }
                    val name = t.drop(1).joinToString(" ") { unquote(it) }.removeSuffix(".acs").trim()
                    if (name.isEmpty()) {
                        err(n, "usage: include scriptname")
                        return
                    }
                    emit(parent, Command.Include(n, name))
                }

                "trace" -> {
                    val v = listOf(2, 4, 5, 7, 8, 9).map { t.getOrNull(it)?.toIntOrNull() }
                    if ((t.size != 10 && !(t.size == 12 && t[10] == "phase")) || t[1] != "speed" || t[3] != "panel" || t[6] != "screen" ||
                        v.any { it == null }
                    ) {
                        err(n, "usage: trace speed N panel maxX maxY screen width height rotation")
                        return
                    }
                    val a = v.map { it!! }
                    if (a[0] !in 1..1000) err(n, "speed must be from 1 to 1000")
                    if (a[1] <= 0 || a[2] <= 0 || a[3] <= 1 || a[4] <= 1 || a[5] !in 0..3) {
                        err(n, "invalid panel or screen size")
                    }
                    stack.add(TraceFrame(n, a[0], a[1], a[2], a[3], a[4], a[5]).also { it.phaseUs = t.getOrNull(11)?.toLongOrNull() ?: -1 })
                }

                "path" -> numArgs(t, 1, n, "path ms")?.let {
                    if (positive(it[0], n)) stack.add(PathFrame(n, it[0]))
                }

                "multi" -> {
                    if (t.size > 2) {
                        err(n, "usage: multi [ms]")
                        return
                    }
                    val ms: Num? = if (t.size == 2) Num.parse(t[1]) else null
                    if (t.size == 2 && ms == null) {
                        err(n, "'${t[1]}' is not a number, \$variable or (expression)")
                        return
                    }
                    if (ms != null && !positive(ms, n)) return
                    stack.add(MultiFrame(n, ms))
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
                        is DefFrame ->
                            if (parent.body.isEmpty()) err(parent.line, "def block is empty")
                            else emit(outer, Command.Def(parent.line, parent.name, parent.params, parent.body))
                        is MultiFrame ->
                            if (parent.body.isEmpty()) {
                                err(parent.line, "multi block is empty")
                            } else if (parent.ms == null && parent.body.any { it is Command.FingerLine }) {
                                err(parent.line, "'finger' needs a duration: multi <ms>")
                            } else {
                                emit(outer, Command.Multi(parent.line, parent.ms, parent.body))
                            }
                        else -> {}
                    }
                }

                else -> err(n, "unknown command '${t[0]}'")
            }
        }

        // ---------- inside "trace ... end" ----------

        fun traceLine(f: TraceFrame, t: List<String>, n: Int) {
            if (t[0].lowercase() == "end") {
                pop()
                if (f.events.isEmpty()) err(f.line, "trace is empty")
                else if (f.down != 0) err(f.line, "trace ends with a finger still down")
                else emit(
                    stack.last() as Block,
                    Command.Replay(f.line, f.speed, Trace(f.maxX, f.maxY, f.width, f.height, f.rotation, f.events, f.phaseUs))
                )
                return
            }
            if (f.events.size >= Trace.MAX_EVENTS) {
                if (!f.full) err(n, "a trace can hold at most ${Trace.MAX_EVENTS} events")
                f.full = true
                return
            }
            val time = t[0].toLongOrNull()
            if (time == null || time < (f.events.lastOrNull()?.tUs ?: 0L) || time > 86_400_000_000L) {
                err(n, "bad trace time (microseconds, never going back)")
                return
            }
            if (t.size == 3 && t[1] == "R") {
                val r = t[2].toIntOrNull()
                if (r == null || r !in 0..3) err(n, "rotation is 0 to 3")
                else f.events.add(TraceEvent(time, 0, 'R', r, 0))
                return
            }
            val finger = t.getOrNull(1)?.toIntOrNull()
            val kind = t.getOrNull(2)?.singleOrNull()
            val x = t.getOrNull(3)?.toIntOrNull()
            val y = t.getOrNull(4)?.toIntOrNull()
            if (t.size != 5 || finger == null || finger !in 0..31 || kind == null || kind !in "DMU" ||
                x == null || x !in 0..f.maxX || y == null || y !in 0..f.maxY
            ) {
                err(n, "a trace line must be: time finger D|M|U x y")
                return
            }
            val bit = 1 shl finger
            if ((kind == 'D') == (f.down and bit != 0)) {
                err(n, "finger $finger: '$kind' is out of order")
                return
            }
            if (kind == 'D') f.down = f.down or bit
            if (kind == 'U') f.down = f.down and bit.inv()
            f.events.add(TraceEvent(time, finger, kind, x, y))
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
            val v = nums(t, n) ?: return
            f.points.add(NumPoint(v[0], v[1]))
        }
    }
}
