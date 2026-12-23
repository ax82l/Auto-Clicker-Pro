package com.autoclick.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.autoclick.core.Progress

/**
 * The floating panel:
 *   ▶/⏹ run or stop the current script    ⏺ record your touches into a new script
 *   📷 screenshot to capture a template     ⚙ open the app
 *   ✥ drag the panel                        ✕ close the panel
 * Lives in a foreground service so Android keeps it alive.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var panel: View? = null
    private var playBtn: View? = null
    private var recBtn: View? = null
    private var shotBtn: View? = null
    private var gearBtn: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var strip: TextView? = null
    private val ui = Handler(Looper.getMainLooper())

    private val runnerListener = object : ScriptRunner.Listener {
        override fun onState(running: Boolean) {
            ui.post { refresh() }
        }

        override fun onProgress(progress: Progress?) {
            ui.post { showProgress(progress) }
        }

        override fun onLog(msg: String) {
            if (msg.startsWith("✖")) {
                ui.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = this
        running = true
        startAsForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        buildPanel()
        ScriptRunner.addListener(runnerListener)
        refresh()
    }

    override fun onDestroy() {
        active = null
        super.onDestroy()
        running = false
        if (RecordController.recording) RecordController.stop(applicationContext, emptyList())
        ScriptRunner.removeListener(runnerListener)
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
        ui.removeCallbacksAndMessages(null)
    }

    // ------------------------------------------------------------------

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Floating panel", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Auto Clicker panel is on")
            .setContentText("Tap to open the app")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildPanel() {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(4), dp(4), dp(4), dp(4))
        col.background = GradientDrawable().apply {
            setColor(0xDD111111.toInt())
            cornerRadius = dp(18).toFloat()
        }

        fun button(icon: String, glyph: String, size: Float, description: String): View {
            val drawable = Icons.get(this, icon, 28)
            val v: View = if (drawable != null) {
                ImageView(this).apply {
                    setImageDrawable(drawable)
                    scaleType = ImageView.ScaleType.CENTER
                }
            } else {
                TextView(this).apply {
                    text = glyph
                    textSize = size
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
            }
            v.contentDescription = description
            v.minimumWidth = dp(46)
            v.minimumHeight = dp(42)
            v.layoutParams = LinearLayout.LayoutParams(dp(46), dp(42))
            v.setOnTouchListener { view, e ->
                if (view.isEnabled) {
                    view.alpha = if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) 0.6f else 1f
                }
                false
            }
            return v
        }

        val play = button("play", "▶", 22f, "Run")
        val rec = button("record", "⏺", 20f, "Record")
        val shot = button("camera", "📷", 18f, "Capture template")
        val gear = button("setting", "⚙", 20f, "Open app")
        val handle = button("move", "✥", 22f, "Move panel")
        val close = button("false", "✕", 15f, "Close panel")
        playBtn = play
        recBtn = rec
        shotBtn = shot
        gearBtn = gear
        (rec as? TextView)?.setTextColor(0xFFFF5252.toInt())
        for (b in listOf(play, rec, shot, gear, handle, close)) col.addView(b)
        val info = TextView(this)
        info.textSize = 10f
        info.setTextColor(Color.WHITE)
        info.gravity = Gravity.CENTER
        info.maxWidth = dp(64)
        info.visibility = View.GONE
        col.addView(info)
        strip = info

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = dp(8)
        lp.y = dp(160)

        play.setOnClickListener { togglePlay() }
        rec.setOnClickListener { toggleRecord() }
        rec.setOnTouchListener { _, e ->
            recordTap = e.rawX.toInt() to e.rawY.toInt()
            false
        }
        shot.setOnClickListener { captureTemplate() }

        gear.setOnClickListener {
            val i = Intent(this, MainActivity::class.java)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(i)
        }

        close.setOnClickListener { stopSelf() }

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    touchX = e.rawX
                    touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - touchX).toInt()
                    lp.y = startY + (e.rawY - touchY).toInt()
                    clamp(col, lp)
                    wm.updateViewLayout(col, lp)
                }
            }
            true
        }

        wm.addView(col, lp)
        panel = col
        panelParams = lp
    }

    /** The panel can never leave the screen. */
    private fun clamp(view: View, lp: WindowManager.LayoutParams) {
        val screen = ScreenUtil.info(this)
        val w = if (view.width > 0) view.width else dp(54)
        val h = if (view.height > 0) view.height else dp(260)
        lp.x = lp.x.coerceIn(0, maxOf(0, screen.width - w))
        lp.y = lp.y.coerceIn(0, maxOf(0, screen.height - h))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val view = panel ?: return
        val lp = panelParams ?: return
        view.post {
            clamp(view, lp)
            wm.updateViewLayout(view, lp)
        }
    }

    private fun showProgress(progress: Progress?) {
        val view = strip ?: return
        view.visibility = if (progress == null) View.GONE else View.VISIBLE
        view.text = progress?.text()?.replace(" · ", "\n") ?: ""
        val col = panel ?: return
        val lp = panelParams ?: return
        col.post {
            if (panel !== col) return@post
            val x = lp.x
            val y = lp.y
            clamp(col, lp)
            if (x != lp.x || y != lp.y) wm.updateViewLayout(col, lp)
        }
    }

    private var recordTap: Pair<Int, Int>? = null

    /** Moves the panel away from the places where a replay puts fingers down. */
    suspend fun clearFor(points: List<com.autoclick.core.Point>) = suspendCoroutine<Unit> { cont ->
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        main.post {
            val col = panel
            val lp = panelParams
            val r = panelRect()
            fun hits(a: Rect) = points.any { a.contains(it.x.toInt(), it.y.toInt()) }
            if (col != null && lp != null && r != null && hits(r)) {
                val s = ScreenUtil.info(this)
                val dx = r.left - lp.x
                val dy = r.top - lp.y
                val maxY = s.height - r.height()
                val free = listOf(0, s.width - r.width())
                    .flatMap { x -> listOf(0, maxY / 2, maxY).map { y -> x to y } }
                    .firstOrNull { (x, y) -> !hits(Rect(x + dx, y + dy, x + dx + r.width(), y + dy + r.height())) }
                if (free != null) {
                    lp.x = free.first
                    lp.y = free.second
                    wm.updateViewLayout(col, lp)
                }
            }
            main.postDelayed({ cont.resume(Unit) }, 150)
        }
    }

    private fun panelRect(): Rect? {
        val view = panel ?: return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
    }

    private fun setIcon(view: View?, icon: String, glyph: String) {
        if (view is ImageView) view.setImageDrawable(Icons.get(this, icon, 28))
        if (view is TextView) view.text = glyph
    }

    private fun enable(view: View?, on: Boolean) {
        view?.isEnabled = on
        view?.alpha = if (on) 1f else 0.35f
    }

    /** While recording only the stop button works; while running, recording is off. */
    private fun refresh() {
        val running = ScriptRunner.running
        val recording = RecordController.recording
        setIcon(playBtn, if (running) "stop" else "play", if (running) "⏹" else "▶")
        setIcon(recBtn, if (recording) "stop" else "record", if (recording) "⏹" else "⏺")
        enable(playBtn, !recording)
        enable(shotBtn, !recording)
        enable(gearBtn, !recording)
        enable(recBtn, recording || !running)
    }

    private fun togglePlay() {
        if (ScriptRunner.running) {
            ScriptRunner.stop()
            return
        }
        val store = ScriptStore(applicationContext)
        val text = if (store.currentName.isNotEmpty()) store.read(store.currentName) else null
        if (text == null) {
            Toast.makeText(this, "No current script. Open the app and save one first.", Toast.LENGTH_LONG).show()
            return
        }
        ScriptRunner.start(this, text, 0)
    }

    private fun toggleRecord() {
        if (RecordController.recording) {
            val name = RecordController.stop(applicationContext, emptyList())
            if (name == null) {
                Toast.makeText(this, "Nothing was recorded", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Saved as '$name'. Open the app to edit it.", Toast.LENGTH_LONG).show()
            }
        } else {
            val error = RecordController.start(applicationContext, ::panelRect, recordTap)
            if (error != null) {
                Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            } else {
                val mode = if (ScriptStore(applicationContext).preciseRecord) "precise" else "simple"
                Toast.makeText(this, "Recording ($mode)… touch the screen, then press stop", Toast.LENGTH_SHORT).show()
            }
        }
        refresh()
    }

    /** Hides the panel for the screenshot only; it must be visible again to open an activity. */
    private fun captureTemplate() {
        panel?.visibility = View.INVISIBLE
        Thread {
            Thread.sleep(300)
            val shot = CaptureFlow.takeShot(applicationContext)
            ui.post {
                panel?.visibility = View.VISIBLE
                if (shot == null) {
                    Toast.makeText(this, "Screenshot failed (is root granted?)", Toast.LENGTH_LONG).show()
                } else {
                    panel?.post { CaptureFlow.open(applicationContext, shot) }
                }
            }
        }.start()
    }

    companion object {
        @Volatile var active: OverlayService? = null
        private const val CHANNEL = "panel"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var running = false
            private set
    }
}
