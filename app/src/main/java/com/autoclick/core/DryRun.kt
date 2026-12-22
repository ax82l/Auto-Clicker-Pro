package com.autoclick.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel

/** Something the simulated script did with the fingers, and when (virtual time). */
class DryEvent(val startMs: Long, val strokes: List<TimedStroke>) {
    val endMs: Long get() = startMs + (strokes.maxOfOrNull { it.startMs + it.durationMs } ?: 0)
}

/**
 * Virtual clock of a simulated run: waits only move [nowMs], gestures are recorded in
 * [events]. The run is cut off when it gets too long, so endless scripts still preview.
 */
class DryClock(val pixelResult: Boolean) {
    var nowMs = 0L
    var truncated = false
    val events = ArrayList<DryEvent>()
    private var steps = 0L

    fun exceeded(): Boolean {
        steps++
        return steps > MAX_STEPS || nowMs > MAX_MS || events.size > MAX_EVENTS
    }

    companion object {
        const val MAX_STEPS = 200_000L
        const val MAX_MS = 120_000L
        const val MAX_EVENTS = 1_500
    }
}

/** Touch "injector" that only writes down what the script would do. */
class RecordingInjector(private val clock: DryClock) : TouchInjector {
    override val minStepMs: Int = 16

    private fun record(strokes: List<TimedStroke>) {
        val event = DryEvent(clock.nowMs, strokes)
        clock.events.add(event)
        clock.nowMs = event.endMs
    }

    override suspend fun tap(x: Int, y: Int) =
        record(listOf(TimedStroke(listOf(Point(x.toFloat(), y.toFloat())), StrokePlanner.DEFAULT_TAP_MS)))

    override suspend fun hold(x: Int, y: Int, durationMs: Int) =
        record(listOf(TimedStroke(listOf(Point(x.toFloat(), y.toFloat())), durationMs)))

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
        record(
            listOf(
                TimedStroke(
                    Curves.line(Point(x1.toFloat(), y1.toFloat()), Point(x2.toFloat(), y2.toFloat()), 60),
                    durationMs
                )
            )
        )

    override suspend fun stroke(points: List<Point>, durationMs: Int) =
        record(listOf(TimedStroke(points, durationMs)))

    override suspend fun multiStrokes(strokes: List<TimedStroke>) = record(strokes)

    override suspend fun playTrace(trace: Trace, speed: Int): String {
        val start = clock.nowMs
        record(trace.strokes(speed))
        clock.nowMs = start + trace.durationUs * 100 / speed / 1000
        return "simulated"
    }

    override suspend fun key(code: Int) {
        clock.nowMs += 50
    }

    override suspend fun typeText(text: String) {
        clock.nowMs += 20L * text.length
    }

    override fun close() {}
}

object DryRun {
    class Result(
        val events: List<DryEvent>,
        val totalMs: Long,
        val truncated: Boolean,
        val error: String?,
        /** Every command line in the order it ran, with its virtual start time. */
        val lines: List<Pair<Int, Long>>
    )

    /**
     * Runs [commands] in a simulation. [pixelResult] decides what every pixel / image / color
     * check answers (conditions on the real screen cannot be known in advance).
     */
    suspend fun simulate(
        commands: List<Command>,
        resolver: ((String) -> String?)?,
        pixelResult: Boolean
    ): Result {
        val clock = DryClock(pixelResult)
        val done = CompletableDeferred<Unit>()
        var error: String? = null
        val lines = ArrayList<Pair<Int, Long>>()
        val engine = Engine(
            RecordingInjector(clock),
            object : EngineListener {
                override fun onLine(line: Int, command: Command) {
                    lines.add(line to clock.nowMs)
                }

                override fun onError(line: Int, message: String) {
                    error = "Line $line: $message"
                }

                override fun onFinished(completed: Boolean) {
                    done.complete(Unit)
                }
            },
            pixels = null,
            resolver = resolver,
            finder = null,
            textReader = null,
            dry = clock
        )
        val scope = CoroutineScope(Dispatchers.Default)
        engine.start(scope, commands)
        done.await()
        scope.cancel()
        return Result(clock.events.toList(), clock.nowMs, clock.truncated, error, lines)
    }
}
