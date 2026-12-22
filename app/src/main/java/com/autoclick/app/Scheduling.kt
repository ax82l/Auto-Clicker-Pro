package com.autoclick.app

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.autoclick.core.Schedule
import com.autoclick.core.ScheduleMath

/** Saved schedules (one per line in the preferences). */
object ScheduleStore {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("autoclick", Context.MODE_PRIVATE)

    fun all(ctx: Context): List<Schedule> =
        (prefs(ctx).getString("schedules", "") ?: "")
            .lines()
            .mapNotNull { if (it.isBlank()) null else Schedule.decode(it) }

    private fun save(ctx: Context, list: List<Schedule>) {
        prefs(ctx).edit().putString("schedules", list.joinToString("\n") { it.encode() }).apply()
    }

    fun add(ctx: Context, script: String, everyMinutes: Int, dailyMinuteOfDay: Int): Schedule {
        val list = all(ctx)
        val id = (list.maxOfOrNull { it.id } ?: 0) + 1
        val s = Schedule(id, script, everyMinutes, dailyMinuteOfDay, true)
        save(ctx, list + s)
        return s
    }

    fun remove(ctx: Context, id: Int) {
        save(ctx, all(ctx).filter { it.id != id })
    }

    fun setEnabled(ctx: Context, id: Int, enabled: Boolean) {
        save(ctx, all(ctx).map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun find(ctx: Context, id: Int): Schedule? = all(ctx).firstOrNull { it.id == id }
}

object Scheduler {
    const val EXTRA_ID = "schedule_id"

    private fun pending(ctx: Context, id: Int): PendingIntent {
        val i = Intent(ctx, ScheduleReceiver::class.java)
        i.putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            ctx, id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** Sets (or replaces) the alarm for the next run of [s]. */
    fun schedule(ctx: Context, s: Schedule) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val at = ScheduleMath.next(s, System.currentTimeMillis())
        val pi = pending(ctx, s.id)
        val exactOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        if (exactOk) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun cancel(ctx: Context, id: Int) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pending(ctx, id))
    }

    fun rescheduleAll(ctx: Context) {
        for (s in ScheduleStore.all(ctx)) {
            if (s.enabled) schedule(ctx, s) else cancel(ctx, s.id)
        }
    }
}

/** Fires when a schedule is due: starts the script and plans the next run. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(Scheduler.EXTRA_ID, -1)
        val s = ScheduleStore.find(context, id) ?: return
        if (!s.enabled) return
        val svc = Intent(context, RunService::class.java)
        svc.putExtra("script", s.script)
        context.startForegroundService(svc)
        Scheduler.schedule(context, s)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Scheduler.rescheduleAll(context)
    }
}

/** Keeps the app alive while a scheduled script runs, then stops itself. */
class RunService : Service() {

    private val listener = object : ScriptRunner.Listener {
        override fun onState(running: Boolean) {
            if (!running) stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val name = intent?.getStringExtra("script")
        val text = if (name != null) ScriptStore(applicationContext).read(name) else null
        // another run is in progress and this service may be hosting it: leave it alone
        if (ScriptRunner.running) return START_NOT_STICKY
        if (text == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ScriptRunner.addListener(listener)
        RunLog.append(applicationContext, "scheduled run of '$name'")
        if (!ScriptRunner.start(this, text, 0)) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ScriptRunner.removeListener(listener)
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("run", "Running script", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "run")
            .setContentTitle("Running a scheduled script")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(3, n)
        }
    }
}
