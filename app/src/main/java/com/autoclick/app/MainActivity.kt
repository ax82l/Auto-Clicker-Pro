package com.autoclick.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.autoclick.core.BlockCodec
import com.autoclick.core.BlockNode
import com.autoclick.core.Command
import com.autoclick.core.ParseResult
import com.autoclick.core.Parser

/**
 * Main screen. The top bar is as small as possible so the block workspace gets the space:
 *   [⋮ menu] [+ blocks]            script name            [Blocks | Text]
 * The workspace can be panned and pinch-zoomed. The bottom bar has Run, the status line,
 * variable values and a Log toggle.
 */
class MainActivity : Activity() {

    private enum class Mode { BLOCKS, TEXT }

    private lateinit var store: ScriptStore
    private lateinit var menuBtn: Button
    private lateinit var nameLabel: TextView
    private lateinit var blocksBtn: Button
    private lateinit var textBtn: Button
    private lateinit var blocks: BlockEditorView
    private lateinit var editor: EditText
    private lateinit var logScroll: ScrollView
    private lateinit var logView: TextView
    private lateinit var runBtn: Button
    private lateinit var statusView: TextView
    private lateinit var varsView: TextView

    private var mode = Mode.BLOCKS
    private var scriptName = ""
    private var startedHere = false
    private val ui = Handler(Looper.getMainLooper())

    private val errorSpans = mutableListOf<Any>()
    private var runSpan: Any? = null
    private var nodeAtLine: Map<Int, BlockNode> = emptyMap()
    private val varValues = LinkedHashMap<String, Int>()
    private val logLines = ArrayDeque<String>()
    private val validateTask = Runnable { validateNow() }

    private val runnerListener = object : ScriptRunner.Listener {
        override fun onLog(msg: String) {
            ui.post { appendLog(msg) }
        }

        override fun onState(running: Boolean) {
            ui.post { setRunningUi(running) }
        }

        override fun onLine(line: Int, command: Command) {
            if (!startedHere) return
            ui.post {
                if (mode == Mode.BLOCKS) blocks.showRunning(nodeAtLine[line]) else highlight(line)
            }
        }

        override fun onVariable(name: String, value: Int) {
            ui.post {
                varValues[name] = value
                showVars()
            }
        }
    }

    // ------------------------------------------------------------------
    // lifecycle
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ScriptStore(this)
        mode = if (store.mode == "text") Mode.TEXT else Mode.BLOCKS
        buildUi()
        ScriptRunner.addListener(runnerListener)

        val current = store.currentName
        val saved = if (current.isNotEmpty()) store.read(current) else null
        scriptName = if (saved != null) current else "example"
        updateNameLabel()
        loadScript(saved ?: STARTER)
        setRunningUi(ScriptRunner.running)
    }

    override fun onPause() {
        super.onPause()
        // The floating panel runs the saved copy, so keep it up to date.
        if (!ScriptRunner.running) saveCurrent()
    }

    override fun onDestroy() {
        super.onDestroy()
        ScriptRunner.removeListener(runnerListener)
        ui.removeCallbacksAndMessages(null)
    }

    // ------------------------------------------------------------------
    // UI construction (no XML on purpose: fewer moving parts)
    // ------------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(4), dp(2), dp(4), dp(2))

        // ---- top bar: as small as possible ----
        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL

        menuBtn = chip("⋮", 18f) {}
        menuBtn.setOnClickListener { showMenu(menuBtn) }
        val addBtn = chip("+", 18f) { onAddPressed() }
        top.addView(menuBtn)
        top.addView(addBtn)

        nameLabel = TextView(this)
        nameLabel.textSize = 13f
        nameLabel.gravity = Gravity.CENTER
        nameLabel.setSingleLine(true)
        nameLabel.ellipsize = TextUtils.TruncateAt.END
        top.addView(nameLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        blocksBtn = chip("Blocks", 12f) { switchMode(Mode.BLOCKS) }
        textBtn = chip("Text", 12f) { switchMode(Mode.TEXT) }
        top.addView(blocksBtn)
        top.addView(textBtn)
        root.addView(top)

        // ---- content: blocks or text, takes all remaining space ----
        blocks = BlockEditorView(this)
        blocks.onChanged = {
            ui.removeCallbacks(validateTask)
            ui.postDelayed(validateTask, 300)
        }
        blocks.onPreview = { p -> GesturePreviewDialog.show(this, p) }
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

        // ---- log (hidden until you ask for it) ----
        logView = TextView(this)
        logView.typeface = Typeface.MONOSPACE
        logView.textSize = 11f
        logScroll = ScrollView(this)
        logScroll.addView(logView)
        logScroll.visibility = View.GONE
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(130))
        )

        // ---- bottom bar ----
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.gravity = Gravity.CENTER_VERTICAL
        runBtn = chip("▶ Run", 14f) { toggleRun() }
        bottom.addView(runBtn)

        val info = LinearLayout(this)
        info.orientation = LinearLayout.VERTICAL
        info.setPadding(dp(8), 0, dp(8), 0)
        statusView = TextView(this)
        statusView.textSize = 12f
        statusView.setSingleLine(true)
        statusView.ellipsize = TextUtils.TruncateAt.END
        varsView = TextView(this)
        varsView.textSize = 11f
        varsView.typeface = Typeface.MONOSPACE
        varsView.setSingleLine(true)
        varsView.ellipsize = TextUtils.TruncateAt.END
        info.addView(statusView)
        info.addView(varsView)
        bottom.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        bottom.addView(chip("Log", 12f) {
            logScroll.visibility = if (logScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        })
        root.addView(bottom)

        setContentView(root)
        showVars()
    }

    /** A small flat button, so the bars stay slim. */
    private fun chip(label: String, size: Float, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = size
        b.minWidth = 0
        b.minHeight = 0
        b.minimumWidth = 0
        b.minimumHeight = 0
        b.setPadding(dp(10), dp(6), dp(10), dp(6))
        b.setOnClickListener { onClick() }
        return b
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun busy(): Boolean {
        if (ScriptRunner.running) {
            toast("Stop the script first")
            return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // top bar actions
    // ------------------------------------------------------------------

    private fun onAddPressed() {
        if (busy()) return
        if (mode == Mode.BLOCKS) blocks.togglePalette() else toast("Switch to Blocks to add blocks")
    }

    private fun showMenu(anchor: View) {
        val p = PopupMenu(this, anchor)
        p.menu.add(0, 1, 0, "New")
        p.menu.add(0, 2, 1, "Save")
        p.menu.add(0, 3, 2, "Open…")
        p.menu.add(0, 4, 3, "Rename…")
        p.menu.add(0, 5, 4, "Delete")
        p.menu.add(
            0, 6, 5,
            if (OverlayService.running) "Floating panel: turn off" else "Floating panel: turn on"
        )
        p.menu.add(
            0, 7, 6,
            if (store.compatMode) "Touch mode: Compat (switch to Auto)" else "Touch mode: Auto (switch to Compat)"
        )
        p.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> newScript()
                2 -> toast("Saved: " + saveCurrent())
                3 -> openDialog()
                4 -> renameDialog()
                5 -> deleteCurrent()
                6 -> toggleOverlay()
                7 -> toggleTouchMode()
            }
            true
        }
        p.show()
    }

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
        if (target == mode || busy()) return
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
        blocksBtn.alpha = if (b) 1f else 0.45f
        textBtn.alpha = if (b) 0.45f else 1f
        store.mode = if (b) "blocks" else "text"
        validateNow()
    }

    private fun toggleTouchMode() {
        if (busy()) return
        store.compatMode = !store.compatMode
        ScriptRunner.resetInjector()
        toast(if (store.compatMode) "Touch mode: Compat" else "Touch mode: Auto")
    }

    // ------------------------------------------------------------------
    // floating panel
    // ------------------------------------------------------------------

    private fun toggleOverlay() {
        if (OverlayService.running) {
            stopService(Intent(this, OverlayService::class.java))
            toast("Floating panel off")
            return
        }
        if (Settings.canDrawOverlays(this)) {
            startOverlay()
            return
        }
        // With root the permission can be granted directly; otherwise open the settings page.
        toast("Requesting overlay permission…")
        Thread {
            try {
                ProcessBuilder("su", "-c", "appops set $packageName SYSTEM_ALERT_WINDOW allow")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor()
            } catch (e: Exception) {
                // no root: fall through to the settings page
            }
            runOnUiThread {
                if (Settings.canDrawOverlays(this)) {
                    startOverlay()
                } else {
                    toast("Allow \"Display over other apps\", then turn the panel on again")
                    startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    )
                }
            }
        }.start()
    }

    private fun startOverlay() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        startForegroundService(Intent(this, OverlayService::class.java))
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------------
    // scripts: new / save / open / rename / delete
    // ------------------------------------------------------------------

    private fun updateNameLabel() {
        nameLabel.text = scriptName.ifBlank { "untitled" }
    }

    private fun saveCurrent(): String {
        val text = scriptText()
        if (scriptName.isBlank() && text.isBlank()) return ""
        val name = store.clean(scriptName.ifBlank { "untitled" })
        store.write(name, text)
        store.currentName = name
        scriptName = name
        updateNameLabel()
        return name
    }

    private fun newScript() {
        if (busy()) return
        saveCurrent()
        store.currentName = ""
        scriptName = ""
        updateNameLabel()
        editor.setText("")
        blocks.setModel(emptyList())
        validateNow()
    }

    private fun openDialog() {
        if (busy()) return
        val names = store.names()
        if (names.isEmpty()) {
            toast("No saved scripts yet")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Open script")
            .setItems(names.toTypedArray()) { _, index ->
                saveCurrent()
                scriptName = names[index]
                store.currentName = scriptName
                updateNameLabel()
                loadScript(store.read(scriptName) ?: "")
            }
            .show()
    }

    private fun renameDialog() {
        if (busy()) return
        val input = EditText(this)
        input.setText(scriptName)
        input.setSelection(input.text.length)
        input.setSingleLine(true)
        AlertDialog.Builder(this)
            .setTitle("Rename script")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val old = scriptName
                val newName = store.clean(input.text.toString().ifBlank { "untitled" })
                scriptName = newName
                saveCurrent()
                if (old.isNotBlank() && store.clean(old) != newName) store.delete(old)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteCurrent() {
        if (busy()) return
        val name = store.clean(scriptName.ifBlank { "untitled" })
        AlertDialog.Builder(this)
            .setMessage("Delete script \"$name\"?")
            .setPositiveButton("Delete") { _, _ ->
                store.delete(name)
                store.currentName = ""
                scriptName = ""
                updateNameLabel()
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

        if (!ScriptRunner.running) {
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
    // running (the engine itself lives in ScriptRunner)
    // ------------------------------------------------------------------

    private fun toggleRun() {
        if (ScriptRunner.running) {
            ScriptRunner.stop()
            return
        }
        val rendered = if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model) else null
        val source = rendered?.text ?: editor.text.toString()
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
        startedHere = true
        if (!ScriptRunner.start(this, source, COUNTDOWN)) startedHere = false
    }

    private fun setRunningUi(on: Boolean) {
        runBtn.text = if (on) "⏹ Stop" else "▶ Run"
        editor.isEnabled = !on
        blocks.locked = on
        if (on) {
            statusView.setTextColor(Color.parseColor("#BDBDBD"))
        } else {
            startedHere = false
            blocks.showRunning(null)
            highlight(0)
            validateNow()
        }
    }

    private fun showVars() {
        varsView.text =
            if (varValues.isEmpty()) "Variables: –"
            else "Variables: " + varValues.entries.joinToString("   ") { "${it.key}=${it.value}" }
    }

    private fun appendLog(msg: String) {
        logLines.addLast(msg)
        while (logLines.size > 200) logLines.removeFirst()
        logView.text = logLines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        if (ScriptRunner.running) statusView.text = msg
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
