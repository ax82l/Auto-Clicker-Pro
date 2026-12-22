package com.autoclick.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/**
 * The only layer that touches the device. The Engine never knows how
 * input is injected: raw events and the `input` command are both just
 * implementations of this interface.
 */
interface TouchInjector : AutoCloseable {
    /** Smallest time between two sample points this injector can sustain. */
    val minStepMs: Int

    suspend fun tap(x: Int, y: Int)
    suspend fun hold(x: Int, y: Int, durationMs: Int)
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int)

    /** Down on the first point, move through the rest, up at the end, over durationMs. */
    suspend fun stroke(points: List<Point>, durationMs: Int)

    /**
     * All fingers go down together; each one follows its own stroke for its own duration and
     * is lifted when that is over. Returns when the longest stroke has finished.
     */
    suspend fun multiStrokes(strokes: List<TimedStroke>): Unit =
        throw UnsupportedOperationException(
            "multi-touch needs raw touch mode (root; switch 'Touch' to Auto in the app)"
        )

    /** Replays a precise recording with absolute timing; returns a lateness summary. */
    suspend fun playTrace(trace: Trace, speed: Int): String =
        throw UnsupportedOperationException(
            "precise recordings need raw touch mode (root; switch 'Touch' to Auto in the app)"
        )

    /** Presses an Android key code (back, home, ...). */
    suspend fun key(code: Int): Unit =
        throw UnsupportedOperationException("key presses need root")

    /** Types text into the focused field. */
    suspend fun typeText(text: String): Unit =
        throw UnsupportedOperationException("typing text needs root")
}

/**
 * Compatibility injector: one persistent `su` shell, commands sent through `input`.
 * Each command waits for a sentinel line so timing stays in sync.
 *
 * Requires root, and Android 10+ for `input motionevent` (curved strokes).
 * Curve smoothness is limited by how fast `input` runs (see minStepMs).
 */
class ShellTouchInjector : TouchInjector {
    private val process: Process = ProcessBuilder("su").redirectErrorStream(true).start()
    private val writer = process.outputStream.bufferedWriter()
    private val reader = process.inputStream.bufferedReader()
    private val lock = Mutex()

    override val minStepMs: Int = 40

    private suspend fun sh(cmd: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            writer.write("$cmd\necho $DONE\n")
            writer.flush()
            while (true) {
                val line = reader.readLine() ?: throw IOException("root shell closed (was root granted?)")
                if (line == DONE) break
            }
        }
    }

    override suspend fun tap(x: Int, y: Int) = sh("input touchscreen tap $x $y")

    // Sent point by point so that Stop can interrupt a long hold or swipe.
    override suspend fun hold(x: Int, y: Int, durationMs: Int) = swipe(x, y, x, y, durationMs)

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int) =
        stroke(
            Curves.line(
                Point(x1.toFloat(), y1.toFloat()),
                Point(x2.toFloat(), y2.toFloat()),
                maxOf(2, Curves.steps(durationMs, minStepMs))
            ),
            durationMs
        )

    override suspend fun stroke(points: List<Point>, durationMs: Int) {
        require(points.size >= 2) { "stroke needs at least 2 points" }
        val startNs = System.nanoTime()
        var last = points.first()
        try {
            sh("input touchscreen motionevent DOWN ${last.x.roundToInt()} ${last.y.roundToInt()}")
            for (i in 1 until points.size) {
                val targetMs = durationMs.toLong() * i / (points.size - 1)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                if (targetMs > elapsedMs) delay(targetMs - elapsedMs)
                last = points[i]
                sh("input touchscreen motionevent MOVE ${last.x.roundToInt()} ${last.y.roundToInt()}")
            }
        } finally {
            // Always lift the finger, even if the script was stopped mid-gesture.
            withContext(NonCancellable) {
                sh("input touchscreen motionevent UP ${last.x.roundToInt()} ${last.y.roundToInt()}")
            }
        }
    }

    override suspend fun key(code: Int) = sh("input keyevent $code")

    override suspend fun typeText(text: String) {
        // `input text` wants %s for spaces; single quotes keep the shell from touching the rest
        val safe = text.replace("'", "'\\''").replace(" ", "%s")
        sh("input text '$safe'")
    }

    override fun close() {
        runCatching {
            writer.write("exit\n")
            writer.flush()
        }
        process.destroy()
    }

    private companion object {
        const val DONE = "__ac_done__"
    }
}
