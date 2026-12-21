package com.autoclick.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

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
    private var playBtn: TextView? = null
    private var recBtn: TextView? = null
    private val ui = Handler(Looper.getMainLooper())

    private val runnerListener = object : ScriptRunner.Listener {
        override fun onState(running: Boolean) {
            ui.post { playBtn?.text = if (running) "⏹" else "▶" }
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
        running = true
        startAsForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        buildPanel()
        ScriptRunner.addListener(runnerListener)
        playBtn?.text = if (ScriptRunner.running) "⏹" else "▶"
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        if (RecordController.recording) RecordController.stop(applicationContext, null)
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

        fun button(label: String, size: Float): TextView {
            val t = TextView(this)
            t.text = label
            t.textSize = size
            t.setTextColor(Color.WHITE)
            t.gravity = Gravity.CENTER
            t.minWidth = dp(46)
            t.minHeight = dp(42)
            return t
        }

        val play = button("▶", 22f)
        val rec = button("⏺", 20f)
        val shot = button("📷", 18f)
        val gear = button("⚙", 20f)
        val handle = button("✥", 22f)
        val close = button("✕", 15f)
        playBtn = play
        recBtn = rec
        rec.setTextColor(0xFFFF5252.toInt())
        for (b in listOf(play, rec, shot, gear, handle, close)) col.addView(b)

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
        rec.setOnClickListener { toggleRecord(col, rec) }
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
                    wm.updateViewLayout(col, lp)
                }
            }
            true
        }

        wm.addView(col, lp)
        panel = col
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

    private fun toggleRecord(panelView: View, button: TextView) {
        if (RecordController.recording) {
            // The tap on this very button must not end up in the script.
            val loc = IntArray(2)
            panelView.getLocationOnScreen(loc)
            val area = Rect(loc[0], loc[1], loc[0] + panelView.width, loc[1] + panelView.height)
            val name = RecordController.stop(applicationContext, area)
            button.text = "⏺"
            if (name == null) {
                Toast.makeText(this, "Nothing was recorded", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Saved as '$name'. Open the app to edit it.", Toast.LENGTH_LONG).show()
            }
        } else {
            val error = RecordController.start(applicationContext)
            if (error != null) {
                Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            } else {
                button.text = "⏹"
                Toast.makeText(this, "Recording… touch the screen, then press ⏹", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Hides the panel for a moment so it is not in the screenshot, then opens the capture screen. */
    private fun captureTemplate() {
        panel?.visibility = View.INVISIBLE
        Thread {
            Thread.sleep(300)
            val error = CaptureFlow.captureAndOpen(applicationContext)
            ui.post {
                panel?.visibility = View.VISIBLE
                if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    companion object {
        private const val CHANNEL = "panel"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var running = false
            private set
    }
}
