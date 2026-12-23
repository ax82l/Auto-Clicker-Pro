package com.autoclick.core

/**
 * One finger event of a precise recording. [kind] is 'D' (down), 'M' (move), 'U' (up), or
 * 'R' (the screen rotated; the new rotation is in [rx]). Coordinates are raw panel units.
 */
data class TraceEvent(val tUs: Long, val finger: Int, val kind: Char, val rx: Int, val ry: Int) {
    fun toLine() = if (kind == 'R') "$tUs R $rx" else "$tUs $finger $kind $rx $ry"
}

/** A precise recording: panel size, screen at the start, and the full event timeline. */
data class Trace(
    val maxX: Int,
    val maxY: Int,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val events: List<TraceEvent>,
    val phaseUs: Long = -1 // first touch: time after a screen refresh; -1 = unknown
) {
    val durationUs: Long get() = events.lastOrNull()?.tUs ?: 0L

    fun header() = "panel $maxX $maxY screen $width $height $rotation" + if (phaseUs >= 0) " phase $phaseUs" else ""

    /** One stroke per press, in screen pixels, for previews and dry runs. */
    fun strokes(speed: Int): List<TimedStroke> {
        val device = TouchDevice("", "", maxX, maxY, 31, 0, 0, true)
        var screen = ScreenInfo(width, height, rotation)
        class Press(val startUs: Long) {
            val points = ArrayList<Point>()
        }
        val open = HashMap<Int, Press>()
        val out = ArrayList<TimedStroke>()
        fun ms(us: Long) = (us * 100 / speed / 1000).toInt()
        for (e in events) {
            if (e.kind == 'R') {
                val turned = (e.rx % 2) != (screen.rotation % 2)
                screen = ScreenInfo(
                    if (turned) screen.height else screen.width,
                    if (turned) screen.width else screen.height,
                    e.rx
                )
                continue
            }
            val (x, y) = Evdev.fromRaw(e.rx, e.ry, screen, device)
            if (e.kind == 'D') open[e.finger] = Press(e.tUs)
            val press = open[e.finger] ?: continue
            press.points.add(Point(x.toFloat(), y.toFloat()))
            if (e.kind == 'U') {
                open.remove(e.finger)
                val step = maxOf(1, press.points.size / 60)
                val pts = press.points.filterIndexed { i, _ -> i % step == 0 || i == press.points.lastIndex }
                out.add(TimedStroke(pts, maxOf(1, ms(e.tUs - press.startUs)), ms(press.startUs)))
            }
        }
        return out.sortedBy { it.startMs }
    }

    companion object {
        const val MAX_EVENTS = 200_000
    }
}

/** Events to write together [atNs] after the replay started; [downMask] = slots still down after it. */
class PlayFrame(val atNs: Long, val events: List<Ev>, val downMask: Int)

fun interface DirectPlayer {
    /** Plays the frames and returns timing stats, or null if nothing was sent. */
    suspend fun play(devicePath: String, frames: List<PlayFrame>, is64Bit: Boolean, phaseUs: Long): String?
}

object TracePlan {
    /** Turns a trace into evdev frames for [device]. [newId] hands out tracking ids. */
    fun frames(trace: Trace, speed: Int, device: TouchDevice, newId: () -> Int): List<PlayFrame> {
        require(speed in 1..1000) { "speed must be from 1 to 1000" }
        fun sx(v: Int) = if (device.maxX == trace.maxX) v else (v.toLong() * device.maxX / trace.maxX).toInt()
        fun sy(v: Int) = if (device.maxY == trace.maxY) v else (v.toLong() * device.maxY / trace.maxY).toInt()
        val out = ArrayList<PlayFrame>()
        val events = trace.events.filter { it.kind != 'R' }
        var mask = 0
        var i = 0
        while (i < events.size) {
            val t = events[i].tUs
            val frame = ArrayList<Ev>()
            while (i < events.size && events[i].tUs == t) {
                val e = events[i++]
                require(e.finger in 0..minOf(device.maxSlot, 31)) {
                    "this touchscreen supports only ${device.maxSlot + 1} fingers at once"
                }
                frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, e.finger))
                if (e.kind == 'D') {
                    frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, newId()))
                    if (mask == 0) frame.add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 1))
                    mask = mask or (1 shl e.finger)
                }
                if (e.kind == 'U') {
                    frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
                    mask = mask and (1 shl e.finger).inv()
                    if (mask == 0) frame.add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 0))
                } else {
                    frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, sx(e.rx)))
                    frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, sy(e.ry)))
                    if (e.kind == 'D' && device.maxPressure > 0) {
                        frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, minOf(device.maxPressure, 60)))
                    }
                    if (e.kind == 'D' && device.maxTouchMajor > 0) {
                        frame.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, minOf(device.maxTouchMajor, 10)))
                    }
                }
            }
            frame.add(Evdev.SYN)
            out.add(PlayFrame(t * 1000 * 100 / speed, frame, mask))
        }
        return out
    }
}
