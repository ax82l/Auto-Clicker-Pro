package com.autoclick.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.autoclick.core.Bench
import com.autoclick.core.Evdev
import com.autoclick.core.GestureRecord
import com.autoclick.core.KernelAbi
import com.autoclick.core.Metric
import com.autoclick.core.RunTrace
import com.autoclick.core.TouchDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Runs test scripts through the normal runner on a full-screen surface that records the
 * touches as any app would receive them, then grades the result.
 */
class BenchmarkActivity : Activity() {

    private class Touch(val action: Int, val pointer: Int, val x: Float, val y: Float, val ms: Double)

    private class Run(val touches: List<Touch>, val gestures: List<GestureRecord>) {
        val downs get() = touches.filter { it.action == MotionEvent.ACTION_DOWN }
        val ups get() = touches.filter { it.action == MotionEvent.ACTION_UP }
    }

    private val scope = CoroutineScope(Dispatchers.Main)
    private var job: Job? = null
    private val touches = ArrayList<Touch>()
    private val gestures = ArrayList<GestureRecord>()
    private val visionNotes = ArrayList<String>()
    private lateinit var status: TextView
    private lateinit var surface: Surface
    private lateinit var stopBtn: Button

    private inner class Surface(context: Context) : View(context) {
        var pattern: Bitmap? = null
        var patternX = 0f
        var patternY = 0f

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.BLACK)
            pattern?.let { canvas.drawBitmap(it, patternX, patternY, Paint()) }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val dx = e.rawX - e.x
            val dy = e.rawY - e.y
            val time = if (Build.VERSION.SDK_INT >= 34) e.eventTimeNanos / 1e6 else e.eventTime.toDouble()
            val action = e.actionMasked
            if (action == MotionEvent.ACTION_MOVE) {
                for (i in 0 until e.pointerCount) {
                    for (h in 0 until e.historySize) {
                        touches.add(
                            Touch(
                                action, e.getPointerId(i), e.getHistoricalX(i, h) + dx,
                                e.getHistoricalY(i, h) + dy, e.getHistoricalEventTime(h).toDouble()
                            )
                        )
                    }
                    touches.add(Touch(action, e.getPointerId(i), e.getX(i) + dx, e.getY(i) + dy, time))
                }
            } else {
                val i = e.actionIndex
                touches.add(Touch(action, e.getPointerId(i), e.getX(i) + dx, e.getY(i) + dy, time))
            }
            return true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        surface = Surface(this)
        root.addView(surface)
        status = TextView(this)
        status.setTextColor(Color.WHITE)
        status.gravity = Gravity.CENTER_HORIZONTAL
        status.setPadding(0, 90, 0, 0)
        status.text = "The test touches this screen only. Do not touch it while it runs."
        root.addView(status)
        stopBtn = Button(this)
        stopBtn.text = "Start"
        stopBtn.setOnClickListener { if (job?.isActive == true) abort() else begin() }
        val lp = FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        lp.bottomMargin = 80
        root.addView(stopBtn, lp) // no test touches the bottom quarter of the screen
        setContentView(root)
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    /** Injected touches must never reach another app. */
    override fun onPause() {
        super.onPause()
        if (job?.isActive == true) abort()
    }

    override fun onDestroy() {
        super.onDestroy()
        ScriptRunner.benchTrace = null
        scope.cancel()
    }

    private fun abort() {
        job?.cancel()
        ScriptRunner.stop()
        ScriptRunner.benchTrace = null
        status.text = "Stopped"
        stopBtn.text = "Start"
    }

    private fun begin() {
        stopService(Intent(this, OverlayService::class.java))
        stopBtn.text = "Stop"
        job = scope.launch {
            ScriptRunner.benchTrace = object : RunTrace {
                override fun detail(line: Int, text: Any) {
                    val s = text.toString()
                    if (s.startsWith("find ")) surface.post { visionNotes.add(s) }
                }

                override fun gesture(record: GestureRecord) {
                    synchronized(gestures) { gestures.add(record) }
                }
            }
            val metrics = ArrayList<Metric>()
            val notes = ArrayList<String>()
            try {
                for (s in 3 downTo 1) {
                    status.text = "Starting in $s…"
                    delay(1000)
                }
                suite(metrics, notes)
                finishReport(metrics, notes)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = "Benchmark failed: ${e.message}"
            } finally {
                ScriptRunner.benchTrace = null
                TemplateStore.delete(this@BenchmarkActivity, TEMPLATE)
                stopBtn.text = "Start"
            }
        }
    }

    private suspend fun runScript(title: String, script: String, stopAfterMs: Long = -1): Run? {
        status.text = title
        touches.clear()
        synchronized(gestures) { gestures.clear() }
        delay(200)
        if (!ScriptRunner.start(this, script, 0)) return null
        if (stopAfterMs >= 0) {
            delay(stopAfterMs)
            stopRequestedMs = SystemClock.uptimeMillis().toDouble()
            ScriptRunner.stop()
        }
        while (ScriptRunner.running) delay(20)
        delay(300) // let the last events arrive
        return Run(touches.toList(), synchronized(gestures) { gestures.toList() })
    }

    private var stopRequestedMs = 0.0

    private suspend fun suite(metrics: MutableList<Metric>, notes: MutableList<String>) {
        val at = IntArray(2)
        surface.getLocationOnScreen(at)
        val w = surface.width
        val h = surface.height
        val cx = at[0] + w / 2
        val cy = at[1] + h / 3
        fun add(id: String, name: String, value: Double, unit: String = "ms") {
            metrics.add(Metric(id, name, value, unit))
        }

        notes.add(withContext(Dispatchers.IO) { probe() })

        runScript("T1: taps", "repeat 200\n tap $cx $cy\n wait 170\nend")?.let { r ->
            add("t1_lost", "T1 lost taps", (200 - r.downs.size).toDouble(), "taps")
            if (r.downs.size == r.gestures.size) {
                val latency = r.downs.indices.map { r.downs[it].ms - r.gestures[it].startNs / 1e6 }
                add("t1_latency_p95", "T1 send-to-arrival p95", Bench.percentile(latency, 95))
            }
        }

        val gaps = listOf(20, 40, 60, 80, 120)
        val t2 = gaps.joinToString("") { g -> "repeat 10\n tap $cx $cy\n wait $g\nend\n" }
        runScript("T2: rapid taps", t2)?.let { r ->
            add("t2_lost", "T2 lost taps", (50 - r.downs.size).toDouble(), "taps")
            if (r.downs.size == 50) {
                val errors = (0 until 49).map { abs(r.downs[it + 1].ms - r.downs[it].ms - (30 + gaps[it / 10])) }
                add("t2_gap_p95", "T2 tap spacing error p95", Bench.percentile(errors, 95))
            }
            val waits = r.gestures.zipWithNext().mapIndexed { i, (a, b) ->
                abs((b.startNs - a.endNs) / 1e6 - gaps[i / 10])
            }
            add("t6_wait_p95", "T6 wait overshoot p95", Bench.percentile(waits, 95))
        }

        val holds = listOf(50, 100, 500, 2000)
        runScript("T3: holds", holds.joinToString("") { "hold $cx $cy $it\nwait 200\n" })?.let { r ->
            if (r.downs.size == 4 && r.ups.size == 4) {
                add("t3_hold_p95", "T3 hold length error", Bench.maxAbs((0..3).map { r.ups[it].ms - r.downs[it].ms - holds[it] }))
            }
        }

        runScript("T4: swipe", "swipe ${at[0] + w / 4} $cy ${at[0] + 3 * w / 4} $cy 800")?.let { r ->
            val moves = r.touches.filter { it.action == MotionEvent.ACTION_MOVE }
            if (moves.size > 1) {
                add("t4_path_max", "T4 distance from path", moves.maxOf { abs(it.y - cy).toDouble() }, "px")
                add("t4_interval_p95", "T4 sample interval p95", Bench.percentile(moves.zipWithNext { a, b -> b.ms - a.ms }, 95))
            } else {
                notes.add("T4: the swipe arrived without movement")
            }
        }

        runScript("T5: pinch", "repeat 5\n pinch $cx $cy 100 300 300\n wait 200\nend")?.let { r ->
            val first = r.downs
            val second = r.touches.filter { it.action == MotionEvent.ACTION_POINTER_DOWN }
            if (first.size == 5 && second.size == 5) {
                add("t5_skew_max", "T5 finger start skew", Bench.maxAbs((0..4).map { second[it].ms - first[it].ms }))
            } else {
                notes.add("T5: multi-touch did not arrive (needs raw mode)")
            }
        }

        runScript("T7: stop", "hold $cx $cy 8000", stopAfterMs = 1000)?.let { r ->
            r.ups.lastOrNull()?.let { add("t7_stop_ms", "T7 stop latency", it.ms - stopRequestedMs) }
                ?: notes.add("T7: the finger was never lifted")
        }

        // T8: a random pattern on screen is the template; the script taps where it found it
        val size = 64
        val rnd = Random(7)
        val colors = IntArray(64) { Color.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)) }
        val pattern = Bitmap.createBitmap(
            IntArray(size * size) { colors[(it / size / 8) * 8 + it % size / 8] },
            size, size, Bitmap.Config.ARGB_8888
        )
        surface.pattern = pattern
        surface.patternX = w / 3f
        surface.patternY = h / 2f
        surface.invalidate()
        TemplateStore.save(this, TEMPLATE, pattern)
        visionNotes.clear()
        val area = "area ${at[0]} ${at[1] + h / 3} $w ${h / 3}"
        val find = "repeat 5\n if find $TEMPLATE sim 90 $area\n  tap \$found_x \$found_y\n end\n wait 300\nend"
        runScript("T8: image search", find)?.let { r ->
            add("t8_missed", "T8 searches that failed", (5 - r.downs.size).toDouble(), "")
            val tx = at[0] + surface.patternX + size / 2
            val ty = at[1] + surface.patternY + size / 2
            r.downs.maxOfOrNull { hypot(it.x - tx, it.y - ty).toDouble() }
                ?.let { add("t8_error_px", "T8 position error", it, "px") }
        }
        val totals = visionNotes.mapNotNull { Regex("total (\\d+) ms").find(it)?.groupValues?.get(1)?.toDouble() }
        if (totals.isNotEmpty()) add("t8_total_ms", "T8 search time median", Bench.percentile(totals, 50))
        visionNotes.lastOrNull()?.let { notes.add(it) }
        surface.pattern = null
        surface.invalidate()

        replay(cx, cy, metrics, notes)

        status.text = "T12: command cost"
        val start = SystemClock.elapsedRealtimeNanos()
        runScript("T12: command cost", "set n 0\nrepeat 500\n add n 1\nend")?.let {
            // the fixed start-up and settle delays are subtracted
            val us = ((SystemClock.elapsedRealtimeNanos() - start) / 1000 - 500_000) / 500.0
            add("t12_command_us", "T12 loop pass (includes 1 ms yield)", us.coerceAtLeast(0.0), "µs")
        }
    }

    /** T10: replay a generated recording and compare arrival times with its timeline. */
    private suspend fun replay(cx: Int, cy: Int, metrics: MutableList<Metric>, notes: MutableList<String>) {
        val device = withContext(Dispatchers.IO) { touchDevice() } ?: run {
            notes.add("T10 skipped: touchscreen not found (root?)")
            return
        }
        if (ScriptStore(this).compatMode) {
            notes.add("T10 skipped: compat mode cannot replay recordings")
            return
        }
        val screen = ScreenUtil.info(this)
        val (rx, ry) = Evdev.toRaw(cx.toFloat(), cy.toFloat(), screen, device)
        val script = StringBuilder("trace speed 100 panel ${device.maxX} ${device.maxY} screen ")
        script.append("${screen.width} ${screen.height} ${screen.rotation}\n")
        val downs = ArrayList<Long>()
        var t = 0L
        val gaps = listOf(20, 40, 60, 80, 120, 500)
        val presses = listOf(50, 90, 150, 400)
        var i = 0
        while (t < 60_000_000L) {
            downs.add(t)
            script.append("$t 0 D $rx $ry\n")
            t += presses[i % 4] * 1000L
            script.append("$t 0 U $rx $ry\n")
            t += gaps[i % 6] * 1000L
            i++
        }
        script.append("end")
        runScript("T10: 60 s replay", script.toString())?.let { r ->
            if (r.downs.size != downs.size) {
                notes.add("T10: ${downs.size} presses sent, ${r.downs.size} arrived")
                return
            }
            val errors = downs.indices.map { (r.downs[it].ms - r.downs[0].ms) - downs[it] / 1000.0 }
            metrics.add(Metric("t10_error_p95", "T10 replay timing error p95", Bench.percentile(errors.map { abs(it) }, 95), "ms"))
            metrics.add(Metric("t10_drift", "T10 drift after 60 s", abs(errors.last()), "ms"))
        }
    }

    private fun touchDevice(): TouchDevice? = try {
        val p = ProcessBuilder("su", "-c", "getevent -p").redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor()
        Evdev.pickTouchscreen(Evdev.parseDevices(text))
    } catch (e: Exception) {
        null
    }

    private fun probe(): String {
        val d = touchDevice()
        val s = ScreenUtil.info(this)
        return "T13: Android ${Build.VERSION.RELEASE}, kernel 64-bit ${KernelAbi.is64Bit(android.os.Process.is64Bit())}, " +
            "process 64-bit ${android.os.Process.is64Bit()}, screen ${s.width}x${s.height} rot ${s.rotation}, " +
            "touch ${d?.path} ${d?.maxX}x${d?.maxY} slots ${d?.maxSlot?.plus(1)}, compat ${ScriptStore(this).compatMode}"
    }

    private fun finishReport(metrics: List<Metric>, notes: List<String>) {
        val dir = File(filesDir, "benchmarks").apply { mkdirs() }
        val last = File(dir, "last.txt")
        val previous = if (!last.exists()) emptyMap() else last.readLines().mapNotNull {
            val parts = it.split("=")
            parts.getOrNull(1)?.toDoubleOrNull()?.let { v -> parts[0] to v }
        }.toMap()
        val text = Bench.report(metrics, previous, notes, ScriptStore(this).compatMode)
        val name = "bench_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        File(dir, "$name.md").writeText(text)
        File(dir, "$name.json").writeText(Bench.json(metrics))
        last.writeText(metrics.joinToString("\n") { "${it.id}=${it.value}" })
        status.text = "Done"

        val view = TextView(this)
        view.text = text
        view.setPadding(32, 16, 32, 16)
        view.setTextIsSelectable(true)
        AlertDialog.Builder(this)
            .setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("benchmark", text))
            }
            .setNegativeButton("Share") { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, "Share report"))
            }
            .show()
    }

    private companion object {
        const val TEMPLATE = "bench_tpl"
    }
}
