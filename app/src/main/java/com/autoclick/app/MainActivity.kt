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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.autoclick.core.BlockCodec
import com.autoclick.core.BlockNode
import com.autoclick.core.Command
import com.autoclick.core.Engine
import com.autoclick.core.EngineListener
import com.autoclick.core.ParseResult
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Main screen: Scratch-style blocks or plain text (same script, switch any time),
 * live validation, run log with variable values.
 * Until the floating panel exists, Run starts after a short countdown so you
 * can switch to the target app while the script is running.
 */
class MainActivity : Activity() {

    private enum class Mode { BLOCKS, TEXT }

    private lateinit var store: ScriptStore
    private lateinit var nameInput: EditText
    private lateinit var editor: EditText
    private lateinit var blocks: BlockEditorView
    private lateinit var statusView: TextView
    private lateinit var varsView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var runBtn: Button
    private lateinit var blocksBtn: Button
    private lateinit var textBtn: Button
    private lateinit var touchBtn: Button

    private var mode = Mode.BLOCKS
    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pixels = ShellPixelReader()

    @Volatile private var injector: TouchInjector? = null
    @Volatile private var engine: Engine? = null
    private var countdownJob: Job? = null
    private var running = false

    private val errorSpans = mutableListOf<Any>()
    private var runSpan: Any? = null
    private var nodeAtLine: Map<Int, BlockNode> = emptyMap()
    private val varValues = LinkedHashMap<String, Int>()
    private val logLines = ArrayDeque<String>()
    private val validateTask = Runnable { validateNow() }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ScriptStore(this)
        mode = if (store.mode == "text") Mode.TEXT else Mode.BLOCKS
        buildUi()

        val current = store.currentName
        val saved = if (current.isNotEmpty()) store.read(current) else null
        nameInput.setText(if (saved != null) current else "example")
        loadScript(saved ?: STARTER)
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
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(12), dp(12), dp(12), dp(12))

        val topRow = LinearLayout(this)
        topRow.addView(button("New") { newScript() }, weighted())
        topRow.addView(button("Save") { toast("Saved: " + saveCurrent()) }, weighted())
        topRow.addView(button("Open") { openDialog() }, weighted())
        topRow.addView(button("Delete") { deleteCurrent() }, weighted())
        root.addView(topRow)

        nameInput = EditText(this)
        nameInput.hint = "Script name"
        nameInput.setSingleLine(true)
        root.addView(nameInput)

        val modeRow = LinearLayout(this)
        blocksBtn = button("Blocks") { switchMode(Mode.BLOCKS) }
        textBtn = button("Text") { switchMode(Mode.TEXT) }
        touchBtn = button("") { toggleTouchMode() }
        modeRow.addView(blocksBtn, weighted())
        modeRow.addView(textBtn, weighted())
        modeRow.addView(touchBtn, weighted())
        root.addView(modeRow)
        updateTouchButton()

        blocks = BlockEditorView(this)
        blocks.onChanged = {
            ui.removeCallbacks(validateTask)
            ui.postDelayed(validateTask, 300)
        }
        root.addView(blocks, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        editor = EditText(this)
        editor.typeface = Typeface.MONOSPACE
        editor.textSize = 14f
        editor.gravity = Gravity.TOP or Gravity.START
        editor.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                ui.removeCallbacks(validateTask)
                ui.postDelayed(validateTask, 300)
            }
        })
        root.addView(editor, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        statusView = TextView(this)
        statusView.textSize = 13f
        statusView.setPadding(0, dp(6), 0, dp(2))
        root.addView(statusView)

        varsView = TextView(this)
        varsView.textSize = 12f
        varsView.typeface = Typeface.MONOSPACE
        varsView.setPadding(0, 0, 0, dp(4))
        root.addView(varsView)

        runBtn = button("") { toggleRun() }
        root.addView(runBtn)

        logView = TextView(this)
        logView.typeface = Typeface.MONOSPACE
        logView.textSize = 12f
        logScroll = ScrollView(this)
        logScroll.addView(logView)
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120))
        )

        setContentView(root)
        showVars()
        setRunningUi(false)
    }

    private fun button(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun weighted() =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------
    // modes: blocks <-> text
    // ------------------------------------------------------------------

    private fun scriptText(): String =
        if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model).text else editor.text.toString()

    private fun loadScript(text: String) {
        editor.setText(text)
        if (mode == Mode.BLOCKS && !fillBlocks(text)) mode = Mode.TEXT
        applyMode()
    }

    /** Parses [text] and shows it as blocks. Returns false (with a toast) if it has errors. */
    private fun fillBlocks(text: String): Boolean {
        val r = Parser.parse(text)
        if (!r.ok) {
            val e = r.errors.first()
            toast("Text mode: line ${e.line}: ${e.message}")
            return false
        }
        blocks.setModel(BlockCodec.fromCommands(r.commands))
        return true
    }

    private fun switchMode(target: Mode) {
        if (target == mode || running) return
        if (target == Mode.BLOCKS) {
            if (!fillBlocks(editor.text.toString())) return
        } else {
            editor.setText(BlockCodec.toScript(blocks.model).text)
        }
        mode = target
        applyMode()
    }

    private fun applyMode() {
        val b = mode == Mode.BLOCKS
        blocks.visibility = if (b) View.VISIBLE else View.GONE
        editor.visibility = if (b) View.GONE else View.VISIBLE
        blocksBtn.alpha = if (b) 1f else 0.5f
        textBtn.alpha = if (b) 0.5f else 1f
        store.mode = if (b) "blocks" else "text"
        validateNow()
    }

    private fun toggleTouchMode() {
        if (running) return
        store.compatMode = !store.compatMode
        injector?.close()
        injector = null
        updateTouchButton()
    }

    private fun updateTouchButton() {
        touchBtn.text = if (store.compatMode) "Touch: Compat" else "Touch: Auto"
    }

    // ------------------------------------------------------------------
    // scripts: new / save / open / delete
    // ------------------------------------------------------------------

    private fun saveCurrent(): String {
        val raw = nameInput.text.toString()
        val text = scriptText()
        if (raw.isBlank() && text.isBlank()) return ""
        val name = store.clean(raw.ifBlank { "untitled" })
        store.write(name, text)
        store.currentName = name
        if (raw != name) nameInput.setText(name)
        return name
    }

    private fun newScript() {
        if (running) return
        saveCurrent()
        store.currentName = ""
        nameInput.setText("")
        editor.setText("")
        blocks.setModel(emptyList())
        validateNow()
    }

    private fun openDialog() {
        if (running) return
        val names = store.names()
        if (names.isEmpty()) {
            toast("No saved scripts yet")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Open script")
            .setItems(names.toTypedArray()) { _, index ->
                saveCurrent()
                val name = names[index]
                nameInput.setText(name)
                store.currentName = name
                loadScript(store.read(name) ?: "")
            }
            .show()
    }

    private fun deleteCurrent() {
        if (running) return
        val name = store.clean(nameInput.text.toString().ifBlank { "untitled" })
        AlertDialog.Builder(this)
            .setMessage("Delete script \"$name\"?")
            .setPositiveButton("Delete") { _, _ ->
                store.delete(name)
                store.currentName = ""
                nameInput.setText("")
                editor.setText("")
                blocks.setModel(emptyList())
                validateNow()
                toast("Deleted")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------
    // live validation + highlighting
    // ------------------------------------------------------------------

    private fun validateNow(): ParseResult {
        val rendered = if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model) else null
        val source = rendered?.text ?: editor.text.toString()
        val result = Parser.parse(source)

        if (rendered != null) {
            // Mark the block each error belongs to (the nearest block header above its line).
            val bad = HashSet<BlockNode>()
            for (e in result.errors) {
                val owner = rendered.lineOf.entries
                    .filter { it.value <= e.line }
                    .maxByOrNull { it.value }
                if (owner != null) bad.add(owner.key)
            }
            blocks.showErrors(bad)
        } else {
            markEditorErrors(result)
        }

        if (result.ok) {
            statusView.setTextColor(Color.parseColor("#00C853"))
            statusView.text = "✔ Script OK (${countCommands(result.commands)} commands)"
        } else {
            val first = result.errors.first()
            val where = if (mode == Mode.TEXT) "Line ${first.line}: " else ""
            statusView.setTextColor(Color.parseColor("#FF5252"))
            statusView.text = "✖ $where${first.message}" +
                if (result.errors.size > 1) "  (+${result.errors.size - 1} more)" else ""
        }
        return result
    }

    private fun markEditorErrors(result: ParseResult) {
        val text = editor.text
        errorSpans.forEach { text.removeSpan(it) }
        errorSpans.clear()
        for (e in result.errors) {
            val range = lineRange(text.toString(), e.line) ?: continue
            val span = BackgroundColorSpan(Color.parseColor("#66FF3B30"))
            text.setSpan(span, range.first, range.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            errorSpans.add(span)
        }
    }

    private fun countCommands(list: List<Command>): Int =
        list.fold(0) { acc, c ->
            acc + 1 + when (c) {
                is Command.Repeat -> countCommands(c.body)
                is Command.While -> countCommands(c.body)
                is Command.If -> countCommands(c.thenBody) + countCommands(c.elseBody)
                else -> 0
            }
        }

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
        override fun onStarted() = log("▶ Started")

        override fun onLine(line: Int, command: Command) {
            ui.post {
                if (mode == Mode.BLOCKS) blocks.showRunning(nodeAtLine[line]) else highlight(line)
            }
        }

        override fun onLoopIteration(line: Int, iteration: Int, total: Int) {
            log("↻ Line $line: loop $iteration" + if (total > 0) " / $total" else "")
        }

        override fun onVariable(name: String, value: Int) {
            ui.post {
                varValues[name] = value
                showVars()
            }
        }

        override fun onError(line: Int, message: String) {
            log("✖ " + (if (line > 0) "Line $line: " else "") + message)
            // A failed shell is useless; the next run opens a fresh one.
            injector?.close()
            injector = null
        }

        override fun onFinished(completed: Boolean) {
            log(if (completed) "✔ Finished" else "■ Stopped")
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
        val rendered = if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model) else null
        val result = validateNow()
        if (!result.ok) {
            toast("Fix the errors first")
            return
        }
        if (result.commands.isEmpty()) {
            toast("The script is empty")
            return
        }
        nodeAtLine = rendered?.lineOf?.entries?.associate { it.value to it.key } ?: emptyMap()
        varValues.clear()
        showVars()

        running = true
        setRunningUi(true)
        countdownJob = scope.launch {
            for (s in COUNTDOWN downTo 1) {
                log("▶ Starting in $s… switch to the target app")
                delay(1000)
            }
            val inj = try {
                injector ?: createInjector().also { injector = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("✖ Could not start touch injection: ${e.message}")
                ui.post {
                    running = false
                    setRunningUi(false)
                }
                return@launch
            }
            val eng = Engine(inj, listener, pixels)
            engine = eng
            eng.start(scope, result.commands)
        }
    }

    private suspend fun createInjector(): TouchInjector {
        if (!store.compatMode) {
            val raw = RawTouchInjector.open(android.os.Process.is64Bit()) { screenInfo() }
            if (raw != null) {
                log("Touch: raw events (${raw.device.path})")
                return raw
            }
            log("Raw touch unavailable, using compatibility mode")
        }
        log("Touch: compatibility mode (input command)")
        return ShellTouchInjector()
    }

    @Suppress("DEPRECATION")
    private fun screenInfo(): ScreenInfo {
        val display = windowManager.defaultDisplay
        val m = DisplayMetrics()
        display.getRealMetrics(m)
        return ScreenInfo(m.widthPixels, m.heightPixels, display.rotation)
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
            log("■ Stopped")
        }
    }

    private fun setRunningUi(on: Boolean) {
        runBtn.text = if (on) "⏹ Stop" else "▶ Run in $COUNTDOWN s"
        editor.isEnabled = !on
        nameInput.isEnabled = !on
        blocks.locked = on
        if (!on) {
            blocks.showRunning(null)
            highlight(0)
        }
    }

    private fun showVars() {
        varsView.text =
            if (varValues.isEmpty()) "Variables: –"
            else "Variables: " + varValues.entries.joinToString("   ") { "${it.key}=${it.value}" }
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
        const val STARTER = "# Demo script\n" +
            "jitter 4\n" +
            "set n 0\n" +
            "repeat 3\n" +
            "  tap 540 1200\n" +
            "  add n 1\n" +
            "  wait 300..700\n" +
            "end\n" +
            "swipe 300 1500 300 500 400\n" +
            "arc 300 1500 700 500 bend 40 600\n"
    }
}
