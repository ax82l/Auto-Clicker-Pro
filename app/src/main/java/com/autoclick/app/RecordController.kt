package com.autoclick.app

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import com.autoclick.core.Evdev
import com.autoclick.core.TouchRecorder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records what you do on the touchscreen: a root `cat` reads the touch device, and the
 * recorder turns the events into a script that is saved as a new script when you stop.
 */
object RecordController {
    @Volatile
    var recording = false
        private set

    private var process: Process? = null
    private var reader: Thread? = null
    private var recorder: TouchRecorder? = null

    /** Returns an error message, or null when recording has started. */
    @Synchronized
    fun start(ctx: Context): String? {
        if (recording) return "Already recording"
        return try {
            val listing = run("getevent -p")
            val dev = Evdev.pickTouchscreen(Evdev.parseDevices(listing))
                ?: return "Touchscreen not found (is root granted?)"
            if (!Regex("^/dev/input/event\\d+$").matches(dev.path)) return "Unexpected touch device path"

            val is64 = android.os.Process.is64Bit()
            val rec = TouchRecorder(dev, ScreenUtil.info(ctx), is64)
            val p = ProcessBuilder("su", "-c", "cat ${dev.path}").start()
            val t = Thread {
                val buf = ByteArray(4096)
                try {
                    val input = p.inputStream
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        synchronized(rec) { rec.feed(buf, n) }
                    }
                } catch (e: Exception) {
                    // the process was stopped
                }
            }
            t.isDaemon = true
            t.start()
            process = p
            reader = t
            recorder = rec
            recording = true
            null
        } catch (e: Exception) {
            "Could not start recording: ${e.message}"
        }
    }

    /**
     * Stops recording and saves the result as a new script. [ignoreRect] is the screen area of
     * the recorder's own stop button: a touch that starts there is left out.
     * Returns the new script's name, or null if nothing was recorded.
     */
    @Synchronized
    fun stop(ctx: Context, ignoreRect: Rect?): String? {
        if (!recording) return null
        recording = false
        process?.destroy()
        reader?.join(500)
        val rec = recorder
        process = null
        reader = null
        recorder = null
        if (rec == null) return null

        val ignore: ((Int, Int) -> Boolean)? =
            ignoreRect?.let { r -> { x: Int, y: Int -> r.contains(x, y) } }
        val text = synchronized(rec) { rec.toScript(ignore) }
        if (text.isBlank()) return null

        val store = ScriptStore(ctx)
        val name = "recording_" + SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        store.write(name, "# recorded touches\n$text")
        store.currentName = name
        return name
    }

    private fun run(cmd: String): String {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return text
    }
}

object CaptureFlow {
    /**
     * Takes a root screenshot and opens the template capture screen on it. Blocking: call it from
     * a background thread. Returns an error message or null.
     */
    fun captureAndOpen(ctx: Context): String? {
        val png = Screenshots.takePng() ?: return "Screenshot failed (is root granted?)"
        val file = File(ctx.cacheDir, "capture.png")
        file.writeBytes(png)
        val i = Intent(ctx, TemplateCaptureActivity::class.java)
        i.putExtra(TemplateCaptureActivity.EXTRA_SHOT, file.absolutePath)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return null
    }
}
