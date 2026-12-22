package com.autoclick.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Reads the color (0xRRGGBB) of a screen pixel. */
interface PixelReader {
    suspend fun colorAt(x: Int, y: Int): Int

    /** Input was injected: the next check needs a new screenshot. */
    fun invalidate() {}
}

/**
 * Parses the raw output of `screencap` (no -p): a small header with width, height and
 * format as little-endian ints (its size varies by Android version), then RGBA_8888 pixels.
 * The header size is derived from the total length, so both layouts work.
 */
object ScreenFrame {
    fun pixel(bytes: ByteArray, x: Int, y: Int): Int {
        require(bytes.size >= 12) { "screencap data is too short" }
        val w = le32(bytes, 0)
        val h = le32(bytes, 4)
        require(w > 0 && h > 0) { "screencap header is invalid" }
        val header = bytes.size - w * h * 4
        require(header in 12..64) { "unsupported screencap format (wide color or HDR?)" }
        require(x in 0 until w && y in 0 until h) { "pixel ($x, $y) is outside the screen ($w x $h)" }
        val o = header + (y * w + x) * 4
        val r = bytes[o].toInt() and 0xFF
        val g = bytes[o + 1].toInt() and 0xFF
        val b = bytes[o + 2].toInt() and 0xFF
        return (r shl 16) or (g shl 8) or b
    }

    /** Decodes the whole screencap output into a [Frame] (used by image and color search). */
    fun toFrame(bytes: ByteArray): Frame {
        require(bytes.size >= 12) { "screencap data is too short" }
        val w = le32(bytes, 0)
        val h = le32(bytes, 4)
        require(w > 0 && h > 0) { "screencap header is invalid" }
        val header = bytes.size - w * h * 4
        require(header in 12..64) { "unsupported screencap format (wide color or HDR?)" }
        val rgb = IntArray(w * h)
        var o = header
        for (i in rgb.indices) {
            rgb[i] = ((bytes[o].toInt() and 0xFF) shl 16) or
                ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                (bytes[o + 2].toInt() and 0xFF)
            o += 4
        }
        return Frame(w, h, rgb)
    }

    /**
     * Decodes only [area] (x, y, width, height; null = everything). Returns the pixels and the
     * area's top-left corner, or null when the area is outside the screen.
     */
    fun toFrame(bytes: ByteArray, area: IntArray?): Triple<Frame, Int, Int>? {
        require(bytes.size >= 12) { "screencap data is too short" }
        val w = le32(bytes, 0)
        val h = le32(bytes, 4)
        require(w > 0 && h > 0) { "screencap header is invalid" }
        val header = bytes.size - w * h * 4
        require(header in 12..64) { "unsupported screencap format (wide color or HDR?)" }
        val x = (area?.get(0) ?: 0).coerceIn(0, w)
        val y = (area?.get(1) ?: 0).coerceIn(0, h)
        val cw = minOf(area?.get(2) ?: w, w - x)
        val ch = minOf(area?.get(3) ?: h, h - y)
        if (cw <= 0 || ch <= 0) return null
        val rgb = IntArray(cw * ch)
        var i = 0
        for (j in 0 until ch) {
            var o = header + ((y + j) * w + x) * 4
            for (k in 0 until cw) {
                rgb[i++] = ((bytes[o].toInt() and 0xFF) shl 16) or
                    ((bytes[o + 1].toInt() and 0xFF) shl 8) or
                    (bytes[o + 2].toInt() and 0xFF)
                o += 4
            }
        }
        return Triple(Frame(cw, ch, rgb), x, y)
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
}

/**
 * Screenshots through one long-lived root shell, so no new process is started per check.
 * A frame is reused only for a moment and only while no input was injected.
 */
class ShellPixelReader : PixelReader {
    private var cache: ByteArray? = null
    private var cachedAt = 0L
    @Volatile private var stale = true
    private var shell: Process? = null
    private var header = 0
    private var buffer = ByteArray(0)

    override fun invalidate() {
        stale = true
    }

    override suspend fun colorAt(x: Int, y: Int): Int {
        val job = currentCoroutineContext()
        return withContext(Dispatchers.IO) { ScreenFrame.pixel(frame { job.ensureActive() }, x, y) }
    }

    /** Raw screencap bytes. [check] throws to cancel a capture in progress. */
    @Synchronized
    fun frame(check: () -> Unit = {}): ByteArray {
        val now = System.nanoTime()
        cache?.let { if (!stale && now - cachedAt < CACHE_NS) return it }
        stale = false
        val bytes = try {
            if (header == 0) oneShot() else persistent(check)
        } catch (e: IOException) {
            closeShell()
            oneShot()
        } catch (e: RuntimeException) {
            closeShell() // cancelled half way: the pipe is out of sync
            stale = true
            throw e
        }
        cache = bytes
        cachedAt = System.nanoTime()
        return bytes
    }

    /** A normal capture; also tells how long the header is on this Android version. */
    private fun oneShot(): ByteArray {
        val p = ProcessBuilder("su", "-c", "screencap").start()
        val bytes = p.inputStream.readBytes()
        p.waitFor()
        if (bytes.size < 12) throw IOException("screencap returned no data (was root granted?)")
        val size = bytes.size - le(bytes, 0).toLong() * le(bytes, 4) * 4
        header = if (size == 12L || size == 16L) size.toInt() else 0
        return bytes
    }

    private fun persistent(check: () -> Unit): ByteArray {
        val p = shell ?: ProcessBuilder("su").start().also { shell = it }
        p.outputStream.write("screencap 2>/dev/null\n".toByteArray())
        p.outputStream.flush()
        val head = ByteArray(8)
        readFully(p, head, 0, 8, check)
        val w = le(head, 0)
        val h = le(head, 4)
        if (w !in 1..10_000 || h !in 1..10_000) throw IOException("bad screencap header")
        val total = header + w * h * 4
        if (buffer.size != total) buffer = ByteArray(total)
        head.copyInto(buffer)
        readFully(p, buffer, 8, total - 8, check)
        return buffer
    }

    private fun readFully(p: Process, into: ByteArray, from: Int, count: Int, check: () -> Unit) {
        val input = p.inputStream
        var done = 0
        val deadline = System.nanoTime() + TIMEOUT_NS
        while (done < count) {
            check()
            val ready = input.available()
            if (ready > 0) {
                val n = input.read(into, from + done, minOf(ready, count - done, CHUNK))
                if (n < 0) throw IOException("root shell closed")
                done += n
            } else {
                if (System.nanoTime() > deadline) throw IOException("screencap timed out")
                Thread.sleep(1)
            }
        }
    }

    private fun closeShell() {
        shell?.destroy()
        shell = null
    }

    private fun le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private companion object {
        const val CACHE_NS = 150_000_000L
        const val TIMEOUT_NS = 3_000_000_000L
        const val CHUNK = 256 * 1024
    }
}
