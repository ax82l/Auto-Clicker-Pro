package com.autoclick.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport

/**
 * Writes Linux input events straight to the touchscreen device through a root
 * `cat` process. This gives smooth curves (about 8 ms between samples) and real
 * multi-touch (protocol B devices) where every finger can have its own duration.
 *
 * Key presses and typed text still go through the `input` command (a shell is opened
 * only when one of them is used).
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

    /** Plays traces from inside a root process; null = write through the `cat` pipe. */
    var directPlayer: DirectPlayer? = null

    var beforeReplay: (suspend (Trace) -> Unit)? = null

    private val out: OutputStream = process.outputStream.buffered()
    private val lock = Mutex()
    private var nextId = 100
    private var shellInstance: ShellTouchInjector? = null

    override val minStepMs: Int = 8

    override suspend fun tap(x: Int, y: Int) =
        multiStrokes(listOf(TimedStroke(listOf(Point(x.toFloat(), y.toFloat())), StrokePlanner.DEFAULT_TAP_MS)))

    override suspend fun hold(x: Int, y: Int, durationMs: Int) =
        multiStrokes(listOf(TimedStroke(listOf(Point(x.toFloat(), y.toFloat())), durationMs)))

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
        multiStrokes(listOf(TimedStroke(points, durationMs)))

    override suspend fun key(code: Int) = shell().key(code)

    override suspend fun typeText(text: String) = shell().typeText(text)

    /**
     * All fingers go down together. About every [minStepMs] each finger is moved to where its
     * stroke is at that moment; a finger is lifted as soon as its own duration is over.
     */
    override suspend fun multiStrokes(strokes: List<TimedStroke>) = lock.withLock {
        require(strokes.isNotEmpty() && strokes.all { it.points.isNotEmpty() && it.durationMs > 0 }) {
            "empty gesture"
        }
        if (strokes.size > device.maxSlot + 1) {
            throw UnsupportedOperationException(
                "this touchscreen supports only ${device.maxSlot + 1} fingers at once"
            )
        }
        val info = screen()
        val ids = IntArray(strokes.size) { newId() }
        val alive = BooleanArray(strokes.size) { true }
        val total = strokes.maxOf { it.durationMs }

        try {
            send(downFrame(strokes, ids, info))
            val startNs = System.nanoTime()
            while (true) {
                val t = ((System.nanoTime() - startNs) / 1_000_000).toInt()
                send(moveFrame(strokes, alive, t, info))
                if (t >= total) break
                delay(minStepMs.toLong())
            }
        } finally {
            // Always lift every finger that is still down, even if the script was stopped.
            withContext(NonCancellable) {
                if (alive.any { it }) send(liftFrame(alive))
            }
        }
    }

    /** Every frame is scheduled from one start time, so delays never add up. */
    override suspend fun playTrace(trace: Trace, speed: Int): String = lock.withLock {
        val frames = TracePlan.frames(trace, speed, device) { newId() }
        val bytes = frames.map { Evdev.encode(it.events, is64Bit) } // nothing is built while timing
        beforeReplay?.invoke(trace)
        directPlayer?.play(device.path, frames, is64Bit, trace.phaseUs)?.let { stats ->
            return@withLock if (screen().rotation != trace.rotation)
                "$stats (warning: screen rotation differs from the recording)" else stats
        }
        val late = LongArray(frames.size)
        val rotation = screen().rotation
        val thread = Executors.newSingleThreadExecutor { r ->
            Thread(r, "trace-replay").apply { priority = Thread.MAX_PRIORITY }
        }.asCoroutineDispatcher()
        thread.use {
            withContext(it) {
                var mask = 0
                try {
                    val t0 = System.nanoTime()
                    for (i in frames.indices) {
                        val target = t0 + frames[i].atNs
                        while (true) {
                            ensureActive()
                            val left = target - System.nanoTime()
                            if (left <= SPIN_NS) break
                            LockSupport.parkNanos(minOf(left - SPIN_NS, 5_000_000L))
                        }
                        while (System.nanoTime() < target) ensureActive()
                        late[i] = System.nanoTime() - target
                        mask = mask or frames[i].downMask
                        out.write(bytes[i])
                        out.flush()
                        mask = frames[i].downMask
                    }
                } finally {
                    if (mask != 0) {
                        val alive = BooleanArray(32) { s -> mask and (1 shl s) != 0 }
                        out.write(Evdev.encode(liftFrame(alive), is64Bit))
                        out.flush()
                    }
                }
            }
        }
        late.sort()
        fun ms(v: Long) = "%.2f".format(v / 1_000_000.0)
        val stats = if (late.isEmpty()) "no frames" else
            "frames ${late.size}, late ms: median ${ms(late[late.size / 2])}, " +
                "p95 ${ms(late[(late.size - 1) * 95 / 100])}, max ${ms(late.last())}"
        if (rotation != trace.rotation) "$stats (warning: screen rotation differs from the recording)" else stats
    }

    private fun newId(): Int {
        nextId = (nextId + 1) and 0x7FFF
        return nextId
    }

    private fun pointAt(s: TimedStroke, progress: Double): Point {
        val pts = s.points
        if (pts.size == 1) return pts[0]
        val f = progress.coerceIn(0.0, 1.0) * (pts.size - 1)
        val i = f.toInt().coerceAtMost(pts.size - 2)
        val t = (f - i).toFloat()
        val a = pts[i]
        val b = pts[i + 1]
        return Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    }

    private fun MutableList<Ev>.addPosition(p: Point, info: ScreenInfo) {
        val (rx, ry) = Evdev.toRaw(p.x, p.y, info, device)
        add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, rx))
        add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_Y, ry))
    }

    private fun downFrame(strokes: List<TimedStroke>, ids: IntArray, info: ScreenInfo): List<Ev> =
        buildList {
            strokes.forEachIndexed { i, s ->
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, ids[i]))
                if (i == 0) add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 1))
                addPosition(s.points[0], info)
                if (device.maxPressure > 0) {
                    add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_PRESSURE, minOf(device.maxPressure, 60).coerceAtLeast(1)))
                }
                if (device.maxTouchMajor > 0) {
                    add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TOUCH_MAJOR, minOf(device.maxTouchMajor, 10).coerceAtLeast(1)))
                }
            }
            add(Evdev.SYN)
        }

    /** Moves every finger that is still down; fingers whose time is up end on their last point and are lifted. */
    private fun moveFrame(strokes: List<TimedStroke>, alive: BooleanArray, t: Int, info: ScreenInfo): List<Ev> =
        buildList {
            for (i in strokes.indices) {
                if (!alive[i]) continue
                val s = strokes[i]
                val finished = t >= s.durationMs
                val progress = if (finished) 1.0 else t / s.durationMs.toDouble()
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                addPosition(pointAt(s, progress), info)
                if (finished) {
                    add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
                    alive[i] = false
                }
            }
            if (alive.none { it }) add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 0))
            add(Evdev.SYN)
        }

    private fun liftFrame(alive: BooleanArray): List<Ev> =
        buildList {
            for (i in alive.indices) {
                if (!alive[i]) continue
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, i))
                add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
                alive[i] = false
            }
            add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 0))
            add(Evdev.SYN)
        }

    private suspend fun send(events: List<Ev>) = withContext(Dispatchers.IO) {
        out.write(Evdev.encode(events, is64Bit))
        out.flush()
    }

    private fun shell(): ShellTouchInjector =
        shellInstance ?: ShellTouchInjector().also { shellInstance = it }

    override fun close() {
        runCatching { out.close() }
        process.destroy()
        shellInstance?.close()
    }

    companion object {
        private const val SPIN_NS = 2_000_000L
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
