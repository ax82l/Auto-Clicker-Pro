package com.autoclick.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import com.autoclick.core.Command
import com.autoclick.core.Engine
import com.autoclick.core.EngineListener
import com.autoclick.core.Parser
import com.autoclick.core.RawTouchInjector
import com.autoclick.core.ScreenInfo
import com.autoclick.core.ShellPixelReader
import com.autoclick.core.ShellTouchInjector
import com.autoclick.core.TouchInjector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

object ScreenUtil {
    /** Real display size in the current orientation plus rotation (0..3). */
    @Suppress("DEPRECATION")
    fun info(context: Context): ScreenInfo {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        display.getRealMetrics(m)
        return ScreenInfo(m.widthPixels, m.heightPixels, display.rotation)
    }
}

/**
 * Runs scripts. One instance for the whole app, so the main screen and the floating
 * panel always agree on what is running. Listener callbacks come from background threads.
 */
object ScriptRunner {

    interface Listener {
        fun onLog(msg: String) {}
        fun onState(running: Boolean) {}
        fun onLine(line: Int, command: Command) {}
        fun onVariable(name: String, value: Int) {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pixels = ShellPixelReader()
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile private var injector: TouchInjector? = null
    @Volatile private var engine: Engine? = null
    private var countdownJob: Job? = null

    @Volatile
    var running = false
        private set

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    /**
     * Starts [source] after [countdownSec] seconds. Returns false (and logs why) if the
     * script cannot start.
     */
    fun start(context: Context, source: String, countdownSec: Int): Boolean {
        if (running) return false
        val parsed = Parser.parse(source)
        if (!parsed.ok) {
            val e = parsed.errors.first()
            log("✖ Line ${e.line}: ${e.message}")
            return false
        }
        if (parsed.commands.isEmpty()) {
            log("✖ The script is empty")
            return false
        }

        val app = context.applicationContext
        val compat = ScriptStore(app).compatMode
        setRunning(true)
        countdownJob = scope.launch {
            for (s in countdownSec downTo 1) {
                log("▶ Starting in $s… switch to the target app")
                delay(1000)
            }
            val inj = try {
                injector ?: createInjector(app, compat).also { injector = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("✖ Could not start touch injection: ${e.message}")
                setRunning(false)
                return@launch
            }
            val eng = Engine(inj, engineListener, pixels)
            engine = eng
            eng.start(scope, parsed.commands)
        }
        return true
    }

    fun stop() {
        countdownJob?.cancel()
        countdownJob = null
        val e = engine
        if (e != null && e.isRunning) {
            e.stop() // onFinished resets the state
        } else if (running) {
            setRunning(false)
            log("■ Stopped")
        }
    }

    /** Closes the touch shell so the next run opens a fresh one (used when settings change). */
    fun resetInjector() {
        injector?.close()
        injector = null
    }

    private suspend fun createInjector(app: Context, compat: Boolean): TouchInjector {
        if (!compat) {
            val raw = RawTouchInjector.open(android.os.Process.is64Bit()) { ScreenUtil.info(app) }
            if (raw != null) {
                log("Touch: raw events (${raw.device.path})")
                return raw
            }
            log("Raw touch unavailable, using compatibility mode")
        }
        log("Touch: compatibility mode (input command)")
        return ShellTouchInjector()
    }

    private val engineListener = object : EngineListener {
        override fun onStarted() = log("▶ Started")

        override fun onLine(line: Int, command: Command) {
            for (l in listeners) l.onLine(line, command)
        }

        override fun onLoopIteration(line: Int, iteration: Int, total: Int) {
            // Tight loops would flood the log, so only report some iterations.
            if (iteration == 1 || iteration % 25 == 0) {
                log("↻ Line $line: loop $iteration" + if (total > 0) " / $total" else "")
            }
        }

        override fun onVariable(name: String, value: Int) {
            for (l in listeners) l.onVariable(name, value)
        }

        override fun onError(line: Int, message: String) {
            log("✖ " + (if (line > 0) "Line $line: " else "") + message)
            resetInjector() // a failed shell is useless
        }

        override fun onFinished(completed: Boolean) {
            log(if (completed) "✔ Finished" else "■ Stopped")
            setRunning(false)
        }
    }

    private fun setRunning(value: Boolean) {
        running = value
        for (l in listeners) l.onState(value)
    }

    private fun log(msg: String) {
        for (l in listeners) l.onLog(msg)
    }
}
