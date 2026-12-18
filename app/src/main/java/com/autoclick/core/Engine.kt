package com.autoclick.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.random.Random

class ScriptException(val line: Int, message: String) : Exception(message)

/**
 * This is what makes the app interactive instead of a silent terminal:
 * the UI implements these callbacks to highlight the running line,
 * show loop counters, a live log, and errors with their line number.
 * All callbacks run on a background thread, so post to the main thread in the UI.
 */
interface EngineListener {
    fun onStarted() {}
    fun onLine(line: Int, command: Command) {}
    /** total == -1 means 'repeat forever'. */
    fun onLoopIteration(line: Int, iteration: Int, total: Int) {}
    fun onError(line: Int, message: String) {}
    /** completed == false means the user stopped it or an error occurred. */
    fun onFinished(completed: Boolean) {}
}

class Engine(
    private val injector: TouchInjector,
    private val listener: EngineListener,
    private val random: Random = Random.Default
) {
    @Volatile private var job: Job? = null
    @Volatile private var jitterPx = 0

    val isRunning: Boolean get() = job?.isActive == true

    fun start(scope: CoroutineScope, commands: List<Command>) {
        if (isRunning) return
        jitterPx = 0
        job = scope.launch(Dispatchers.Default) {
            var completed = false
            listener.onStarted()
            try {
                runAll(commands)
                completed = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScriptException) {
                listener.onError(e.line, e.message ?: "error")
            } catch (e: Exception) {
                listener.onError(0, e.message ?: e.toString())
            } finally {
                listener.onFinished(completed)
            }
        }
    }

    fun stop() { job?.cancel() }

    private suspend fun runAll(commands: List<Command>) {
        for (c in commands) {
            currentCoroutineContext().ensureActive()
            listener.onLine(c.line, c)
            try {
                exec(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScriptException) {
                throw e
            } catch (e: Exception) {
                throw ScriptException(c.line, e.message ?: e.toString())
            }
        }
    }

    private suspend fun exec(c: Command) {
        // One random offset per gesture: shapes stay intact, positions vary slightly.
        val (dx, dy) = offset()
        when (c) {
            is Command.Tap -> injector.tap(c.x + dx, c.y + dy)

            is Command.Hold -> injector.hold(c.x + dx, c.y + dy, c.durationMs)

            is Command.Swipe ->
                injector.swipe(c.x1 + dx, c.y1 + dy, c.x2 + dx, c.y2 + dy, c.durationMs)

            is Command.Path -> {
                val pts = c.points.map { it.shift(dx, dy) }
                injector.stroke(Curves.spline(pts, steps(c.durationMs)), c.durationMs)
            }

            is Command.Arc -> {
                val a = pt(c.x1, c.y1, dx, dy)
                val b = pt(c.x2, c.y2, dx, dy)
                val ctrl = Curves.arcControl(a, b, c.bend)
                injector.stroke(Curves.quadratic(a, ctrl, b, steps(c.durationMs)), c.durationMs)
            }

            is Command.Bezier -> {
                val a = pt(c.x1, c.y1, dx, dy)
                val ctrl = pt(c.cx, c.cy, dx, dy)
                val b = pt(c.x2, c.y2, dx, dy)
                injector.stroke(Curves.quadratic(a, ctrl, b, steps(c.durationMs)), c.durationMs)
            }

            is Command.Multi ->
                injector.multi(
                    c.durationMs,
                    c.fingers.map { Finger(it.from.shift(dx, dy), it.to.shift(dx, dy)) }
                )

            is Command.Wait -> {
                val ms = if (c.maxMs > c.minMs) random.nextLong(c.minMs, c.maxMs + 1) else c.minMs
                delay(ms)
            }

            is Command.Jitter -> jitterPx = c.px

            is Command.Repeat -> {
                var i = 0
                while (c.count < 0 || i < c.count) {
                    i++
                    listener.onLoopIteration(c.line, i, c.count)
                    runAll(c.body)
                }
            }
        }
    }

    private fun steps(durationMs: Int) = Curves.steps(durationMs, injector.minStepMs)

    private fun pt(x: Int, y: Int, dx: Int, dy: Int) = Point((x + dx).toFloat(), (y + dy).toFloat())

    private fun offset(): Pair<Int, Int> =
        if (jitterPx <= 0) 0 to 0
        else random.nextInt(-jitterPx, jitterPx + 1) to random.nextInt(-jitterPx, jitterPx + 1)
}
