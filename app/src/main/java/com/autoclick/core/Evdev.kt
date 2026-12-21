package com.autoclick.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Current display size (in the current orientation) and Surface rotation 0..3. */
data class ScreenInfo(val width: Int, val height: Int, val rotation: Int)

data class TouchDevice(
    val path: String,
    val name: String,
    val maxX: Int,
    val maxY: Int,
    val maxSlot: Int,
    val maxPressure: Int,
    val maxTouchMajor: Int,
    val direct: Boolean
)

/** One Linux input_event (without the timestamp). */
data class Ev(val type: Int, val code: Int, val value: Int)

object Evdev {
    const val EV_SYN = 0
    const val EV_KEY = 1
    const val EV_ABS = 3

    const val BTN_TOUCH = 0x14a
    const val ABS_MT_SLOT = 0x2f
    const val ABS_MT_TOUCH_MAJOR = 0x30
    const val ABS_MT_POSITION_X = 0x35
    const val ABS_MT_POSITION_Y = 0x36
    const val ABS_MT_TRACKING_ID = 0x39
    const val ABS_MT_PRESSURE = 0x3a

    val SYN = Ev(EV_SYN, 0, 0)

    private val DEVICE = Regex("^add device \\d+:\\s+(/dev/input/event\\d+)")
    private val NAME = Regex("^\\s*name:\\s+\"(.*)\"")
    private val SECTION = Regex("^\\s+[A-Za-z_]+ \\(([0-9a-fA-F]{4})\\):")
    private val AXIS = Regex("\\b([0-9a-fA-F]{4})\\s*: value (-?\\d+), min (-?\\d+), max (-?\\d+)")

    /**
     * Parses the output of `getevent -p` and returns every device that looks like a
     * multi-touch (protocol B) touchscreen.
     */
    fun parseDevices(text: String): List<TouchDevice> {
        val out = ArrayList<TouchDevice>()
        var path: String? = null
        var name = ""
        var section = ""
        var direct = false
        val axes = HashMap<Int, IntArray>() // axis code -> [min, max]

        fun flush() {
            val p = path ?: return
            val x = axes[ABS_MT_POSITION_X]
            val y = axes[ABS_MT_POSITION_Y]
            val slot = axes[ABS_MT_SLOT]
            if (x != null && y != null && slot != null) {
                out.add(
                    TouchDevice(
                        path = p,
                        name = name,
                        maxX = x[1],
                        maxY = y[1],
                        maxSlot = slot[1],
                        maxPressure = axes[ABS_MT_PRESSURE]?.get(1) ?: 0,
                        maxTouchMajor = axes[ABS_MT_TOUCH_MAJOR]?.get(1) ?: 0,
                        direct = direct
                    )
                )
            }
            path = null
            name = ""
            section = ""
            direct = false
            axes.clear()
        }

        for (line in text.lines()) {
            val dev = DEVICE.find(line)
            if (dev != null) {
                flush()
                path = dev.groupValues[1]
                continue
            }
            if (path == null) continue

            val nm = NAME.find(line)
            if (nm != null) {
                name = nm.groupValues[1]
                continue
            }
            val trimmed = line.trim()
            if (trimmed == "events:" || trimmed == "input props:") {
                section = ""
                continue
            }
            if (trimmed.startsWith("INPUT_PROP_DIRECT")) direct = true

            val sec = SECTION.find(line)
            if (sec != null) section = sec.groupValues[1].lowercase()

            if (section == "0003") {
                val m = AXIS.find(line)
                if (m != null) {
                    val code = m.groupValues[1].toInt(16)
                    axes[code] = intArrayOf(m.groupValues[3].toInt(), m.groupValues[4].toInt())
                }
            }
        }
        flush()
        return out
    }

    fun pickTouchscreen(devices: List<TouchDevice>): TouchDevice? =
        devices
            .sortedWith(compareByDescending<TouchDevice> { it.direct }.thenByDescending { it.maxX })
            .firstOrNull()

    /** Little-endian input_event structs, 24 bytes each on 64-bit, 16 on 32-bit. */
    fun encode(events: List<Ev>, is64Bit: Boolean): ByteArray {
        val size = if (is64Bit) 24 else 16
        val buf = ByteBuffer.allocate(size * events.size).order(ByteOrder.LITTLE_ENDIAN)
        for (e in events) {
            if (is64Bit) {
                buf.putLong(0)
                buf.putLong(0)
            } else {
                buf.putInt(0)
                buf.putInt(0)
            }
            buf.putShort(e.type.toShort())
            buf.putShort(e.code.toShort())
            buf.putInt(e.value)
        }
        return buf.array()
    }

    /** The inverse of [toRaw]: raw panel coordinates back to screen pixels. */
    fun fromRaw(rx: Int, ry: Int, s: ScreenInfo, d: TouchDevice): Pair<Int, Int> {
        val sideways = s.rotation == 1 || s.rotation == 3
        val pw = (if (sideways) s.height else s.width).toFloat()
        val ph = (if (sideways) s.width else s.height).toFloat()
        val px = rx * (pw - 1) / d.maxX
        val py = ry * (ph - 1) / d.maxY
        val (x, y) = when (s.rotation) {
            1 -> py to (pw - 1 - px)
            2 -> (pw - 1 - px) to (ph - 1 - py)
            3 -> (ph - 1 - py) to px
            else -> px to py
        }
        return x.roundToInt() to y.roundToInt()
    }

    /**
     * Converts a point in screen pixels (current orientation) to raw panel coordinates.
     * The panel always reports in its natural (portrait) orientation, so rotated
     * screens need their axes swapped/flipped.
     */
    fun toRaw(x: Float, y: Float, s: ScreenInfo, d: TouchDevice): Pair<Int, Int> {
        val sideways = s.rotation == 1 || s.rotation == 3
        val pw = (if (sideways) s.height else s.width).toFloat()
        val ph = (if (sideways) s.width else s.height).toFloat()
        val (px, py) = when (s.rotation) {
            1 -> (pw - 1 - y) to x
            2 -> (pw - 1 - x) to (ph - 1 - y)
            3 -> y to (ph - 1 - x)
            else -> x to y
        }
        val rx = (px * d.maxX / (pw - 1)).roundToInt().coerceIn(0, d.maxX)
        val ry = (py * d.maxY / (ph - 1)).roundToInt().coerceIn(0, d.maxY)
        return rx to ry
    }
}
