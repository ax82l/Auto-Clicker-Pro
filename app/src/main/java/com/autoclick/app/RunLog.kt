package com.autoclick.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.autoclick.core.AsyncLogger
import com.autoclick.core.LogSink
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A plain text log of every run, written by a background thread. */
object RunLog {
    private const val MAX_BYTES = 1024 * 1024
    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var written = 0
    @Volatile private var target: File? = null

    private val sink = object : LogSink {
        private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

        override fun write(timeMs: Long, text: String) {
            synchronized(lock) {
            val f = target ?: return
            var w = writer
            if (w == null || written > 200) {
                written = 0
                w?.close()
                if (f.length() > MAX_BYTES) f.writeText(f.readText().takeLast(MAX_BYTES / 2))
                w = BufferedWriter(FileWriter(f, true))
                writer = w
            }
            w.write("[${format.format(Date(timeMs))}] $text\n")
            written++
            }
        }

        override fun flush() {
            synchronized(lock) { writer?.flush() }
        }
    }

    private val logger = AsyncLogger(sink)

    private fun file(ctx: Context) = File(ctx.filesDir, "run.log")

    fun append(ctx: Context, msg: Any) {
        if (target == null) target = file(ctx)
        logger.log(msg)
    }

    fun read(ctx: Context): String {
        logger.flush()
        val f = file(ctx)
        return synchronized(lock) { if (f.exists()) f.readText() else "" }
    }

    fun clear(ctx: Context) {
        logger.flush()
        synchronized(lock) {
            writer?.close()
            writer = null
            file(ctx).delete()
        }
    }
}

object Notifier {
    private const val CHANNEL = "alerts"

    /** Shows "script failed" (needs the notification permission on Android 13+). */
    fun alert(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Script alerts", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            ctx, 1, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        nm.notify(2, n)
    }
}
