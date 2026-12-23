package com.autoclick.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.os.SystemClock
import com.autoclick.core.Command
import com.autoclick.core.Detail
import com.autoclick.core.Estimate
import com.autoclick.core.GestureRecord
import com.autoclick.core.LogLevel
import com.autoclick.core.Progress
import com.autoclick.core.ProgressTracker
import com.autoclick.core.RunTrace
import com.autoclick.core.TracingInjector
import com.autoclick.core.describe
import com.autoclick.core.Engine
import com.autoclick.core.EngineListener
import com.autoclick.core.KernelAbi
import com.autoclick.core.SourceLine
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
import kotlinx.coroutines.withTimeoutOrNull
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
 * Runs scripts. One instance for the whole app, so the main screen, the floating panel and
 * scheduled runs always agree on what is running. Listener callbacks come from background threads.
 * Every executed command and every error goes to the run log file.
 */
object ScriptRunner {

    interface Listener {
        fun onLog(msg: String) {}
        fun onState(running: Boolean) {}
        fun onLine(line: Int, command: Command) {}
        fun onVariable(name: String, value: Int) {}
        fun onProgress(progress: Progress?) {}
    }

    /** Set by the benchmark to receive timings; null otherwise. */
    @Volatile var benchTrace: RunTrace? = null
    @Volatile private var level = LogLevel.NORMAL
    @Volatile private var tracker: ProgressTracker? = null
    @Volatile private var currentLine = 0
    private var progressJob: Job? = null
    private var scriptKey = ""


    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pixels = ShellPixelReader()
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile private var injector: TouchInjector? = null
    @Volatile private var engine: Engine? = null
    @Volatile private var app: Context? = null
    @Volatile private var sourceLines: List<String> = emptyList()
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
        val appCtx = context.applicationContext
        app = appCtx
        if (running) return false
        if (RecordController.recording) {
            log("✖ Stop the recording first")
            return false
        }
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

        val store = ScriptStore(appCtx)
        val compat = store.compatMode
        level = store.logLevel
        scriptKey = store.currentName
        val factor = store.timeFactor(scriptKey)
        sourceLines = source.lines()
        setRunning(true)
        RunLog.append(appCtx, "---- run started ----")
        countdownJob = scope.launch {
            for (s in countdownSec downTo 1) {
                log("▶ Starting in $s… switch to the target app")
                delay(1000)
            }
            // off the engine thread; a script that takes too long to simulate counts as unknown
            val estimate = withTimeoutOrNull(1000) { Estimate.of(parsed.commands) }
            val inj = try {
                injector ?: createInjector(appCtx, compat).also { injector = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("✖ Could not start touch injection: ${e.message}")
                fail(appCtx, "Could not start touch injection: ${e.message}")
                setRunning(false)
                return@launch
            }
            val trace = activeTrace(appCtx)
            val vision = AndroidVision(appCtx, pixels, trace)
            val eng = Engine(
                if (trace != null) TracingInjector(inj, trace) { currentLine } else inj,
                engineListener, pixels,
                resolver = { name -> store.read(name) },
                finder = vision,
                textReader = vision,
                trace = trace
            )
            engine = eng
            val t = ProgressTracker(factor) { SystemClock.elapsedRealtime() }
            t.use(estimate)
            tracker = t
            progressJob = scope.launch {
                while (true) {
                    delay(250)
                    val p = t.snapshot()
                    for (l in listeners) l.onProgress(p)
                }
            }
            eng.start(scope, parsed.commands)
        }
        return true
    }

    private fun activeTrace(ctx: Context): RunTrace? {
        val bench = benchTrace
        val detailed = level >= LogLevel.DETAILED
        if (bench == null && !detailed) return null
        val points = level == LogLevel.DIAGNOSTIC
        return object : RunTrace {
            override fun detail(line: Int, text: Any) {
                if (detailed) RunLog.append(ctx, Detail { "  L$line $text" })
                bench?.detail(line, text)
            }

            override fun gesture(record: GestureRecord) {
                if (detailed) RunLog.append(ctx, Detail { "  " + record.describe(points) })
                bench?.gesture(record)
            }
        }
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

    private suspend fun createInjector(ctx: Context, compat: Boolean): TouchInjector {
        if (!compat) {
            val raw = RawTouchInjector.open(KernelAbi.is64Bit(android.os.Process.is64Bit())) { ScreenUtil.info(ctx) }
            if (raw != null) {
                raw.directPlayer = TracePlayer.create(ctx)
                raw.beforeReplay = { t -> OverlayService.active?.clearFor(t.strokes(100).map { it.points.first() }) }
                log("Touch: raw events (${raw.device.path})")
                return raw
            }
            log("Raw touch unavailable, using compatibility mode")
        }
        log("Touch: compatibility mode (input command)")
        return ShellTouchInjector()
    }

    private fun fail(ctx: Context, message: String) {
        Notifier.alert(ctx, "Script failed", message)
    }

    private val engineListener = object : EngineListener {
        override fun onStarted() = log("▶ Started")

        override fun onLine(line: Int, command: Command) {
            currentLine = line
            tracker?.onLine(line)
            // the file gets every command, the screen log does not; formatted off this thread
            if (level != LogLevel.OFF) app?.let { RunLog.append(it, SourceLine(sourceLines, line)) }
            for (l in listeners) l.onLine(line, command)
        }

        override fun onLoopIteration(line: Int, iteration: Int, total: Int) {
            tracker?.loop = iteration
            // Tight loops would flood the screen log, so only report some iterations.
            if (iteration == 1 || iteration % 25 == 0) {
                log("↻ Line $line: loop $iteration" + if (total > 0) " / $total" else "")
            }
        }

        override fun onInfo(line: Int, message: String) = log("Line $line: $message")

        override fun onVariable(name: String, value: Int) {
            for (l in listeners) l.onVariable(name, value)
        }

        override fun onError(line: Int, message: String) {
            val text = "✖ " + (if (line > 0) "Line $line: " else "") + message
            log(text)
            app?.let { fail(it, text) }
            resetInjector() // a failed shell is useless
        }

        override fun onFinished(completed: Boolean) {
            log(if (completed) "✔ Finished" else "■ Stopped")
            progressJob?.cancel()
            val factor = if (completed) tracker?.measuredFactor() else null
            if (factor != null) app?.let { ScriptStore(it).setTimeFactor(scriptKey, factor) }
            tracker = null
            for (l in listeners) l.onProgress(null)
            setRunning(false)
        }
    }

    private fun setRunning(value: Boolean) {
        running = value
        for (l in listeners) l.onState(value)
    }

    private fun log(msg: String) {
        if (level != LogLevel.OFF || msg.startsWith("✖")) app?.let { RunLog.append(it, msg) }
        for (l in listeners) l.onLog(msg)
    }
}
