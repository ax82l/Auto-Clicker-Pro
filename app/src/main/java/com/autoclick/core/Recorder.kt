package com.autoclick.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Turns the raw event stream of the touchscreen into either a precise [Trace] (every event
 * with its microsecond time) or an editable script of taps, swipes and paths.
 *
 * The input_event size is detected from the stream itself; [is64Bit] is only the fallback.
 */
class TouchRecorder(
    private val device: TouchDevice,
    screen: ScreenInfo,
    private val is64Bit: Boolean
) {
    class Stroke(val startMs: Long, val endMs: Long, val points: List<Point>)

    private class Press(val finger: Int, val screen: ScreenInfo) {
        var downUs = 0L
        var upUs = 0L
        val events = ArrayList<Pair<Int, TraceEvent>>() // sequence number to event
        var lifted = false
        var onPanel = false // decided when the finger goes down
    }

    /** Asked at each finger-down (screen pixels): true if it landed on our floating panel. */
    var startsOnPanel: ((Int, Int) -> Boolean)? = null

    /** Screen refresh reference time and period in µs, on the clock of the touch events. */
    var vsync: Pair<Long, Long>? = null

    /** The kernel omits unchanged values: start from where the Record button was tapped. */
    fun seed(x: Int, y: Int) {
        val (rx, ry) = Evdev.toRaw(x.toFloat(), y.toFloat(), screen, device)
        curX[0] = rx
        curY[0] = ry
    }

    private var screen = screen
    private val turns = ArrayList<Pair<Long, Int>>() // time in µs, new rotation
    private var lastUs = 0L
    private var recSize = 0 // 0 until the layout is known
    private var pending = ByteArray(8192)
    private var size = 0
    private var slot = 0
    private var seq = 0
    private val active = HashMap<Int, Press>()
    // The kernel only reports values that changed, so positions persist per slot across touches.
    private val curX = HashMap<Int, Int>()
    private val curY = HashMap<Int, Int>()
    private val done = ArrayList<Press>()

    /** True when a multi group lost the delay between fingers in the simple script. */
    var lostStagger = false
        private set

    /** Feed the first [len] bytes of [buf] as they arrive from the device. */
    fun feed(buf: ByteArray, len: Int) {
        if (size + len > pending.size) pending = pending.copyOf(max(pending.size * 2, size + len))
        System.arraycopy(buf, 0, pending, size, len)
        size += len
        if (recSize == 0) detect(final = false)
        drain()
    }

    /** Call when the screen rotates during a recording. */
    fun onScreenChanged(info: ScreenInfo) {
        if (info == screen) return
        screen = info
        turns.add(lastUs to info.rotation)
    }

    val strokeCount: Int get() = done.size

    private fun drain() {
        if (recSize == 0) return
        var off = 0
        while (size - off >= recSize) {
            handle(off)
            off += recSize
        }
        if (off > 0) {
            System.arraycopy(pending, off, pending, 0, size - off)
            size -= off
        }
    }

    private fun plausible(rec: Int): Boolean {
        val wide = rec == 24
        val bb = ByteBuffer.wrap(pending, 0, size).order(ByteOrder.LITTLE_ENDIAN)
        var last = 0L
        val n = minOf(size / rec, 16)
        if (n == 0) return false
        for (i in 0 until n) {
            val o = i * rec
            val sec = if (wide) bb.getLong(o) else bb.getInt(o).toLong() and 0xFFFFFFFFL
            val usec = if (wide) bb.getLong(o + 8) else bb.getInt(o + 4).toLong() and 0xFFFFFFFFL
            val t = o + if (wide) 16 else 8
            val type = bb.getShort(t).toInt() and 0xFFFF
            val code = bb.getShort(t + 2).toInt() and 0xFFFF
            if (usec !in 0L..999_999L || sec < 0 || sec > 1L shl 40) return false
            val ok = when (type) {
                Evdev.EV_SYN -> code <= 3
                Evdev.EV_KEY -> code < 0x300
                Evdev.EV_ABS -> code < 0x40
                4 -> code <= 5
                else -> false
            }
            val time = sec * 1_000_000 + usec
            if (!ok || time < last) return false
            last = time
        }
        return true
    }

    private fun detect(final: Boolean) {
        if (!final && size < 16 * 24) return
        val a = plausible(16)
        val b = plausible(24)
        recSize = when {
            a && !b -> 16
            b && !a -> 24
            final || size >= 64 * 24 -> if (is64Bit) 24 else 16
            else -> 0
        }
    }

    private fun handle(off: Int) {
        val bb = ByteBuffer.wrap(pending, off, recSize).order(ByteOrder.LITTLE_ENDIAN)
        val sec: Long
        val usec: Long
        if (recSize == 24) {
            sec = bb.long
            usec = bb.long
        } else {
            sec = bb.int.toLong() and 0xFFFFFFFFL
            usec = bb.int.toLong() and 0xFFFFFFFFL
        }
        val type = bb.short.toInt() and 0xFFFF
        val code = bb.short.toInt() and 0xFFFF
        val value = bb.int
        val us = sec * 1_000_000 + usec

        when (type) {
            Evdev.EV_ABS -> when (code) {
                Evdev.ABS_MT_SLOT -> slot = value
                Evdev.ABS_MT_TRACKING_ID ->
                    if (value == -1) active[slot]?.lifted = true
                    else active[slot] = Press(slot, screen)
                Evdev.ABS_MT_POSITION_X -> curX[slot] = value
                Evdev.ABS_MT_POSITION_Y -> curY[slot] = value
            }
            Evdev.EV_SYN -> if (code == 0) frame(us)
        }
    }

    private fun frame(us: Long) {
        lastUs = us
        val it = active.values.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val x = curX[p.finger]
            val y = curY[p.finger]
            if (x != null && y != null) {
                val prev = p.events.lastOrNull()?.second
                if (prev == null) {
                    p.downUs = us
                    val (sx, sy) = Evdev.fromRaw(x, y, p.screen, device)
                    p.onPanel = startsOnPanel?.invoke(sx, sy) == true
                    p.events.add(seq++ to TraceEvent(us, p.finger, 'D', x, y))
                } else if (!p.lifted && (prev.rx != x || prev.ry != y)) {
                    p.events.add(seq++ to TraceEvent(us, p.finger, 'M', x, y))
                }
                if (p.lifted) {
                    p.upUs = us
                    p.events.add(seq++ to TraceEvent(us, p.finger, 'U', x, y))
                    done.add(p)
                }
            }
            if (p.lifted) it.remove()
        }
    }

    private fun finishStream() {
        if (recSize == 0) detect(final = true)
        drain()
    }

    /** Presses that do not start in an ignored area (the whole press is kept or dropped). */
    private fun kept(ignore: ((Int, Int) -> Boolean)?): List<Press> {
        finishStream()
        return done.filter { p ->
            val d = p.events.first().second
            val (x, y) = Evdev.fromRaw(d.rx, d.ry, p.screen, device)
            !p.onPanel && (ignore == null || !ignore(x, y))
        }.sortedBy { it.downUs }
    }

    /** The full-resolution timeline, or null when nothing was recorded. */
    fun toTrace(ignore: ((Int, Int) -> Boolean)? = null): Trace? {
        val presses = kept(ignore)
        if (presses.isEmpty()) return null
        val origin = presses.first().downUs
        val start = presses.first().screen
        val events = presses.flatMap { it.events }
            .sortedWith(compareBy<Pair<Int, TraceEvent>> { it.second.tUs }.thenBy { it.first })
            .map { it.second.copy(tUs = it.second.tUs - origin) }
            .toMutableList()
        for ((t, rotation) in turns) {
            val at = t - origin
            if (at <= 0 || at >= events.last().tUs) continue
            val i = events.indexOfFirst { it.tUs > at }
            events.add(i, TraceEvent(at, 0, 'R', rotation, 0))
        }
        val phase = vsync?.let { (ref, period) -> ((origin - ref) % period + period) % period } ?: -1L
        return Trace(device.maxX, device.maxY, start.width, start.height, start.rotation, events, phase)
    }

    // ------------------------------------------------------------------
    // simple (editable) script
    // ------------------------------------------------------------------

    fun toScript(ignore: ((Int, Int) -> Boolean)? = null): String {
        lostStagger = false
        val list = kept(ignore).map { p ->
            val pts = p.events.map { (_, e) ->
                val (x, y) = Evdev.fromRaw(e.rx, e.ry, p.screen, device)
                Point(x.toFloat(), y.toFloat())
            }
            Stroke(p.downUs / 1000, p.upUs / 1000, pts)
        }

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
            if (prevEnd >= 0 && start - prevEnd >= 10) {
                sb.append("wait ").append(start - prevEnd).append('\n')
            }
            if (g.size == 1) {
                for (line in gesture(g[0], inMulti = false)) sb.append(line).append('\n')
            } else {
                if (g.any { it.startMs - start > 8 }) lostStagger = true
                sb.append("multi\n")
                for (s in g) for (line in gesture(s, inMulti = true)) sb.append("  ").append(line).append('\n')
                sb.append("end\n")
            }
            prevEnd = end
        }
        return sb.toString()
    }

    private fun gesture(s: Stroke, inMulti: Boolean): List<String> {
        val d = max(1L, s.endMs - s.startMs).toInt()
        val p = s.points
        val first = p.first()
        val last = p.last()
        val x1 = first.x.roundToInt()
        val y1 = first.y.roundToInt()
        val reach = p.maxOf { hypot(it.x - first.x, it.y - first.y) }

        if (reach <= 24f) { // finger jitter on a tap
            return listOf(if (inMulti) "hold $x1 $y1 $d" else "tap $x1 $y1 $d")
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
