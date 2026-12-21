package com.autoclick.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** Reads the color (0xRRGGBB) of a screen pixel. */
interface PixelReader {
    suspend fun colorAt(x: Int, y: Int): Int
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

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
}

/** Takes a root screenshot per check (cached briefly so several checks in a row stay fast). */
class ShellPixelReader : PixelReader {
    private var cache: ByteArray? = null
    private var cachedAt = 0L

    override suspend fun colorAt(x: Int, y: Int): Int =
        withContext(Dispatchers.IO) { ScreenFrame.pixel(frame(), x, y) }

    /** Raw screencap bytes (cached for a moment so several checks in a row stay fast). */
    @Synchronized
    fun frame(): ByteArray {
        val now = System.currentTimeMillis()
        cache?.let { if (now - cachedAt < CACHE_MS) return it }
        val p = ProcessBuilder("su", "-c", "screencap").start()
        val bytes = p.inputStream.readBytes()
        p.waitFor()
        if (bytes.size < 12) throw IOException("screencap returned no data (was root granted?)")
        cache = bytes
        cachedAt = System.currentTimeMillis()
        return bytes
    }

    private companion object {
        const val CACHE_MS = 150L
    }
}
