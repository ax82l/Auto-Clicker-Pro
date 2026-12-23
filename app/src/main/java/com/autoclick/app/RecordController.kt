package com.autoclick.app

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import com.autoclick.core.Evdev
import com.autoclick.core.KernelAbi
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
    private var catPid: Int? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var precise = true

    /** Returns an error message, or null when recording has started. */
    @Synchronized
    fun start(ctx: Context, panel: () -> Rect?, tap: Pair<Int, Int>?): String? {
        if (recording) return "Already recording"
        if (ScriptRunner.running) return "Stop the script first"
        return try {
            val listing = run("getevent -p")
            val dev = Evdev.pickTouchscreen(Evdev.parseDevices(listing))
                ?: return "No multi-touch screen with slots found (is root granted?)"
            if (!Regex("^/dev/input/event\\d+$").matches(dev.path)) return "Unexpected touch device path"

            val app = ctx.applicationContext
            val is64 = KernelAbi.is64Bit(android.os.Process.is64Bit())
            val rec = TouchRecorder(dev, ScreenUtil.info(app), is64)
            rec.startsOnPanel = { x, y -> panel()?.contains(x, y) == true }
            tap?.let { rec.seed(it.first, it.second) }
            val period = Vsync.periodUs(app)
            android.view.Choreographer.getInstance().postFrameCallback { ns ->
                val toEventClock = System.currentTimeMillis() * 1000 - System.nanoTime() / 1000
                synchronized(rec) { rec.vsync = (ns / 1000 + toEventClock) to period }
            }
            // the shell prints its pid and becomes `cat`, so exactly that process can be killed
            val p = ProcessBuilder("su", "-c", "echo $$; exec cat ${dev.path}").start()
            val input = p.inputStream
            val pid = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0 || c == '\n'.code) break
                pid.append(c.toChar())
            }
            val t = Thread {
                val buf = ByteArray(4096)
                try {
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

            val dm = app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId != Display.DEFAULT_DISPLAY) return
                    synchronized(rec) { rec.onScreenChanged(ScreenUtil.info(app)) }
                }
            }
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))

            displayListener = listener
            catPid = pid.toString().trim().toIntOrNull()
            precise = ScriptStore(app).preciseRecord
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
     * Stops recording and saves the result as a new script. A touch that starts inside one of
     * [ignore] (the floating panel) is left out. Returns the new script's name, or null if
     * nothing was recorded.
     */
    @Synchronized
    fun stop(ctx: Context, ignore: List<Rect>): String? {
        if (!recording) return null
        recording = false
        val app = ctx.applicationContext
        displayListener?.let {
            (app.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it)
        }
        catPid?.let { runCatching { run("kill $it") } }
        reader?.join(1000) // read what is still in the pipe
        process?.destroy()
        reader?.join(200)
        val rec = recorder
        displayListener = null
        catPid = null
        process = null
        reader = null
        recorder = null
        if (rec == null) return null

        val skip = { x: Int, y: Int -> ignore.any { it.contains(x, y) } }
        val text = synchronized(rec) {
            if (precise) {
                rec.toTrace(skip)?.let { trace ->
                    buildString {
                        append("# precise recording\ntrace speed 100 ").append(trace.header()).append('\n')
                        trace.events.forEach { append("  ").append(it.toLine()).append('\n') }
                        append("end\n")
                    }
                } ?: ""
            } else {
                val body = rec.toScript(skip)
                val note = if (rec.lostStagger) {
                    "# note: fingers in 'multi' start together here; use precise mode to keep their delays\n"
                } else ""
                if (body.isBlank()) "" else "# recorded touches\n$note$body"
            }
        }
        if (text.isEmpty()) return null

        val store = ScriptStore(app)
        val prefix = if (precise) "trace_" else "recording_"
        val name = prefix + SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        store.write(name, text)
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
    /** Takes a root screenshot into the cache. Blocking; returns the file or null. */
    fun takeShot(ctx: Context): File? {
        val png = Screenshots.takePng() ?: return null
        return File(ctx.cacheDir, "capture.png").apply { writeBytes(png) }
    }

    /** Opens the template capture screen on a screenshot. */
    fun open(ctx: Context, shot: File) {
        val i = Intent(ctx, TemplateCaptureActivity::class.java)
        i.putExtra(TemplateCaptureActivity.EXTRA_SHOT, shot.absolutePath)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
    }

    /** Both steps. Blocking: call it from a background thread. Returns an error message or null. */
    fun captureAndOpen(ctx: Context): String? {
        val shot = takeShot(ctx) ?: return "Screenshot failed (is root granted?)"
        open(ctx, shot)
        return null
    }
}
