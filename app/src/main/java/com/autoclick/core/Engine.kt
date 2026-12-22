package com.autoclick.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.random.Random

class ScriptException(val line: Int, message: String) : Exception(message)

/** Used for stop / break / continue: cheap exceptions that unwind to the right place. */
private open class ControlSignal : Exception() {
    override fun fillInStackTrace(): Throwable = this
}

private class StopSignal : ControlSignal()
private class BreakSignal : ControlSignal()
private class ContinueSignal : ControlSignal()

/**
 * This is what makes the app interactive instead of a silent terminal:
 * the UI implements these callbacks to highlight the running line/block,
 * show loop counters, variable values, a live log, and errors.
 * All callbacks run on a background thread, so post to the main thread in the UI.
 */
interface EngineListener {
    fun onStarted() {}
    fun onLine(line: Int, command: Command) {}

    /** total == -1 means 'repeat forever' or 'while'. */
    fun onLoopIteration(line: Int, iteration: Int, total: Int) {}
    fun onVariable(name: String, value: Int) {}
    fun onInfo(line: Int, message: String) {}
    fun onError(line: Int, message: String) {}

    /** completed == false means the user stopped it or an error occurred. */
    fun onFinished(completed: Boolean) {}
}

/**
 * [resolver] finds the text of another script by name (for 'include'). [finder] and
 * [textReader] power find / findcolor / read. [dry] switches to simulation: nothing is
 * touched, waits only move a virtual clock and the injector is expected to record.
 *
 * Variables: everything is global except the parameters of a function, which live in the
 * function call. Inside a function, 'set x' changes the parameter x if there is one,
 * otherwise the global x.
 */
class Engine(
    private val injector: TouchInjector,
    private val listener: EngineListener,
    private val pixels: PixelReader? = null,
    private val resolver: ((String) -> String?)? = null,
    private val finder: ImageFinder? = null,
    private val textReader: TextReader? = null,
    private val dry: DryClock? = null,
    private val random: Random = Random.Default,
    private val trace: RunTrace? = null
) {
    private var currentLine = 0
    @Volatile private var job: Job? = null
    @Volatile private var jitterPx = 0

    private val globals = HashMap<String, Int>()
    private val frames = ArrayList<HashMap<String, Int>>()
    private val functions = HashMap<String, Command.Def>()
    private val origins = HashMap<String, String>() // function name -> script it came from (includes)
    private var silent = 0 // > 0 while running code from another script (no line highlighting)

    val isRunning: Boolean get() = job?.isActive == true

    fun start(scope: CoroutineScope, commands: List<Command>) {
        if (isRunning) return
        jitterPx = 0
        globals.clear()
        frames.clear()
        functions.clear()
        origins.clear()
        silent = 0
        job = scope.launch(Dispatchers.Default) {
            var completed = false
            listener.onStarted()
            try {
                registerFunctions(commands)
                runAll(commands)
                completed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: StopSignal) {
                completed = true
            } catch (e: ScriptException) {
                listener.onError(e.line, e.message ?: "error")
            } catch (e: Exception) {
                listener.onError(0, e.message ?: e.toString())
            } finally {
                listener.onFinished(completed)
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    // ------------------------------------------------------------------
    // functions and includes
    // ------------------------------------------------------------------

    private fun registerFunctions(commands: List<Command>) {
        for (c in commands) {
            if (c is Command.Def) {
                if (functions.containsKey(c.name)) {
                    throw ScriptException(c.line, "function '${c.name}' is defined twice")
                }
                functions[c.name] = c
            }
        }
        val visited = HashSet<String>()
        for (c in commands) {
            if (c is Command.Include) loadInclude(c.name, c.line, visited)
        }
    }

    /** Takes the function definitions (and their own includes) of another script. */
    private fun loadInclude(name: String, line: Int, visited: MutableSet<String>) {
        if (!visited.add(name)) return // already loaded; also stops include cycles
        val text = resolver?.invoke(name)
            ?: throw ScriptException(line, "include: script '$name' was not found")
        val parsed = Parser.parse(text)
        if (!parsed.ok) {
            val e = parsed.errors.first()
            throw ScriptException(line, "include '$name': line ${e.line}: ${e.message}")
        }
        for (c in parsed.commands) {
            if (c is Command.Def && !functions.containsKey(c.name)) {
                functions[c.name] = c
                origins[c.name] = name
            }
        }
        for (c in parsed.commands) {
            if (c is Command.Include) loadInclude(c.name, line, visited)
        }
    }

    // ------------------------------------------------------------------
    // running
    // ------------------------------------------------------------------

    private suspend fun runAll(commands: List<Command>) {
        for (c in commands) {
            currentCoroutineContext().ensureActive()
            val d = dry
            if (d != null && d.exceeded()) {
                d.truncated = true
                throw StopSignal()
            }
            currentLine = c.line
            if (silent == 0) listener.onLine(c.line, c)
            try {
                exec(c)
                // the screen may have changed: a cached screenshot must not be reused
                if (changesScreen(c)) pixels?.invalidate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ControlSignal) {
                throw e
            } catch (e: ScriptException) {
                throw e
            } catch (e: Exception) {
                throw ScriptException(c.line, e.message ?: e.toString())
            }
        }
    }

    private fun changesScreen(c: Command) = when (c) {
        is Command.Tap, is Command.Hold, is Command.Swipe, is Command.Path, is Command.Arc,
        is Command.Bezier, is Command.Circle, is Command.Rect, is Command.Pinch, is Command.Rotate,
        is Command.Write, is Command.Multi, is Command.Key, is Command.Type, is Command.Replay -> true
        else -> false
    }

    private suspend fun exec(c: Command) {
        when (c) {
            is Command.Tap -> {
                val (dx, dy) = offset()
                val x = r(c.x, c.line) + dx
                val y = r(c.y, c.line) + dy
                val ms = c.durationMs
                if (ms == null) injector.tap(x, y) else injector.hold(x, y, dur(ms, c.line))
            }

            is Command.Hold -> {
                val (dx, dy) = offset()
                injector.hold(r(c.x, c.line) + dx, r(c.y, c.line) + dy, dur(c.durationMs, c.line))
            }

            is Command.Swipe -> {
                val (dx, dy) = offset()
                injector.swipe(
                    r(c.x1, c.line) + dx, r(c.y1, c.line) + dy,
                    r(c.x2, c.line) + dx, r(c.y2, c.line) + dy,
                    dur(c.durationMs, c.line)
                )
            }

            is Command.Path -> {
                // One random offset per gesture: shapes stay intact, positions vary slightly.
                val (dx, dy) = offset()
                val ms = dur(c.durationMs, c.line)
                val pts = c.points.map {
                    Point((r(it.x, c.line) + dx).toFloat(), (r(it.y, c.line) + dy).toFloat())
                }
                injector.stroke(Curves.spline(pts, steps(ms)), ms)
            }

            is Command.Arc -> {
                val (dx, dy) = offset()
                val ms = dur(c.durationMs, c.line)
                val a = pt(r(c.x1, c.line), r(c.y1, c.line), dx, dy)
                val b = pt(r(c.x2, c.line), r(c.y2, c.line), dx, dy)
                val ctrl = Curves.arcControl(a, b, r(c.bend, c.line))
                injector.stroke(Curves.quadratic(a, ctrl, b, steps(ms)), ms)
            }

            is Command.Bezier -> {
                val (dx, dy) = offset()
                val ms = dur(c.durationMs, c.line)
                val a = pt(r(c.x1, c.line), r(c.y1, c.line), dx, dy)
                val ctrl = pt(r(c.cx, c.line), r(c.cy, c.line), dx, dy)
                val b = pt(r(c.x2, c.line), r(c.y2, c.line), dx, dy)
                injector.stroke(Curves.quadratic(a, ctrl, b, steps(ms)), ms)
            }

            is Command.Circle -> {
                val (dx, dy) = offset()
                val s = planned(c, dx, dy, c.line).first()
                injector.stroke(s.points, s.durationMs)
            }

            is Command.Rect -> {
                val (dx, dy) = offset()
                val s = planned(c, dx, dy, c.line).first()
                injector.stroke(s.points, s.durationMs)
            }

            is Command.Pinch -> {
                val (dx, dy) = offset()
                injector.multiStrokes(planned(c, dx, dy, c.line))
            }

            is Command.Rotate -> {
                val (dx, dy) = offset()
                injector.multiStrokes(planned(c, dx, dy, c.line))
            }

            is Command.Write -> {
                val (dx, dy) = offset()
                // the letters are drawn one stroke after the other
                var previousEnd = 0
                for (s in planned(c, dx, dy, c.line)) {
                    currentCoroutineContext().ensureActive()
                    // the same pause between strokes that the preview shows
                    val gap = (s.startMs - previousEnd).coerceAtLeast(0)
                    if (dry != null) dry.nowMs += gap else delay(gap.toLong())
                    previousEnd = s.startMs + s.durationMs
                    injector.stroke(s.points, s.durationMs)
                }
            }

            is Command.Replay -> listener.onInfo(c.line, injector.playTrace(c.trace, c.speed))

            is Command.Multi -> {
                val (dx, dy) = offset()
                val multiMs = c.durationMs?.let { dur(it, c.line) }
                val strokes = c.body.map { child ->
                    val planned = try {
                        StrokePlanner.plan(child, multiMs, { steps(it) }, dx, dy) { n -> r(n, child.line) }
                    } catch (e: IllegalArgumentException) {
                        throw ScriptException(child.line, e.message ?: "invalid gesture")
                    }
                    planned ?: throw ScriptException(child.line, "only gestures can be used inside 'multi'")
                }
                injector.multiStrokes(strokes)
            }

            is Command.FingerLine ->
                throw ScriptException(c.line, "'finger' is only allowed inside 'multi'")

            is Command.Key -> injector.key(c.code)

            is Command.Type -> injector.typeText(interpolate(c.text))

            is Command.ReadNum -> {
                val value = if (dry != null) {
                    0
                } else {
                    val reader = textReader
                        ?: throw ScriptException(c.line, "reading text needs OCR (not available)")
                    reader.readNumber(
                        r(c.x, c.line), r(c.y, c.line), r(c.w, c.line), r(c.h, c.line)
                    ) ?: -1
                }
                assign(c.name, value)
            }

            is Command.Wait -> {
                val lo = r(c.min, c.line).toLong()
                val hi = r(c.max, c.line).toLong()
                if (lo < 0 || hi < lo) throw ScriptException(c.line, "invalid wait time")
                val ms = if (hi > lo) random.nextLong(lo, hi + 1) else lo
                if (dry != null) {
                    dry.nowMs += ms
                } else if (trace == null) {
                    delay(ms)
                } else {
                    val start = System.nanoTime()
                    delay(ms)
                    val actual = (System.nanoTime() - start) / 1_000_000.0
                    val line = c.line
                    trace.detail(line, Detail { "wait requested $ms ms, actual ${"%.1f".format(actual)} ms" })
                }
            }

            is Command.Jitter -> jitterPx = r(c.px, c.line).coerceAtLeast(0)

            is Command.SetVar -> assign(c.name, r(c.value, c.line))

            is Command.AddVar -> {
                val current = lookup(c.name)
                    ?: throw ScriptException(c.line, "variable '${c.name}' is not set")
                assign(c.name, arith('+', current, r(c.delta, c.line), c.line))
            }

            is Command.ArithVar -> {
                val current = lookup(c.name)
                    ?: throw ScriptException(c.line, "variable '${c.name}' is not set")
                assign(c.name, arith(c.op, current, r(c.value, c.line), c.line))
            }

            is Command.RandomVar -> {
                val lo = r(c.min, c.line)
                val hi = r(c.max, c.line)
                if (hi < lo) throw ScriptException(c.line, "random: max must be >= min")
                assign(c.name, random.nextInt(lo, hi + 1))
            }

            is Command.Repeat -> {
                val forever = c.count is Num.Lit && c.count.value == -1
                val count = if (forever) -1 else r(c.count, c.line).coerceAtLeast(0)
                var i = 0
                while (forever || i < count) {
                    i++
                    listener.onLoopIteration(c.line, i, count)
                    try {
                        runAll(c.body)
                    } catch (e: BreakSignal) {
                        break
                    } catch (e: ContinueSignal) {
                        // go on with the next iteration
                    }
                    if (dry == null) delay(1) // never spin the CPU, and keeps the loop cancellable
                }
            }

            is Command.While -> {
                var i = 0
                while (test(c.cond, c.line)) {
                    i++
                    listener.onLoopIteration(c.line, i, -1)
                    try {
                        runAll(c.body)
                    } catch (e: BreakSignal) {
                        break
                    } catch (e: ContinueSignal) {
                        // go on with the next iteration
                    }
                    if (dry == null) delay(1) // never spin the CPU, and keeps the loop cancellable
                }
            }

            is Command.If -> runAll(if (test(c.cond, c.line)) c.thenBody else c.elseBody)

            is Command.Break -> throw BreakSignal()

            is Command.Continue -> throw ContinueSignal()

            is Command.Stop -> throw StopSignal()

            is Command.Def -> {} // registered before the script starts

            is Command.Include -> {} // loaded before the script starts

            is Command.Call -> {
                val f = functions[c.name]
                    ?: throw ScriptException(c.line, "function '${c.name}' is not defined")
                if (f.params.size != c.args.size) {
                    throw ScriptException(
                        c.line, "'${f.name}' takes ${f.params.size} values but got ${c.args.size}"
                    )
                }
                if (frames.size >= MAX_CALL_DEPTH) {
                    throw ScriptException(c.line, "calls are nested too deeply (endless recursion?)")
                }
                val values = c.args.map { r(it, c.line) } // evaluated in the caller's scope
                val depth = frames.size // read now: the text is built later on another thread
                trace?.detail(c.line, Detail { "call ${f.name} $values depth $depth" })
                val frame = HashMap<String, Int>()
                f.params.forEachIndexed { i, p -> frame[p] = values[i] }
                val origin = origins[f.name]
                frames.add(frame)
                if (origin != null) silent++
                try {
                    runAll(f.body)
                } catch (e: ScriptException) {
                    if (origin != null) {
                        throw ScriptException(
                            c.line, "in '${f.name}' (from '$origin', line ${e.line}): ${e.message}"
                        )
                    }
                    throw e
                } finally {
                    if (origin != null) silent--
                    frames.removeAt(frames.lastIndex)
                }
            }
        }
    }

    private suspend fun test(cond: Condition, line: Int): Boolean {
        if (trace == null) return eval(cond, line)
        val start = System.nanoTime()
        val result = eval(cond, line)
        val ms = (System.nanoTime() - start) / 1_000_000.0
        val values = if (cond is Condition.Compare) " [${r(cond.left, line)} ${cond.op} ${r(cond.right, line)}]" else ""
        val at = if (result && (cond is Condition.FindImage || cond is Condition.FindColor)) {
            " at (${lookup("found_x")}, ${lookup("found_y")})"
        } else ""
        trace.detail(line, Detail { "if ${BlockCodec.condText(cond)}$values -> $result$at (${"%.1f".format(ms)} ms)" })
        return result
    }

    private suspend fun eval(cond: Condition, line: Int): Boolean = when (cond) {
        is Condition.Not -> !eval(cond.inner, line)

        is Condition.Compare -> {
            val a = r(cond.left, line)
            val b = r(cond.right, line)
            when (cond.op) {
                "==" -> a == b
                "!=" -> a != b
                "<" -> a < b
                ">" -> a > b
                "<=" -> a <= b
                ">=" -> a >= b
                else -> throw ScriptException(line, "unknown operator '${cond.op}'")
            }
        }

        is Condition.Pixel -> {
            if (dry != null) {
                dry.pixelResult
            } else {
                val reader = pixels
                    ?: throw ScriptException(line, "pixel conditions need root screen capture")
                val actual = reader.colorAt(r(cond.x, line), r(cond.y, line))
                TemplateMatcher.close(actual, cond.rgb, cond.tolerance)
            }
        }

        is Condition.FindImage -> {
            if (dry != null) {
                dryFound(cond.area, line)
                dry.pixelResult
            } else {
                val f = finder ?: throw ScriptException(line, "finding images needs root screen capture")
                val sim = cond.sim?.let { r(it, line) } ?: 90
                val hit = try {
                    f.findImage(cond.name, sim, areaOf(cond.area, line))
                } catch (e: IllegalArgumentException) {
                    throw ScriptException(line, e.message ?: "image search failed")
                }
                found(hit)
            }
        }

        is Condition.FindColor -> {
            if (dry != null) {
                dryFound(cond.area, line)
                dry.pixelResult
            } else {
                val f = finder ?: throw ScriptException(line, "finding colors needs root screen capture")
                val tol = cond.tol?.let { r(it, line) } ?: 10
                found(f.findColor(cond.rgb, tol, areaOf(cond.area, line)))
            }
        }
    }

    private fun areaOf(area: List<Num>?, line: Int): IntArray? =
        area?.let { a -> IntArray(4) { i -> r(a[i], line) } }

    /** Stores the match position for later commands; true if something was found. */
    private fun found(hit: Pair<Int, Int>?): Boolean {
        if (hit == null) return false
        assign("found_x", hit.first)
        assign("found_y", hit.second)
        return true
    }

    private fun dryFound(area: List<Num>?, line: Int) {
        val a = areaOf(area, line)
        assign("found_x", if (a != null) a[0] + a[2] / 2 else 540)
        assign("found_y", if (a != null) a[1] + a[3] / 2 else 1200)
    }

    // ------------------------------------------------------------------
    // variables and numbers
    // ------------------------------------------------------------------

    private fun lookup(name: String): Int? = frames.lastOrNull()?.get(name) ?: globals[name]

    private fun assign(name: String, value: Int) {
        if (trace != null) {
            val old = lookup(name)
            trace.detail(currentLine, Detail { "$name: ${old ?: "unset"} -> $value" })
        }
        val frame = frames.lastOrNull()
        if (frame != null && frame.containsKey(name)) {
            frame[name] = value // a parameter of the running function
        } else {
            globals[name] = value
            listener.onVariable(name, value)
        }
    }

    private fun arith(op: Char, a: Int, b: Int, line: Int): Int = when (op) {
        '+' -> a + b
        '-' -> a - b
        '*' -> a * b
        '/' -> if (b == 0) throw ScriptException(line, "division by zero") else a / b
        '%' -> if (b == 0) throw ScriptException(line, "division by zero") else a % b
        else -> throw ScriptException(line, "unknown operator '$op'")
    }

    /** Resolves a literal, $variable or expression. */
    private fun r(n: Num, line: Int): Int = when (n) {
        is Num.Lit -> n.value
        is Num.Var -> lookup(n.name) ?: throw ScriptException(line, "variable '${n.name}' is not set")
        is Num.Bin -> arith(n.op, r(n.left, line), r(n.right, line), line)
    }

    private fun dur(n: Num, line: Int): Int {
        val v = r(n, line)
        if (v <= 0) throw ScriptException(line, "duration must be greater than 0")
        return v
    }

    /** $name inside typed text becomes the value of that variable (unknown names stay as they are). */
    private fun interpolate(text: String): String =
        INTERPOLATION.replace(text) { m -> lookup(m.groupValues[1])?.toString() ?: m.value }

    private fun planned(c: Command, dx: Int, dy: Int, line: Int): List<TimedStroke> {
        val result = try {
            StrokePlanner.planAll(c, null, { steps(it) }, dx, dy) { n -> r(n, line) }
        } catch (e: IllegalArgumentException) {
            throw ScriptException(line, e.message ?: "invalid gesture")
        }
        return result ?: throw ScriptException(line, "not a gesture")
    }

    private fun steps(durationMs: Int) = Curves.steps(durationMs, injector.minStepMs)

    private fun pt(x: Int, y: Int, dx: Int, dy: Int) = Point((x + dx).toFloat(), (y + dy).toFloat())

    private fun offset(): Pair<Int, Int> =
        if (jitterPx <= 0) 0 to 0
        else random.nextInt(-jitterPx, jitterPx + 1) to random.nextInt(-jitterPx, jitterPx + 1)

    private companion object {
        const val MAX_CALL_DEPTH = 100
        val INTERPOLATION = Regex("\\$([A-Za-z_][A-Za-z0-9_]*)")
    }
}
