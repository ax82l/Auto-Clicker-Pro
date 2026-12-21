package com.autoclick.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns the raw event stream of the touchscreen (what `cat /dev/input/eventN` prints: little
 * endian input_event structs) into a script: taps, holds, swipes, free paths, multi-touch
 * groups and the waits between them.
 */
class TouchRecorder(
    private val device: TouchDevice,
    private val screen: ScreenInfo,
    private val is64Bit: Boolean
) {
    class Stroke(val startMs: Long, val endMs: Long, val points: List<Point>)

    private class Active(val startMs: Long) {
        val xs = ArrayList<Int>()
        val ys = ArrayList<Int>()
    }

    private val recSize = if (is64Bit) 24 else 16
    private var pending = ByteArray(0)
    private var slot = 0
    private val active = HashMap<Int, Active>()
    private val curX = HashMap<Int, Int>()
    private val curY = HashMap<Int, Int>()
    private val strokes = ArrayList<Stroke>()

    /** Feed the first [len] bytes of [buf] as they arrive from the device. */
    fun feed(buf: ByteArray, len: Int) {
        pending += buf.copyOf(len)
        var off = 0
        while (pending.size - off >= recSize) {
            handle(pending, off)
            off += recSize
        }
        pending = pending.copyOfRange(off, pending.size)
    }

    val strokeCount: Int get() = strokes.size

    private fun handle(b: ByteArray, off: Int) {
        val bb = ByteBuffer.wrap(b, off, recSize).order(ByteOrder.LITTLE_ENDIAN)
        val sec: Long
        val usec: Long
        if (is64Bit) {
            sec = bb.long
            usec = bb.long
        } else {
            sec = bb.int.toLong() and 0xFFFFFFFFL
            usec = bb.int.toLong() and 0xFFFFFFFFL
        }
        val type = bb.short.toInt() and 0xFFFF
        val code = bb.short.toInt() and 0xFFFF
        val value = bb.int
        val ms = sec * 1000 + usec / 1000

        when (type) {
            Evdev.EV_ABS -> when (code) {
                Evdev.ABS_MT_SLOT -> slot = value
                Evdev.ABS_MT_TRACKING_ID ->
                    if (value == -1) {
                        finish(slot, ms)
                    } else {
                        active[slot] = Active(ms)
                        curX.remove(slot)
                        curY.remove(slot)
                    }
                Evdev.ABS_MT_POSITION_X -> curX[slot] = value
                Evdev.ABS_MT_POSITION_Y -> curY[slot] = value
            }
            Evdev.EV_SYN -> if (code == 0) sample()
        }
    }

    private fun sample() {
        for ((s, a) in active) {
            val x = curX[s] ?: continue
            val y = curY[s] ?: continue
            if (a.xs.isEmpty() || a.xs.last() != x || a.ys.last() != y) {
                a.xs.add(x)
                a.ys.add(y)
            }
        }
    }

    private fun finish(slotId: Int, ms: Long) {
        val a = active.remove(slotId) ?: return
        if (a.xs.isEmpty()) return
        val pts = a.xs.indices.map { i ->
            val (x, y) = Evdev.fromRaw(a.xs[i], a.ys[i], screen, device)
            Point(x.toFloat(), y.toFloat())
        }
        strokes.add(Stroke(a.startMs, ms, pts))
    }

    // ------------------------------------------------------------------
    // script generation
    // ------------------------------------------------------------------

    /**
     * The recorded script. Strokes whose first point satisfies [ignore] are dropped (used to
     * leave out the tap on the recorder's own stop button).
     */
    fun toScript(ignore: ((Int, Int) -> Boolean)? = null): String {
        val list = strokes
            .filter { s ->
                val p = s.points.first()
                ignore == null || !ignore(p.x.roundToInt(), p.y.roundToInt())
            }
            .sortedBy { it.startMs }

        val groups = ArrayList<MutableList<Stroke>>()
        var groupEnd = Long.MIN_VALUE
        for (s in list) {
            if (groups.isNotEmpty() && s.startMs < groupEnd) {
                groups.last().add(s)
                groupEnd = max(groupEnd, s.endMs)
            } else {
                groups.add(mutableListOf(s))
                groupEnd = s.endMs
            }
        }

        val sb = StringBuilder()
        var prevEnd = -1L
        for (g in groups) {
            val start = g.minOf { it.startMs }
            val end = g.maxOf { it.endMs }
            if (prevEnd >= 0 && start - prevEnd >= 80) {
                sb.append("wait ").append(((start - prevEnd + 5) / 10) * 10).append('\n')
            }
            if (g.size == 1) {
                for (line in gesture(g[0])) sb.append(line).append('\n')
            } else {
                sb.append("multi\n")
                for (s in g) for (line in gesture(s)) sb.append("  ").append(line).append('\n')
                sb.append("end\n")
            }
            prevEnd = end
        }
        return sb.toString()
    }

    private fun gesture(s: Stroke): List<String> {
        val d = max(20L, s.endMs - s.startMs).toInt()
        val p = s.points
        val first = p.first()
        val last = p.last()
        val x1 = first.x.roundToInt()
        val y1 = first.y.roundToInt()
        val reach = p.maxOf { hypot(it.x - first.x, it.y - first.y) }

        if (reach < 24f) {
            return listOf(if (d < 150) "tap $x1 $y1" else "hold $x1 $y1 $d")
        }
        if (isStraight(p)) {
            return listOf("swipe $x1 $y1 ${last.x.roundToInt()} ${last.y.roundToInt()} $d")
        }
        var eps = 10f
        var simple = simplify(p, eps)
        while (simple.size > 40) {
            eps *= 1.5f
            simple = simplify(p, eps)
        }
        val out = ArrayList<String>()
        out.add("path $d")
        for (pt in simple) out.add("  ${pt.x.roundToInt()} ${pt.y.roundToInt()}")
        out.add("end")
        return out
    }

    private fun isStraight(p: List<Point>): Boolean {
        val a = p.first()
        val b = p.last()
        val len = hypot(b.x - a.x, b.y - a.y)
        if (len <= 0f) return false
        val maxDev = p.maxOf { distToLine(it, a, b) }
        return maxDev <= max(12f, 0.05f * len)
    }

    private fun distToLine(p: Point, a: Point, b: Point): Float {
        val len = hypot(b.x - a.x, b.y - a.y)
        if (len <= 0f) return hypot(p.x - a.x, p.y - a.y)
        return kotlin.math.abs((b.x - a.x) * (a.y - p.y) - (a.x - p.x) * (b.y - a.y)) / len
    }

    /** Ramer-Douglas-Peucker: keeps the points that matter for the shape. */
    private fun simplify(p: List<Point>, eps: Float): List<Point> {
        if (p.size < 3) return p
        val keep = BooleanArray(p.size)
        keep[0] = true
        keep[p.size - 1] = true
        rdp(p, 0, p.size - 1, eps, keep)
        return p.filterIndexed { i, _ -> keep[i] }
    }

    private fun rdp(p: List<Point>, from: Int, to: Int, eps: Float, keep: BooleanArray) {
        var maxD = 0f
        var idx = -1
        for (i in from + 1 until to) {
            val d = distToLine(p[i], p[from], p[to])
            if (d > maxD) {
                maxD = d
                idx = i
            }
        }
        if (idx >= 0 && maxD > eps) {
            keep[idx] = true
            rdp(p, from, idx, eps, keep)
            rdp(p, idx, to, eps, keep)
        }
    }
}
