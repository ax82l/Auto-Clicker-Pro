package com.autoclick.core

/**
 * Everything needed to draw one gesture block: a list of strokes (one per finger or letter
 * stroke) in screen pixels, how long each takes, when each starts, and a short description.
 * A stroke with a single point is a stationary touch (tap or hold).
 */
class GesturePreview(
    val strokes: List<List<Point>>,
    val durationsMs: List<Int>,
    val startsMs: List<Int>,
    val label: String
) {
    /** Time until the last stroke is done. */
    val durationMs: Int
        get() = strokes.indices.maxOfOrNull { startsMs[it] + durationsMs[it] } ?: 0
}

object GesturePreviews {
    const val SAMPLES = 60
    const val DEFAULT_TAP_MS = StrokePlanner.DEFAULT_TAP_MS

    private class NotLiteral : Exception()

    /** Preview of a single block; null when it is not a gesture or uses $variables. */
    private val cache = object : LinkedHashMap<String, GesturePreview?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GesturePreview?>) = size > 512
    }

    /** How many previews were actually computed (not served from the cache). */
    var computations = 0
        private set

    @Synchronized
    fun ofNode(node: BlockNode): GesturePreview? {
        val text = BlockCodec.toScript(listOf(node)).text
        if (cache.containsKey(text)) return cache[text]
        computations++
        val r = Parser.parse(text)
        val preview = if (!r.ok || r.commands.size != 1) null else of(r.commands[0])
        cache[text] = preview
        return preview
    }

    fun of(c: Command): GesturePreview? =
        try {
            build(c)
        } catch (e: NotLiteral) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

    private fun build(c: Command): GesturePreview? {
        val num: (Num) -> Int = { n -> (n as? Num.Lit)?.value ?: throw NotLiteral() }
        val strokes = StrokePlanner.planAll(c, null, { SAMPLES }, 0, 0, num) ?: return null
        if (strokes.isEmpty()) return null
        return GesturePreview(
            strokes.map { it.points },
            strokes.map { it.durationMs },
            strokes.map { it.startMs },
            label(c, strokes.size)
        )
    }

    private fun label(c: Command, strokeCount: Int): String = when (c) {
        is Command.Tap -> "tap (${c.x}, ${c.y})" + (c.durationMs?.let { " for $it ms" } ?: "")
        is Command.Hold -> "hold (${c.x}, ${c.y}) for ${c.durationMs} ms"
        is Command.Swipe -> "swipe (${c.x1}, ${c.y1}) to (${c.x2}, ${c.y2}) in ${c.durationMs} ms"
        is Command.Arc -> "curve (${c.x1}, ${c.y1}) to (${c.x2}, ${c.y2}), bend ${c.bend}% in ${c.durationMs} ms"
        is Command.Bezier ->
            "bezier (${c.x1}, ${c.y1}) via (${c.cx}, ${c.cy}) to (${c.x2}, ${c.y2}) in ${c.durationMs} ms"
        is Command.Path -> "path through ${c.points.size} points in ${c.durationMs} ms"
        is Command.Circle -> "circle at (${c.cx}, ${c.cy}) radius ${c.r} in ${c.durationMs} ms"
        is Command.Rect -> "rectangle at (${c.x}, ${c.y}) ${c.w} x ${c.h} in ${c.durationMs} ms"
        is Command.Pinch -> "pinch at (${c.cx}, ${c.cy}) radius ${c.r1} to ${c.r2} in ${c.durationMs} ms"
        is Command.Rotate -> "rotate at (${c.cx}, ${c.cy}) ${c.from} to ${c.to} degrees in ${c.durationMs} ms"
        is Command.Write -> "write \"${c.text}\" ($strokeCount strokes)"
        is Command.Replay ->
            "recording: $strokeCount touches, ${"%.1f".format(c.trace.durationUs * 100.0 / c.speed / 1_000_000)} s"
        is Command.Multi -> "$strokeCount fingers at once"
        else -> "gesture"
    }
}
