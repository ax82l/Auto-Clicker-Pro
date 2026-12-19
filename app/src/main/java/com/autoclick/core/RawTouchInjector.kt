package com.autoclick.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * Writes Linux input events straight to the touchscreen device through a root
 * `cat` process. This gives smooth curves (about 8 ms between samples) and real
 * multi-touch (protocol B devices).
 *
 * Use [open] to create one; it returns null if the touchscreen cannot be found
 * or opened, so the caller can fall back to [ShellTouchInjector].
 */
class RawTouchInjector private constructor(
    private val process: Process,
    val device: TouchDevice,
    private val screen: () -> ScreenInfo,
    private val is64Bit: Boolean
) : TouchInjector {

    private val out: OutputStream = process.outputStream.buffered()
    private val lock = Mutex()
    private var nextId = 100

    override val minStepMs: Int = 8

    override suspend fun tap(x: Int, y: Int) =
        gesture(listOf(listOf(Point(x.toFloat(), y.toFloat()))), 30)

    override suspend fun hold(x: Int, y: Int, durationMs: Int) =
        gesture(listOf(listOf(Point(x.toFloat(), y.toFloat()))), durationMs)

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
        stroke(
            Curves.line(
                Point(x1.toFloat(), y1.toFloat()),
                Point(x2.toFloat(), y2.toFloat()),
                Curves.steps(durationMs, minStepMs)
            ),
            durationMs
        )

    override suspend fun stroke(points: List<Point>, durationMs: Int) =
        gesture(listOf(points), durationMs)

    override suspend fun multi(durationMs: Int, fingers: List<Finger>) {
        val n = Curves.steps(durationMs, minStepMs)
        gesture(fingers.map { Curves.line(it.from, it.to, n) }, durationMs)
    }

    /**
     * Every stroke must have the same number of points. One point means a stationary
     * touch held for durationMs.
     */
    private suspend fun gesture(strokes: List<List<Point>>, durationMs: Int) = lock.withLock {
        require(strokes.isNotEmpty() && strokes.all { it.isNotEmpty() }) { "empty gesture" }
        if (strokes.size > device.maxSlot + 1) {
            throw UnsupportedOperationException(
                "this touchscreen supports only ${device.maxSlot + 1} fingers at once"
            )
        }
        val info = screen()
        val ids = IntArray(strokes.size) { newId() }
        val steps = strokes[0].size

        send(downFrame(strokes, ids, info))
        try {
            if (steps == 1) {
                delay(durationMs.toLong())
            } else {
                val startNs = System.nanoTime()
                for (i in 1 until steps) {
                    val targetMs = durationMs.toLong() * i / (steps - 1)
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                    if (targetMs > elapsedMs) delay(targetMs - elapsedMs)
                    send(moveFrame(strokes, i, info))
                }
            }
        } finally {
            // Always lift every finger, even if the script was stopped mid-gesture.
            withContext(NonCancellable) { send(upFrame(strokes.size)) }
        }
    }

    private fun newId(): Int {
        nextId = (nextId + 1) and 0x7FFF
        return nextId
    }

    private fun MutableList<Ev>.addPosition(p: Point, info: ScreenInfo) {
        val (rx, ry) = Evdev.toRaw(p.x, p.y, info, device)
        add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, rx))
        add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, ry))
    }

    private fun downFrame(strokes: List<List<Point>>, ids: IntArray, info: ScreenInfo): List<Ev> =
        buildList {
            strokes.forEachIndexed { i, s ->
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, ids[i]))
                if (i == 0) add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 1))
                addPosition(s[0], info)
                if (device.maxPressure > 0) {
                    add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, minOf(device.maxPressure, 60).coerceAtLeast(1)))
                }
                if (device.maxTouchMajor > 0) {
                    add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, minOf(device.maxTouchMajor, 10).coerceAtLeast(1)))
                }
            }
            add(Evdev.SYN)
        }

    private fun moveFrame(strokes: List<List<Point>>, index: Int, info: ScreenInfo): List<Ev> =
        buildList {
            strokes.forEachIndexed { i, s ->
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                addPosition(s[index], info)
            }
            add(Evdev.SYN)
        }

    private fun upFrame(fingerCount: Int): List<Ev> =
        buildList {
            for (i in 0 until fingerCount) {
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
            }
            add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 0))
            add(Evdev.SYN)
        }

    private suspend fun send(events: List<Ev>) = withContext(Dispatchers.IO) {
        out.write(Evdev.encode(events, is64Bit))
        out.flush()
    }

    override fun close() {
        runCatching { out.close() }
        process.destroy()
    }

    companion object {
        private val SAFE_PATH = Regex("^/dev/input/event\\d+$")

        /** Returns null when no usable touchscreen was found (caller should fall back). */
        suspend fun open(is64Bit: Boolean, screen: () -> ScreenInfo): RawTouchInjector? =
            withContext(Dispatchers.IO) {
                try {
                    val listing = runSu("getevent -p")
                    val dev = Evdev.pickTouchscreen(Evdev.parseDevices(listing))
                    if (dev == null || !SAFE_PATH.matches(dev.path)) return@withContext null

                    val p = ProcessBuilder("su", "-c", "cat > ${dev.path}")
                        .redirectErrorStream(true)
                        .start()
                    delay(150)
                    if (!p.isAlive) return@withContext null
                    RawTouchInjector(p, dev, screen, is64Bit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
            }

        private fun runSu(cmd: String): String {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            return text
        }
    }
}
