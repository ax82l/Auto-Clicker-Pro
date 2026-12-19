package com.autoclick.core

/**
 * Everything needed to draw one gesture: a list of strokes (one per finger) in screen pixels,
 * how long the real gesture takes, and a short description. A stroke with a single point is a
 * stationary touch (tap or hold).
 */
class GesturePreview(val strokes: List<List<Point>>, val durationMs: Int, val label: String)

object GesturePreviews {
    const val SAMPLES = 60
    const val DEFAULT_TAP_MS = 30

    /** Preview of a single block; null when it is not a gesture or uses $variables. */
    fun ofNode(node: BlockNode): GesturePreview? {
        val r = Parser.parse(BlockCodec.toScript(listOf(node)).text)
        if (!r.ok || r.commands.size != 1) return null
        return of(r.commands[0])
    }

    fun of(c: Command): GesturePreview? {
        return when (c) {
            is Command.Tap -> {
                val x = lit(c.x) ?: return null
                val y = lit(c.y) ?: return null
                val d = c.durationMs
                val ms = if (d == null) DEFAULT_TAP_MS else (lit(d) ?: return null)
                GesturePreview(
                    listOf(listOf(pt(x, y))), ms,
                    "tap ($x, $y)" + if (d != null) " for $ms ms" else ""
                )
            }

            is Command.Hold -> {
                val x = lit(c.x) ?: return null
                val y = lit(c.y) ?: return null
                val ms = lit(c.durationMs) ?: return null
                GesturePreview(listOf(listOf(pt(x, y))), ms, "hold ($x, $y) for $ms ms")
            }

            is Command.Swipe -> {
                val x1 = lit(c.x1) ?: return null
                val y1 = lit(c.y1) ?: return null
                val x2 = lit(c.x2) ?: return null
                val y2 = lit(c.y2) ?: return null
                val ms = lit(c.durationMs) ?: return null
                GesturePreview(
                    listOf(Curves.line(pt(x1, y1), pt(x2, y2), SAMPLES)), ms,
                    "swipe ($x1, $y1) to ($x2, $y2) in $ms ms"
                )
            }

            is Command.Arc -> {
                val x1 = lit(c.x1) ?: return null
                val y1 = lit(c.y1) ?: return null
                val x2 = lit(c.x2) ?: return null
                val y2 = lit(c.y2) ?: return null
                val bend = lit(c.bend) ?: return null
                val ms = lit(c.durationMs) ?: return null
                val a = pt(x1, y1)
                val b = pt(x2, y2)
                GesturePreview(
                    listOf(Curves.quadratic(a, Curves.arcControl(a, b, bend), b, SAMPLES)), ms,
                    "curve ($x1, $y1) to ($x2, $y2), bend $bend% in $ms ms"
                )
            }

            is Command.Bezier -> {
                val x1 = lit(c.x1) ?: return null
                val y1 = lit(c.y1) ?: return null
                val cx = lit(c.cx) ?: return null
                val cy = lit(c.cy) ?: return null
                val x2 = lit(c.x2) ?: return null
                val y2 = lit(c.y2) ?: return null
                val ms = lit(c.durationMs) ?: return null
                GesturePreview(
                    listOf(Curves.quadratic(pt(x1, y1), pt(cx, cy), pt(x2, y2), SAMPLES)), ms,
                    "bezier ($x1, $y1) via ($cx, $cy) to ($x2, $y2) in $ms ms"
                )
            }

            is Command.Path -> {
                val ms = lit(c.durationMs) ?: return null
                GesturePreview(
                    listOf(Curves.spline(c.points, SAMPLES)), ms,
                    "path through ${c.points.size} points in $ms ms"
                )
            }

            is Command.Multi -> {
                val ms = lit(c.durationMs) ?: return null
                GesturePreview(
                    c.fingers.map { Curves.line(it.from, it.to, SAMPLES) }, ms,
                    "${c.fingers.size} fingers in $ms ms"
                )
            }

            else -> null
        }
    }

    private fun lit(n: Num): Int? = (n as? Num.Lit)?.value

    private fun pt(x: Int, y: Int) = Point(x.toFloat(), y.toFloat())
}
