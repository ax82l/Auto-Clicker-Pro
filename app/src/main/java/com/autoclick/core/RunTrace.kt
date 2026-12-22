package com.autoclick.core

enum class LogLevel { OFF, NORMAL, DETAILED, DIAGNOSTIC }

/** Text that is built only when somebody reads it (on the log thread). */
class Detail(private val text: () -> String) {
    override fun toString() = text()
}

/** One executed gesture with its real start and end (System.nanoTime). */
class GestureRecord(
    val line: Int,
    val kind: String,
    val startNs: Long,
    val endNs: Long,
    val strokes: List<TimedStroke>
) {
    val plannedMs: Int get() = strokes.maxOfOrNull { it.startMs + it.durationMs } ?: 0
}

/** Receives "how" details of a run. Null everywhere when nobody is listening. */
interface RunTrace {
    fun detail(line: Int, text: Any)
    fun gesture(record: GestureRecord) {}
}

/** Times every gesture of [inner] and reports it. */
class TracingInjector(
    private val inner: TouchInjector,
    private val trace: RunTrace,
    private val line: () -> Int
) : TouchInjector {
    override val minStepMs: Int get() = inner.minStepMs

    private suspend fun <T> timed(kind: String, strokes: List<TimedStroke>, block: suspend () -> T): T {
        val at = line()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            trace.gesture(GestureRecord(at, kind, start, System.nanoTime(), strokes))
        }
    }

    private fun one(x: Int, y: Int, ms: Int) =
        listOf(TimedStroke(listOf(Point(x.toFloat(), y.toFloat())), ms))

    override suspend fun tap(x: Int, y: Int) =
        timed("tap", one(x, y, StrokePlanner.DEFAULT_TAP_MS)) { inner.tap(x, y) }

    override suspend fun hold(x: Int, y: Int, durationMs: Int) =
        timed("hold", one(x, y, durationMs)) { inner.hold(x, y, durationMs) }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
        timed(
            "swipe",
            listOf(TimedStroke(listOf(Point(x1.toFloat(), y1.toFloat()), Point(x2.toFloat(), y2.toFloat())), durationMs))
        ) { inner.swipe(x1, y1, x2, y2, durationMs) }

    override suspend fun stroke(points: List<Point>, durationMs: Int) =
        timed("stroke", listOf(TimedStroke(points, durationMs))) { inner.stroke(points, durationMs) }

    override suspend fun multiStrokes(strokes: List<TimedStroke>) =
        timed("multi", strokes) { inner.multiStrokes(strokes) }

    override suspend fun playTrace(trace: Trace, speed: Int): String =
        timed("replay", trace.strokes(speed)) { inner.playTrace(trace, speed) }

    override suspend fun key(code: Int) = inner.key(code)

    override suspend fun typeText(text: String) = inner.typeText(text)

    override fun close() = inner.close()
}

/** The log text of a gesture. [points] also lists the sample points (diagnostic level). */
fun GestureRecord.describe(points: Boolean): String {
    val actual = (endNs - startNs) / 1_000_000.0
    val base = "L$line $kind: planned $plannedMs ms, actual ${"%.1f".format(actual)} ms, " +
        "${strokes.size} finger(s), ${strokes.sumOf { it.points.size }} points"
    if (!points) return base
    return base + " | " + strokes.joinToString(" / ") { s ->
        s.points.take(40).joinToString(" ") { "${it.x.toInt()},${it.y.toInt()}" }
    }
}
