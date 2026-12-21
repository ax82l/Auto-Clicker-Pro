package com.autoclick.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A plain text log of every run: each executed command with its time, and every error. */
object RunLog {
    private const val MAX_BYTES = 256 * 1024
    private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var writer: BufferedWriter? = null
    private var written = 0

    private fun file(ctx: Context) = File(ctx.filesDir, "run.log")

    @Synchronized
    fun append(ctx: Context, msg: String) {
        val f = file(ctx)
        var w = writer
        if (w == null || written > 200) {
            written = 0
            if (f.length() > MAX_BYTES) {
                w?.close()
                val tail = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText(tail)
                w = null
            }
            if (w == null) {
                w = BufferedWriter(FileWriter(f, true))
                writer = w
            }
        }
        w.write("[${format.format(Date())}] $msg\n")
        w.flush()
        written++
    }

    @Synchronized
    fun read(ctx: Context): String {
        writer?.flush()
        val f = file(ctx)
        return if (f.exists()) f.readText() else ""
    }

    @Synchronized
    fun clear(ctx: Context) {
        writer?.close()
        writer = null
        file(ctx).delete()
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
