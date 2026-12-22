package com.autoclick.core

import kotlin.math.abs
import kotlin.math.min

/** A decoded image: one 0xRRGGBB int per pixel, row by row. */
class Frame(val width: Int, val height: Int, val rgb: IntArray)

/** Looks for things on the current screen. Areas are x, y, width, height or null for everything. */
interface ImageFinder {
    /** Center of the best match of a saved template with similarity >= [minPercent], or null. */
    suspend fun findImage(name: String, minPercent: Int, area: IntArray?): Pair<Int, Int>?

    /** Center of all pixels close to [rgb] (per channel within [tolerance]), or null. */
    suspend fun findColor(rgb: Int, tolerance: Int, area: IntArray?): Pair<Int, Int>?
}

/** Reads text from the screen (OCR). */
interface TextReader {
    /** The first whole number found in the area, or null. */
    suspend fun readNumber(x: Int, y: Int, w: Int, h: Int): Int?
}

/**
 * Template matching on plain pixel arrays. Similarity is 100 minus the mean absolute
 * difference per color channel (as a percentage of 255), so 100 is an exact match and
 * small differences (compression, animation, slightly different shading) still match at 90.
 * A coarse search on shrunken copies finds a few candidates, then they are refined at full size.
 */
object TemplateMatcher {
    private const val CANDIDATES = 8
    private const val COARSE_MARGIN = 12.0

    fun find(
        screen: Frame,
        tpl: Frame,
        minPercent: Int,
        area: IntArray?,
        check: () -> Unit = {} // throws to cancel a long search
    ): Pair<Int, Int>? {
        val r = clampArea(screen, area) ?: return null
        val ax = r[0]
        val ay = r[1]
        if (tpl.width < 1 || tpl.height < 1 || tpl.width > r[2] || tpl.height > r[3]) return null

        val region = crop(screen, ax, ay, r[2], r[3])
        val maxMad = (100 - minPercent.coerceIn(1, 100)) / 100.0 * 255.0
        val f = (min(tpl.width, tpl.height) / 12).coerceIn(1, 6)

        var bestX = -1
        var bestY = -1
        var bestMad = Double.MAX_VALUE

        fun consider(x: Int, y: Int) {
            if (x < 0 || y < 0 || x + tpl.width > region.width || y + tpl.height > region.height) return
            val m = mad(region, tpl, x, y, min(maxMad, bestMad))
            if (m < bestMad) {
                bestMad = m
                bestX = x
                bestY = y
            }
        }

        if (f == 1) {
            // |sum(region) - sum(template)| per channel is a lower bound of the difference sum
            val sums = Array(3) { integral(region, 16 - 8 * it) }
            val want = IntArray(3) { c -> tpl.rgb.sumOf { (it shr (16 - 8 * c)) and 0xFF } }
            val stride = region.width + 1
            for (y in 0..region.height - tpl.height) {
                check()
                for (x in 0..region.width - tpl.width) {
                    val a = y * stride + x
                    val b = a + tpl.width
                    val c = (y + tpl.height) * stride + x
                    val d = c + tpl.width
                    var bound = 0L
                    for (k in 0..2) {
                        val s = sums[k]
                        bound += abs(s[d] - s[b] - s[c] + s[a] - want[k])
                    }
                    if (bound <= min(maxMad, bestMad) * (tpl.width * tpl.height * 3)) consider(x, y)
                }
            }
        } else {
            val rs = downscale(region, f)

            // coarse search with [ts], whose top-left pixel is at (px, py) inside the template
            fun search(ts: Frame, px: Int, py: Int) {
                if (ts.width > rs.width || ts.height > rs.height) return
                val candX = IntArray(CANDIDATES)
                val candY = IntArray(CANDIDATES)
                val candM = DoubleArray(CANDIDATES) { Double.MAX_VALUE }
                var limit = maxMad + COARSE_MARGIN
                for (v in 0..rs.height - ts.height) {
                    check()
                    for (u in 0..rs.width - ts.width) {
                        val m = mad(rs, ts, u, v, limit)
                        if (m > limit) continue
                        var k = CANDIDATES - 1
                        if (m >= candM[k]) continue
                        while (k > 0 && candM[k - 1] > m) {
                            candM[k] = candM[k - 1]
                            candX[k] = candX[k - 1]
                            candY[k] = candY[k - 1]
                            k--
                        }
                        candM[k] = m
                        candX[k] = u
                        candY[k] = v
                        limit = min(limit, candM[CANDIDATES - 1]) // tighten once the list is full
                    }
                }
                for (k in 0 until CANDIDATES) {
                    check()
                    if (candM[k] == Double.MAX_VALUE) break
                    for (dy in -f..f) {
                        for (dx in -f..f) consider(candX[k] * f - px + dx, candY[k] * f - py + dy)
                    }
                }
            }

            search(smallTemplate(tpl, f), 0, 0)

            // Nothing found: the target may sit between the shrunken grid's cells, which blurs
            // sharp edges differently. Retry with the template shrunk from shifted origins.
            if (bestX < 0) {
                val step = maxOf(1, f / 3)
                for (py in 0 until f step step) {
                    for (px in 0 until f step step) {
                        if ((px == 0 && py == 0) || bestMad == 0.0) continue
                        check()
                        val part = crop(tpl, px, py, tpl.width - px, tpl.height - py)
                        search(downscale(part, f), px, py)
                    }
                }
            }
        }

        if (bestX < 0 || bestMad > maxMad) return null
        return Pair(ax + bestX + tpl.width / 2, ay + bestY + tpl.height / 2)
    }

    /** Center of all matching pixels in the area, or null if there are none. */
    fun findColor(screen: Frame, rgb: Int, tol: Int, area: IntArray?): Pair<Int, Int>? {
        val r = clampArea(screen, area) ?: return null
        var sx = 0L
        var sy = 0L
        var n = 0L
        for (y in r[1] until r[1] + r[3]) {
            for (x in r[0] until r[0] + r[2]) {
                if (close(screen.rgb[y * screen.width + x], rgb, tol)) {
                    sx += x
                    sy += y
                    n++
                }
            }
        }
        return if (n == 0L) null else Pair((sx / n).toInt(), (sy / n).toInt())
    }

    fun close(a: Int, b: Int, tol: Int): Boolean =
        abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= tol &&
            abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= tol &&
            abs((a and 0xFF) - (b and 0xFF)) <= tol

    // ------------------------------------------------------------------

    private val smallCache = java.util.WeakHashMap<Frame, Frame>()

    private fun smallTemplate(tpl: Frame, f: Int): Frame =
        synchronized(smallCache) { smallCache.getOrPut(tpl) { downscale(tpl, f) } }

    private fun integral(f: Frame, shift: Int): IntArray {
        val stride = f.width + 1
        val out = IntArray(stride * (f.height + 1))
        for (y in 0 until f.height) {
            var row = 0
            for (x in 0 until f.width) {
                row += (f.rgb[y * f.width + x] shr shift) and 0xFF
                out[(y + 1) * stride + x + 1] = out[y * stride + x + 1] + row
            }
        }
        return out
    }

    private fun clampArea(f: Frame, area: IntArray?): IntArray? {
        if (area == null) return intArrayOf(0, 0, f.width, f.height)
        val x = area[0].coerceIn(0, f.width)
        val y = area[1].coerceIn(0, f.height)
        val w = min(area[2], f.width - x)
        val h = min(area[3], f.height - y)
        return if (w > 0 && h > 0) intArrayOf(x, y, w, h) else null
    }

    private fun crop(fr: Frame, x: Int, y: Int, w: Int, h: Int): Frame {
        if (x == 0 && y == 0 && w == fr.width && h == fr.height) return fr
        val out = IntArray(w * h)
        for (j in 0 until h) System.arraycopy(fr.rgb, (y + j) * fr.width + x, out, j * w, w)
        return Frame(w, h, out)
    }

    private fun downscale(fr: Frame, f: Int): Frame {
        val w = maxOf(1, fr.width / f)
        val h = maxOf(1, fr.height / f)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0
                var g = 0
                var b = 0
                var n = 0
                for (j in 0 until f) {
                    val yy = y * f + j
                    if (yy >= fr.height) break
                    for (i in 0 until f) {
                        val xx = x * f + i
                        if (xx >= fr.width) break
                        val p = fr.rgb[yy * fr.width + xx]
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                        n++
                    }
                }
                out[y * w + x] = ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Frame(w, h, out)
    }

    /** Mean absolute difference per channel of [t] placed at (x, y) in [f]; MAX_VALUE once it exceeds [limit]. */
    private fun mad(f: Frame, t: Frame, x: Int, y: Int, limit: Double): Double {
        val total = t.width * t.height * 3
        val maxSum = limit * total
        var sum = 0L
        // rows are visited spread out, so a mismatch is found early; the total is the same
        // the step must not divide the height, or some rows would be skipped
        val spread = if (t.height % 7 != 0) 7 else if (t.height % 5 != 0) 5 else if (t.height % 3 != 0) 3 else 1
        for (n in 0 until t.height) {
            val j = (n * spread) % t.height
            var fi = (y + j) * f.width + x
            var ti = j * t.width
            for (i in 0 until t.width) {
                val a = f.rgb[fi++]
                val b = t.rgb[ti++]
                sum += abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
                    abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
                    abs((a and 0xFF) - (b and 0xFF))
            }
            if (sum > maxSum) return Double.MAX_VALUE
        }
        return sum.toDouble() / total
    }
}
