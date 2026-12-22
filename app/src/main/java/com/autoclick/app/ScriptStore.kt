package com.autoclick.app

import android.content.Context
import com.autoclick.core.LogLevel
import java.io.File

/** Saved scripts live as plain .acs text files inside the app's private storage. */
class ScriptStore(context: Context) {
    private val dir = File(context.filesDir, "scripts").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("autoclick", Context.MODE_PRIVATE)

    /** Name of the script that was open last; the floating panel's play button will run this one. */
    var currentName: String
        get() = prefs.getString("current", "") ?: ""
        set(value) {
            prefs.edit().putString("current", value).apply()
        }

    /** "blocks" or "text". */
    var mode: String
        get() = prefs.getString("mode", "blocks") ?: "blocks"
        set(value) {
            prefs.edit().putString("mode", value).apply()
        }

    /** true = always use the slower `input` command instead of raw touch events. */
    var compatMode: Boolean
        get() = prefs.getBoolean("compat", false)
        set(value) {
            prefs.edit().putBoolean("compat", value).apply()
        }

    /** Precise recordings keep every event; off = editable taps and swipes. */
    var preciseRecord: Boolean
        get() = prefs.getBoolean("precise_record", true)
        set(value) {
            prefs.edit().putBoolean("precise_record", value).apply()
        }

    var logLevel: LogLevel
        get() = LogLevel.values().getOrElse(prefs.getInt("log_level", 1)) { LogLevel.NORMAL }
        set(value) {
            prefs.edit().putInt("log_level", value.ordinal).apply()
        }

    /** Real / simulated time of the last complete run, used for the time estimate. */
    fun timeFactor(name: String): Double = prefs.getFloat("factor:$name", 1f).toDouble()

    fun setTimeFactor(name: String, value: Double) {
        prefs.edit().putFloat("factor:$name", value.toFloat()).apply()
    }

    fun names(): List<String> =
        dir.listFiles()
            ?.filter { it.isFile && it.extension == "acs" }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?: emptyList()

    fun read(name: String): String? = file(name).takeIf { it.exists() }?.readText()

    fun write(name: String, text: String) {
        file(name).writeText(text)
    }

    fun delete(name: String) {
        file(name).delete()
    }

    fun clean(name: String): String =
        name.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "untitled" }

    private fun file(name: String) = File(dir, clean(name) + ".acs")
}
