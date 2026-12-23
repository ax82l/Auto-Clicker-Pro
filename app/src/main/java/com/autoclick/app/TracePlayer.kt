package com.autoclick.app

import android.content.Context
import com.autoclick.core.DirectPlayer
import com.autoclick.core.Ev
import com.autoclick.core.Evdev
import com.autoclick.core.PlayFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * Replay inside a root process (`app_process`): events go straight to the touch device.
 * Closing its stdin stops it, and it lifts any finger still down.
 */
object TracePlayer {
    @JvmStatic
    fun main(args: Array<String>) {
        val wide = args[2] == "1"
        val frames = DataInputStream(File(args[1]).inputStream().buffered()).use { input ->
            List(input.readInt()) {
                val at = input.readLong()
                val mask = input.readInt()
                val bytes = ByteArray(input.readInt())
                input.readFully(bytes)
                Triple(at, mask, bytes)
            }
        }
        val out = FileOutputStream(args[0])
        val stop = AtomicBoolean(false)
        thread(isDaemon = true) {
            runCatching { System.`in`.read() }
            stop.set(true)
        }
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val late = LongArray(frames.size)
        var n = 0
        var mask = 0
        println("START")
        try {
            var t0 = System.nanoTime() + 20_000_000L
            val ref = args[3].toLong()
            val period = args[4].toLong()
            // start at the same point of the screen refresh as the recording did
            if (period > 0) t0 += ((ref + args[5].toLong() - t0) % period + period) % period
            for ((at, down, bytes) in frames) {
                val target = t0 + at
                while (!stop.get()) {
                    val left = target - System.nanoTime()
                    if (left <= 2_000_000L) break
                    LockSupport.parkNanos(minOf(left - 2_000_000L, 5_000_000L))
                }
                while (!stop.get() && System.nanoTime() < target) Unit
                if (stop.get()) break
                mask = mask or down
                out.write(bytes)
                mask = down
                late[n++] = System.nanoTime() - target // measured after the write
            }
        } finally {
            if (mask != 0) {
                val lift = ArrayList<Ev>()
                for (s in 0 until 32) if (mask and (1 shl s) != 0) {
                    lift.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_SLOT, s))
                    lift.add(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1))
                }
                lift.add(Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 0))
                lift.add(Evdev.SYN)
                out.write(Evdev.encode(lift, wide))
            }
            out.close()
        }
        val done = late.copyOf(n).apply { sort() }
        if (n > 0) {
            println("STATS direct, frames $n, late us: median ${done[n / 2] / 1000}, " +
                "p95 ${done[(n - 1) * 95 / 100] / 1000}, max ${done[n - 1] / 1000}")
        }
    }

    fun create(ctx: Context): DirectPlayer {
        val apk = ctx.packageCodePath
        val file = File(ctx.cacheDir, "frames.bin")
        return DirectPlayer { device, frames, wide, phaseUs ->
            val ref = if (phaseUs >= 0) Vsync.next() else 0L
            val period = if (phaseUs >= 0) Vsync.periodUs(ctx) * 1000 else 0L
            withContext(Dispatchers.IO) {
                write(file, frames, wide)
                val cmd = "CLASSPATH='$apk' exec app_process /system/bin " +
                    "${TracePlayer::class.java.name} $device '${file.absolutePath}' ${if (wide) 1 else 0} $ref $period ${maxOf(0L, phaseUs) * 1000}"
                val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                try {
                    while (p.isAlive) delay(20)
                    val text = p.inputStream.bufferedReader().readText()
                    val stats = text.lineSequence().firstOrNull { it.startsWith("STATS ") }
                    when {
                        stats != null -> stats.removePrefix("STATS ")
                        "START" !in text -> null // never began: safe to use the pipe instead
                        else -> throw IllegalStateException("replay failed: ${text.takeLast(200)}")
                    }
                } finally {
                    runCatching { p.outputStream.close() } // asks the player to stop
                    runCatching { p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS) }
                    p.destroy()
                }
            }
        }
    }

    private fun write(file: File, frames: List<PlayFrame>, wide: Boolean) {
        DataOutputStream(file.outputStream().buffered()).use { o ->
            o.writeInt(frames.size)
            for (f in frames) {
                val bytes = Evdev.encode(f.events, wide)
                o.writeLong(f.atNs)
                o.writeInt(f.downMask)
                o.writeInt(bytes.size)
                o.write(bytes)
            }
        }
    }
}
