package com.autoclick.core

import java.util.Calendar
import java.util.TimeZone

/**
 * Runs the script [script] either every [everyMinutes] minutes (when > 0) or every day at
 * [dailyMinuteOfDay] (minutes after midnight, local time, when >= 0).
 */
data class Schedule(
    val id: Int,
    val script: String,
    val everyMinutes: Int,
    val dailyMinuteOfDay: Int,
    val enabled: Boolean
) {
    fun describe(): String =
        if (everyMinutes > 0) {
            "every $everyMinutes min"
        } else {
            "daily at %02d:%02d".format(dailyMinuteOfDay / 60, dailyMinuteOfDay % 60)
        }

    fun encode(): String =
        "$id|${script.replace("|", "_").replace("\n", " ")}|$everyMinutes|$dailyMinuteOfDay|${if (enabled) 1 else 0}"

    companion object {
        fun decode(s: String): Schedule? {
            val p = s.split("|")
            if (p.size != 5) return null
            val id = p[0].toIntOrNull() ?: return null
            val every = p[2].toIntOrNull() ?: return null
            val daily = p[3].toIntOrNull() ?: return null
            return Schedule(id, p[1], every, daily, p[4] == "1")
        }
    }
}

object ScheduleMath {
    /** The next time (epoch ms) after [nowMs] at which [s] should run. */
    fun next(s: Schedule, nowMs: Long, tz: TimeZone = TimeZone.getDefault()): Long {
        if (s.everyMinutes > 0) return nowMs + s.everyMinutes * 60_000L
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, s.dailyMinuteOfDay / 60)
        cal.set(Calendar.MINUTE, s.dailyMinuteOfDay % 60)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (cal.timeInMillis <= nowMs) cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }
}
