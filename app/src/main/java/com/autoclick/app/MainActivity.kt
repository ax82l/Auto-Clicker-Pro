package com.autoclick.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.autoclick.core.Command
import com.autoclick.core.Engine
import com.autoclick.core.EngineListener
import com.autoclick.core.ParseResult
import com.autoclick.core.Parser
import com.autoclick.core.ShellTouchInjector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Phase 2 screen: script editor + save/load + live validation + run log.
 * Until the floating panel exists, ▶ starts after a short countdown so you
 * can switch to the target app while the script is still running.
 */
class MainActivity : Activity() {

    private lateinit var store: ScriptStore
    private lateinit var nameInput: EditText
    private lateinit var editor: EditText
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var runBtn: Button

    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile private var injector: ShellTouchInjector? = null
    @Volatile private var engine: Engine? = null
    private var countdownJob: Job? = null
    private var running = false

    private val errorSpans = mutableListOf<Any>()
    private var runSpan: Any? = null
    private val logLines = ArrayDeque<String>()
    private val validateTask = Runnable { validateNow() }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ScriptStore(this)
        buildUi()

        val current = store.currentName
        val saved = if (current.isNotEmpty()) store.read(current) else null
        if (saved != null) {
            nameInput.setText(current)
            editor.setText(saved)
        } else {
            nameInput.setText("example")
            editor.setText(STARTER)
        }
        validateNow()
    }

    override fun onPause() {
        super.onPause()
        saveCurrent()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        engine?.stop()
        scope.cancel()
        injector?.close()
    }

    // ------------------------------------------------------------------
    // UI construction (no XML on purpose: fewer moving parts)
    // ------------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val topRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        topRow.addView(button("جديد") { newScript() }, weighted())
        topRow.addView(button("حفظ") { toast("تم الحفظ: " + saveCurrent()) }, weighted())
        topRow.addView(button("فتح") { openDialog() }, weighted())
        topRow.addView(button("حذف") { deleteCurrent() }, weighted())
        root.addView(topRow)

        nameInput = EditText(this).apply {
            hint = "اسم السكربت"
            setSingleLine(true)
        }
        root.addView(nameInput)

        editor = EditText(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                ui.removeCallbacks(validateTask)
                ui.postDelayed(validateTask, 300)
            }
        })
        root.addView(
            editor,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(statusView)

        runBtn = button("") { toggleRun() }
        root.addView(runBtn)

        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
        logScroll = ScrollView(this).apply { addView(logView) }
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(140))
        )

        setContentView(root)
        setRunningUi(false)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun weighted() =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------
    // scripts: new / save / open / delete
    // ------------------------------------------------------------------

    private fun saveCurrent(): String {
        val raw = nameInput.text.toString()
        if (raw.isBlank() && editor.text.isBlank()) return ""
        val name = store.clean(raw.ifBlank { "untitled" })
        store.write(name, editor.text.toString())
        store.currentName = name
        if (raw != name) nameInput.setText(name)
        return name
    }

    private fun newScript() {
        saveCurrent()
        store.currentName = ""
        nameInput.setText("")
        editor.setText("")
        validateNow()
    }

    private fun openDialog() {
        val names = store.names()
        if (names.isEmpty()) {
            toast("لا توجد سكربتات محفوظة")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("فتح سكربت")
            .setItems(names.toTypedArray()) { _, index ->
                saveCurrent()
                val name = names[index]
                nameInput.setText(name)
                editor.setText(store.read(name) ?: "")
                store.currentName = name
                validateNow()
            }
            .show()
    }

    private fun deleteCurrent() {
        val name = store.clean(nameInput.text.toString().ifBlank { "untitled" })
        AlertDialog.Builder(this)
            .setMessage("حذف السكربت «$name»؟")
            .setPositiveButton("حذف") { _, _ ->
                store.delete(name)
                store.currentName = ""
                nameInput.setText("")
                editor.setText("")
                validateNow()
                toast("تم الحذف")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    // ------------------------------------------------------------------
    // live validation + highlighting
    // ------------------------------------------------------------------

    private fun validateNow(): ParseResult {
        val text = editor.text
        val result = Parser.parse(text.toString())

        errorSpans.forEach { text.removeSpan(it) }
        errorSpans.clear()
        for (e in result.errors) {
            val range = lineRange(text.toString(), e.line) ?: continue
            val span = BackgroundColorSpan(Color.parseColor("#66FF3B30"))
            text.setSpan(span, range.first, range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            errorSpans.add(span)
        }

        if (result.ok) {
            statusView.setTextColor(Color.parseColor("#00C853"))
            statusView.text = "✔ السكربت سليم (${countCommands(result.commands)} أمر)"
        } else {
            val first = result.errors.first()
            statusView.setTextColor(Color.parseColor("#FF5252"))
            statusView.text = "✖ سطر ${first.line}: ${first.message}" +
                if (result.errors.size > 1) "  (+${result.errors.size - 1} أخطاء أخرى)" else ""
        }
        return result
    }

    private fun countCommands(list: List<Command>): Int =
        list.fold(0) { acc, c -> acc + 1 + if (c is Command.Repeat) countCommands(c.body) else 0 }

    /** Character range of a 1-based line, or null if it is empty or out of range. */
    private fun lineRange(s: String, line: Int): IntRange? {
        if (line < 1) return null
        var start = 0
        var current = 1
        while (current < line) {
            val nl = s.indexOf('\n', start)
            if (nl < 0) return null
            start = nl + 1
            current++
        }
        var end = s.indexOf('\n', start)
        if (end < 0) end = s.length
        return if (end > start) start until end else null
    }

    private fun highlight(line: Int) {
        val text = editor.text
        runSpan?.let { text.removeSpan(it) }
        runSpan = null
        if (line < 1) return
        val range = lineRange(text.toString(), line) ?: return
        val span = BackgroundColorSpan(Color.parseColor("#6600C853"))
        text.setSpan(span, range.first, range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        runSpan = span
    }

    // ------------------------------------------------------------------
    // running
    // ------------------------------------------------------------------

    private val listener = object : EngineListener {
        override fun onStarted() = log("▶ بدأ التشغيل")

        override fun onLine(line: Int, command: Command) {
            ui.post { highlight(line) }
        }

        override fun onLoopIteration(line: Int, iteration: Int, total: Int) {
            log("↻ سطر $line: الدورة $iteration" + if (total > 0) " / $total" else "")
        }

        override fun onError(line: Int, message: String) {
            log("✖ " + (if (line > 0) "سطر $line: " else "") + message)
            // A failed shell is useless; next run opens a fresh one.
            injector?.close()
            injector = null
        }

        override fun onFinished(completed: Boolean) {
            log(if (completed) "✔ انتهى" else "■ توقف")
            ui.post {
                running = false
                setRunningUi(false)
            }
        }
    }

    private fun toggleRun() {
        if (running) {
            stopAll()
            return
        }
        val result = validateNow()
        if (!result.ok) {
            toast("صحّح الأخطاء أولاً")
            return
        }
        if (result.commands.isEmpty()) {
            toast("السكربت فارغ")
            return
        }

        running = true
        setRunningUi(true)
        countdownJob = scope.launch {
            for (s in COUNTDOWN downTo 1) {
                log("▶ يبدأ بعد $s… انتقل للتطبيق المطلوب")
                delay(1000)
            }
            val inj = try {
                injector ?: ShellTouchInjector().also { injector = it }
            } catch (e: Exception) {
                log("✖ تعذّر فتح الروت: ${e.message}")
                ui.post {
                    running = false
                    setRunningUi(false)
                }
                return@launch
            }
            val eng = Engine(inj, listener)
            engine = eng
            eng.start(scope, result.commands)
        }
    }

    private fun stopAll() {
        countdownJob?.cancel()
        countdownJob = null
        val eng = engine
        if (eng != null && eng.isRunning) {
            eng.stop() // onFinished resets the UI
        } else {
            running = false
            setRunningUi(false)
            log("■ توقف")
        }
    }

    private fun setRunningUi(on: Boolean) {
        runBtn.text = if (on) "⏹ إيقاف" else "▶ تشغيل بعد $COUNTDOWN ثوانٍ"
        editor.isEnabled = !on
        nameInput.isEnabled = !on
        if (!on) highlight(0)
    }

    private fun log(msg: String) {
        ui.post {
            logLines.addLast(msg)
            while (logLines.size > 200) logLines.removeFirst()
            logView.text = logLines.joinToString("\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private companion object {
        const val COUNTDOWN = 3
        const val STARTER = "# سكربت تجريبي\n" +
            "jitter 4\n" +
            "tap 540 1200\n" +
            "wait 300..700\n" +
            "swipe 300 1500 300 500 400\n" +
            "arc 300 1500 700 500 bend 40 600\n"
    }
}
