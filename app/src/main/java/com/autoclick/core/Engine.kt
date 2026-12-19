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

/** Thrown by the 'stop' command to end the script normally. */
private class StopSignal : Exception()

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
    fun onError(line: Int, message: String) {}

    /** completed == false means the user stopped it or an error occurred. */
    fun onFinished(completed: Boolean) {}
}

class Engine(
    private val injector: TouchInjector,
    private val listener: EngineListener,
    private val pixels: PixelReader? = null,
    private val random: Random = Random.Default
) {
    @Volatile private var job: Job? = null
    @Volatile private var jitterPx = 0
    private val vars = HashMap<String, Int>()

    val isRunning: Boolean get() = job?.isActive == true

    fun start(scope: CoroutineScope, commands: List<Command>) {
        if (isRunning) return
        jitterPx = 0
        vars.clear()
        job = scope.launch(Dispatchers.Default) {
            var completed = false
            listener.onStarted()
            try {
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

    private suspend fun runAll(commands: List<Command>) {
        for (c in commands) {
            currentCoroutineContext().ensureActive()
            listener.onLine(c.line, c)
            try {
                exec(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: StopSignal) {
                throw e
            } catch (e: ScriptException) {
                throw e
            } catch (e: Exception) {
                throw ScriptException(c.line, e.message ?: e.toString())
            }
        }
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
                val pts = c.points.map { it.shift(dx, dy) }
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

            is Command.Multi -> {
                val (dx, dy) = offset()
                val ms = dur(c.durationMs, c.line)
                injector.multi(ms, c.fingers.map { Finger(it.from.shift(dx, dy), it.to.shift(dx, dy)) })
            }

            is Command.Wait -> {
                val lo = r(c.min, c.line).toLong()
                val hi = r(c.max, c.line).toLong()
                if (lo < 0 || hi < lo) throw ScriptException(c.line, "invalid wait time")
                delay(if (hi > lo) random.nextLong(lo, hi + 1) else lo)
            }

            is Command.Jitter -> jitterPx = r(c.px, c.line).coerceAtLeast(0)

            is Command.SetVar -> setVar(c.name, r(c.value, c.line))

            is Command.AddVar -> {
                val current = vars[c.name]
                    ?: throw ScriptException(c.line, "variable '${c.name}' is not set")
                setVar(c.name, current + r(c.delta, c.line))
            }

            is Command.RandomVar -> {
                val lo = r(c.min, c.line)
                val hi = r(c.max, c.line)
                if (hi < lo) throw ScriptException(c.line, "random: max must be >= min")
                setVar(c.name, random.nextInt(lo, hi + 1))
            }

            is Command.Repeat -> {
                val forever = c.count is Num.Lit && c.count.value == -1
                val count = if (forever) -1 else r(c.count, c.line).coerceAtLeast(0)
                var i = 0
                while (forever || i < count) {
                    i++
                    listener.onLoopIteration(c.line, i, count)
                    runAll(c.body)
                }
            }

            is Command.While -> {
                var i = 0
                while (eval(c.cond, c.line)) {
                    i++
                    listener.onLoopIteration(c.line, i, -1)
                    runAll(c.body)
                    delay(1) // never spin the CPU, and keeps the loop cancellable
                }
            }

            is Command.If -> runAll(if (eval(c.cond, c.line)) c.thenBody else c.elseBody)

            is Command.Stop -> throw StopSignal()
        }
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
            val reader = pixels
                ?: throw ScriptException(line, "pixel conditions need root screen capture")
            val actual = reader.colorAt(r(cond.x, line), r(cond.y, line))
            closeEnough(actual, cond.rgb, cond.tolerance)
        }
    }

    private fun closeEnough(a: Int, b: Int, tol: Int): Boolean =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= tol &&
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= tol &&
            abs((a and 0xFF) - (b and 0xFF)) <= tol

    private fun setVar(name: String, value: Int) {
        vars[name] = value
        listener.onVariable(name, value)
    }

    /** Resolves a literal or $variable. */
    private fun r(n: Num, line: Int): Int = when (n) {
        is Num.Lit -> n.value
        is Num.Var -> vars[n.name] ?: throw ScriptException(line, "variable '${n.name}' is not set")
    }

    private fun dur(n: Num, line: Int): Int {
        val v = r(n, line)
        if (v <= 0) throw ScriptException(line, "duration must be greater than 0")
        return v
    }

    private fun steps(durationMs: Int) = Curves.steps(durationMs, injector.minStepMs)

    private fun pt(x: Int, y: Int, dx: Int, dy: Int) = Point((x + dx).toFloat(), (y + dy).toFloat())

    private fun offset(): Pair<Int, Int> =
        if (jitterPx <= 0) 0 to 0
        else random.nextInt(-jitterPx, jitterPx + 1) to random.nextInt(-jitterPx, jitterPx + 1)
}
