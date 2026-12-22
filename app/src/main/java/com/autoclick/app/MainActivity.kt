package com.autoclick.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import java.util.TreeMap
import com.autoclick.core.BlockCodec
import com.autoclick.core.BlockNode
import com.autoclick.core.Command
import com.autoclick.core.DryRun
import com.autoclick.core.LogLevel
import com.autoclick.core.Progress
import com.autoclick.core.ParseResult
import com.autoclick.core.Parser
import com.autoclick.core.Schedule
import com.autoclick.core.ScriptText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val errorSpans = mutableListOf<Any>()
    private var runSpan: Any? = null
    private var nodeAtLine: Map<Int, BlockNode> = emptyMap()
    private val varValues = LinkedHashMap<String, Int>()
    private val logLines = ArrayDeque<String>()
    private val validateTask = Runnable { validateLater() }
    private var validation = 0 // newer edits make older background results stale
    private var latestLine = 0
    private var linePosted = false
    private val showLine = Runnable {
        linePosted = false
        if (!ScriptRunner.running) return@Runnable
        if (mode == Mode.BLOCKS) blocks.showRunning(nodeAtLine[latestLine]) else highlight(latestLine)
    }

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
                // at most about 30 highlight updates a second, always the latest line
                latestLine = line
                if (!linePosted) {
                    linePosted = true
                    ui.postDelayed(showLine, 33)
                }
            }
        }

        override fun onProgress(progress: Progress?) {
            if (progress != null) ui.post { if (ScriptRunner.running) statusView.text = progress.text() }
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

    override fun onResume() {
        super.onResume()
        // A recording or a capture may have changed the current script while the app was away.
        val current = store.currentName
        if (!ScriptRunner.running && current.isNotEmpty() && current != scriptName) {
            val text = store.read(current)
            if (text != null) {
                scriptName = current
                updateNameLabel()
                loadScript(text)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // The floating panel and schedules run the saved copy, so keep it up to date.
        if (!ScriptRunner.running) saveCurrent()
    }

    override fun onDestroy() {
        super.onDestroy()
        ScriptRunner.removeListener(runnerListener)
        ui.removeCallbacksAndMessages(null)
        scope.cancel()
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
        iconOnly(menuBtn, "list", "Menu")
        iconOnly(addBtn, "add", "Add block")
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

    private fun iconOnly(b: Button, icon: String, description: String) {
        val d = Icons.get(this, icon, 24) ?: return
        b.text = ""
        b.contentDescription = description
        b.setCompoundDrawablesRelativeWithIntrinsicBounds(d, null, null, null)
    }

    private fun showRunButton(on: Boolean) {
        val d = Icons.get(this, if (on) "stop" else "play", 24)
        runBtn.text = when {
            d != null -> if (on) "Stop" else "Run"
            else -> if (on) "⏹ Stop" else "▶ Run"
        }
        runBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(d, null, null, null)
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
        var order = 0
        fun item(id: Int, title: String) {
            p.menu.add(0, id, order++, title)
        }
        item(1, "New")
        item(2, "Save")
        item(3, "Open…")
        item(4, "Rename…")
        item(5, "Delete")
        item(6, "Preview whole script")
        item(7, "Templates…")
        item(8, "Capture template (3 s)")
        item(9, "Record touches…")
        item(10, "Schedules…")
        item(11, "Run log")
        item(12, if (OverlayService.running) "Floating panel: turn off" else "Floating panel: turn on")
        item(
            13,
            if (store.compatMode) "Touch mode: Compat (switch to Auto)" else "Touch mode: Auto (switch to Compat)"
        )
        item(14, if (store.preciseRecord) "Record mode: Precise" else "Record mode: Simple")
        val icons = mapOf(
            1 to "add_file", 2 to "save", 3 to "folder", 4 to "modify_rename", 5 to "delete",
            6 to "show", 7 to "image_file", 8 to "camera", 9 to "record", 10 to "schedule",
            11 to "terminal", 12 to "pin", 13 to "switch"
        )
        item(15, "Benchmark…")
        p.setForceShowIcon(true)
        for ((id, icon) in icons) Icons.get(this, icon, 24)?.let { p.menu.findItem(id).icon = it }
        p.setOnMenuItemClickListener { it ->
            when (it.itemId) {
                1 -> newScript()
                2 -> toast("Saved: " + saveCurrent())
                3 -> openDialog()
                4 -> renameDialog()
                5 -> deleteCurrent()
                6 -> previewScript(true)
                7 -> templatesDialog()
                8 -> captureTemplateLater()
                9 -> recordHint()
                10 -> schedulesDialog()
                11 -> logDialog()
                12 -> toggleOverlay()
                13 -> toggleTouchMode()
                15 -> if (!busy()) startActivity(Intent(this, BenchmarkActivity::class.java))
                14 -> {
                    store.preciseRecord = !store.preciseRecord
                    toast(if (store.preciseRecord) "Recording keeps exact timing" else "Recording makes editable blocks")
                }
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
        askNotificationPermission()
        startForegroundService(Intent(this, OverlayService::class.java))
        moveTaskToBack(true)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun recordHint() {
        if (busy()) return
        if (OverlayService.running) {
            toast("Use the record button on the floating panel, then press stop")
            moveTaskToBack(true)
        } else {
            toast("Turning the floating panel on. Use its record button.")
            toggleOverlay()
        }
    }

    // ------------------------------------------------------------------
    // templates (images for 'find')
    // ------------------------------------------------------------------

    private fun captureTemplateLater() {
        if (busy()) return
        toast("Switch to the screen you want in 3 seconds…")
        moveTaskToBack(true)
        ui.postDelayed({
            Thread {
                val error = CaptureFlow.captureAndOpen(applicationContext)
                if (error != null) runOnUiThread { toast(error) }
            }.start()
        }, 3000)
    }

    private fun templatesDialog() {
        val names = TemplateStore.names(this)
        if (names.isEmpty()) {
            toast("No templates yet. Use 'Capture template' or the 📷 button on the panel.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Templates (tap one to delete it)")
            .setItems(names.toTypedArray()) { _, index ->
                val name = names[index]
                AlertDialog.Builder(this)
                    .setMessage("Use it with:  find $name sim 90\n\nDelete template \"$name\"?")
                    .setPositiveButton("Delete") { _, _ -> TemplateStore.delete(this, name) }
                    .setNeutralButton("Copy usage") { _, _ -> copy("find $name sim 90") }
                    .setNegativeButton("Keep", null)
                    .show()
            }
            .show()
    }

    private fun copy(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("autoclick", text))
        toast("Copied")
    }

    // ------------------------------------------------------------------
    // schedules
    // ------------------------------------------------------------------

    private fun schedulesDialog() {
        val list = ScheduleStore.all(this)
        val labels = list.map { "${it.script} — ${it.describe()}" + if (it.enabled) "" else "  (off)" }
        val b = AlertDialog.Builder(this).setTitle("Schedules")
        if (list.isEmpty()) {
            b.setMessage("Nothing scheduled yet. Add one to run a saved script at a time or every few minutes.")
        } else {
            b.setItems(labels.toTypedArray()) { _, index -> scheduleOptions(list[index]) }
        }
        b.setPositiveButton("Add…") { _, _ -> addScheduleDialog() }
        b.setNegativeButton("Close", null)
        b.show()
    }

    private fun scheduleOptions(s: Schedule) {
        AlertDialog.Builder(this)
            .setTitle("${s.script} — ${s.describe()}")
            .setPositiveButton(if (s.enabled) "Turn off" else "Turn on") { _, _ ->
                ScheduleStore.setEnabled(this, s.id, !s.enabled)
                val now = ScheduleStore.find(this, s.id)
                if (now != null) {
                    if (now.enabled) Scheduler.schedule(this, now) else Scheduler.cancel(this, s.id)
                }
            }
            .setNeutralButton("Delete") { _, _ ->
                Scheduler.cancel(this, s.id)
                ScheduleStore.remove(this, s.id)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun addScheduleDialog() {
        saveCurrent()
        val names = store.names()
        if (names.isEmpty()) {
            toast("Save a script first")
            return
        }
        askNotificationPermission()
        grantExactAlarms()
        AlertDialog.Builder(this)
            .setTitle("Which script?")
            .setItems(names.toTypedArray()) { _, index ->
                val script = names[index]
                AlertDialog.Builder(this)
                    .setTitle("When?")
                    .setItems(arrayOf("Every N minutes", "Every day at a time")) { _, which ->
                        if (which == 0) askInterval(script) else askTime(script)
                    }
                    .show()
            }
            .show()
    }

    private fun askInterval(script: String) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.setText("30")
        AlertDialog.Builder(this)
            .setTitle("Run every how many minutes?")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val minutes = input.text.toString().toIntOrNull() ?: 0
                if (minutes < 1) {
                    toast("Enter 1 or more")
                } else {
                    val s = ScheduleStore.add(this, script, minutes, -1)
                    Scheduler.schedule(this, s)
                    toast("Scheduled: ${s.describe()}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askTime(script: String) {
        TimePickerDialog(this, { _, hour, minute ->
            val s = ScheduleStore.add(this, script, 0, hour * 60 + minute)
            Scheduler.schedule(this, s)
            toast("Scheduled: ${s.describe()}")
        }, 8, 0, true).show()
    }

    /** With root, exact alarms can be allowed directly (otherwise runs may be a few minutes late). */
    private fun grantExactAlarms() {
        Thread {
            try {
                ProcessBuilder("su", "-c", "appops set $packageName SCHEDULE_EXACT_ALARM allow")
                    .redirectErrorStream(true)
                    .start()
                    .waitFor()
            } catch (e: Exception) {
                // ignore
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // run log
    // ------------------------------------------------------------------

    private fun logDialog() {
        val text = RunLog.read(this)
        val tv = TextView(this)
        tv.typeface = Typeface.MONOSPACE
        tv.textSize = 11f
        tv.setPadding(dp(12), dp(8), dp(12), dp(8))
        val sv = ScrollView(this)
        sv.addView(tv)

        val filters = listOf<Pair<String, (String) -> Boolean>>(
            "All" to { _ -> true },
            "Errors" to { l -> "✖" in l },
            "Commands" to { l -> "]   L" !in l },
            "Details" to { l -> "]   L" in l }
        )
        var filter = 0
        fun show() {
            tv.text = text.lines().filter(filters[filter].second).joinToString("\n")
                .takeLast(20_000).ifBlank { "(nothing to show)" }
            sv.post { sv.fullScroll(View.FOCUS_DOWN) }
        }

        lateinit var levelBtn: Button
        levelBtn = chip("Level: ${store.logLevel}", 12f) {
            val next = LogLevel.values()[(store.logLevel.ordinal + 1) % LogLevel.values().size]
            store.logLevel = next
            levelBtn.text = "Level: $next"
        }
        lateinit var filterBtn: Button
        filterBtn = chip("Show: All", 12f) {
            filter = (filter + 1) % filters.size
            filterBtn.text = "Show: ${filters[filter].first}"
            show()
        }
        val bar = LinearLayout(this)
        bar.addView(levelBtn)
        bar.addView(filterBtn)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.addView(bar)
        box.addView(sv)
        show()

        AlertDialog.Builder(this)
            .setTitle("Run log (level applies to the next run)")
            .setView(box)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy") { _, _ -> copy(text.takeLast(100_000)) }
            .setNegativeButton("Clear") { _, _ ->
                RunLog.clear(this)
                toast("Log cleared")
            }
            .show()
    }

    // ------------------------------------------------------------------
    // whole-script preview
    // ------------------------------------------------------------------

    private fun previewScript(pixelMatch: Boolean) {
        val result = validateNow()
        if (!result.ok) {
            toast("Fix the errors first")
            return
        }
        if (result.commands.isEmpty()) {
            toast("The script is empty")
            return
        }
        toast("Simulating…")
        scope.launch {
            val sim = DryRun.simulate(result.commands, { name -> store.read(name) }, pixelMatch)
            ui.post {
                if (sim.events.isEmpty()) {
                    toast(sim.error ?: "The script does not touch the screen")
                } else {
                    ScriptPreviewDialog.show(this@MainActivity, sim, pixelMatch) { match -> previewScript(match) }
                }
            }
        }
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
        validation++
        val rendered = if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model) else null
        val result = Parser.parse(rendered?.text ?: editor.text.toString())
        showValidation(rendered, result)
        return result
    }

    private fun validateLater() {
        val seq = ++validation
        val rendered = if (mode == Mode.BLOCKS) BlockCodec.toScript(blocks.model) else null
        val source = rendered?.text ?: editor.text.toString()
        scope.launch {
            val result = Parser.parse(source)
            ui.post { if (seq == validation) showValidation(rendered, result) }
        }
    }

    private fun showValidation(rendered: ScriptText?, result: ParseResult) {
        if (rendered != null) {
            // Mark the block each error belongs to (the nearest block header above its line).
            val byLine = TreeMap<Int, BlockNode>()
            for ((node, line) in rendered.lineOf) byLine[line] = node
            blocks.showErrors(result.errors.mapNotNull { byLine.floorEntry(it.line)?.value }.toSet())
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
                is Command.Def -> countCommands(c.body)
                is Command.Multi -> countCommands(c.body)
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
        saveCurrent() // includes read the saved copies of other scripts
        nodeAtLine = rendered?.lineOf?.entries?.associate { it.value to it.key } ?: emptyMap()
        varValues.clear()
        showVars()
        startedHere = true
        if (!ScriptRunner.start(this, source, COUNTDOWN)) startedHere = false
    }

    private fun setRunningUi(on: Boolean) {
        showRunButton(on)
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
        if (ScriptRunner.running && msg.startsWith("▶")) statusView.text = msg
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
