package com.autoclick.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.autoclick.core.Detail
import com.autoclick.core.Frame
import com.autoclick.core.RunTrace
import com.autoclick.core.ImageFinder
import com.autoclick.core.ScreenFrame
import com.autoclick.core.ShellPixelReader
import com.autoclick.core.TemplateMatcher
import com.autoclick.core.TextReader
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Saved template images (PNG files) used by 'find'. */
object TemplateStore {
    private val cache = HashMap<String, Pair<Long, Frame>>()

    private fun dir(ctx: Context): File = File(ctx.filesDir, "templates").apply { mkdirs() }

    fun clean(name: String): String =
        name.trim().removeSuffix(".png").replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "template" }

    private fun file(ctx: Context, name: String) = File(dir(ctx), clean(name) + ".png")

    fun names(ctx: Context): List<String> =
        dir(ctx).listFiles()
            ?.filter { it.isFile && it.extension == "png" }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?: emptyList()

    fun save(ctx: Context, name: String, bitmap: Bitmap) {
        file(ctx, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    fun delete(ctx: Context, name: String) {
        file(ctx, name).delete()
    }

    /** The template as pixels, or null if it does not exist. Decoded images are cached. */
    @Synchronized
    fun load(ctx: Context, name: String): Frame? {
        val f = file(ctx, name)
        if (!f.exists()) return null
        val cached = cache[f.absolutePath]
        if (cached != null && cached.first == f.lastModified()) return cached.second
        val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return null
        val frame = toFrame(bmp)
        cache[f.absolutePath] = f.lastModified() to frame
        return frame
    }

    fun toFrame(bmp: Bitmap): Frame {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) px[i] = px[i] and 0xFFFFFF
        return Frame(w, h, px)
    }
}

object Screenshots {
    /** Takes a screenshot with root and returns it as PNG bytes (null if that failed). */
    fun takePng(): ByteArray? =
        try {
            val p = ProcessBuilder("su", "-c", "screencap -p").start()
            val bytes = p.inputStream.readBytes()
            p.waitFor()
            if (bytes.size > 100) bytes else null
        } catch (e: Exception) {
            null
        }
}

/** Image search, color search and OCR on top of a root screenshot. */
class AndroidVision(
    private val ctx: Context,
    private val screen: ShellPixelReader,
    private val trace: RunTrace? = null
) : ImageFinder, TextReader {

    private suspend fun frame(): Frame =
        withContext(Dispatchers.IO) { ScreenFrame.toFrame(screen.frame()) }

    override suspend fun findImage(name: String, minPercent: Int, area: IntArray?): Pair<Int, Int>? {
        val tpl = TemplateStore.load(ctx, name)
            ?: throw IllegalArgumentException("template '$name' not found (capture it from the menu)")
        val job = currentCoroutineContext()
        return withContext(Dispatchers.IO) {
            val t0 = System.nanoTime()
            val bytes = screen.frame { job.ensureActive() }
            val t1 = System.nanoTime()
            val (f, x, y) = ScreenFrame.toFrame(bytes, area) ?: return@withContext null
            val t2 = System.nanoTime()
            val hit = TemplateMatcher.find(f, tpl, minPercent, null) { job.ensureActive() }
                ?.let { (it.first + x) to (it.second + y) }
            val t3 = System.nanoTime()
            trace?.detail(0, Detail {
                "find \"$name\" ${tpl.width}x${tpl.height} sim$minPercent -> ${hit ?: "not found"} | " +
                    "acquire ${(t1 - t0) / 1_000_000} ms convert ${(t2 - t1) / 1_000_000} ms " +
                    "match ${(t3 - t2) / 1_000_000} ms total ${(t3 - t0) / 1_000_000} ms" +
                    if (area == null) " (tip: add 'area x y w h')" else ""
            })
            hit
        }
    }

    override suspend fun findColor(rgb: Int, tolerance: Int, area: IntArray?): Pair<Int, Int>? {
        val job = currentCoroutineContext()
        return withContext(Dispatchers.IO) {
            val (f, x, y) = ScreenFrame.toFrame(screen.frame { job.ensureActive() }, area)
                ?: return@withContext null
            TemplateMatcher.findColor(f, rgb, tolerance, null)?.let { (it.first + x) to (it.second + y) }
        }
    }

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun readNumber(x: Int, y: Int, w: Int, h: Int): Int? {
        val f = frame()
        val cx = x.coerceIn(0, f.width - 1)
        val cy = y.coerceIn(0, f.height - 1)
        val cw = minOf(w, f.width - cx)
        val ch = minOf(h, f.height - cy)
        if (cw < 1 || ch < 1) return null

        val colors = IntArray(cw * ch)
        for (j in 0 until ch) {
            for (i in 0 until cw) colors[j * cw + i] = 0xFF000000.toInt() or f.rgb[(cy + j) * f.width + cx + i]
        }
        val cropped = Bitmap.createBitmap(colors, cw, ch, Bitmap.Config.ARGB_8888)
        // small digits read much better when enlarged
        val scale = if (ch < 120) 3 else if (ch < 240) 2 else 1
        val bitmap = if (scale > 1) Bitmap.createScaledBitmap(cropped, cw * scale, ch * scale, true) else cropped

        val text = recognize(bitmap)
        val digits = text.replace(Regex("[\\s,.'`]"), "")
        return Regex("-?\\d+").find(digits)?.value?.toIntOrNull()
    }

    private suspend fun recognize(bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { cont.resume(it.text) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
}
