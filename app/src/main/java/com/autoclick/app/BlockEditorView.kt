package com.autoclick.app

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.autoclick.core.BlockKind
import com.autoclick.core.BlockNode
import com.autoclick.core.Category
import com.autoclick.core.GesturePreview
import com.autoclick.core.Shape

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

private val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")

/** Blocks whose first field is free text (conditions, function names with parameters, ...). */
private val WIDE_KINDS = setOf(
    BlockKind.IF, BlockKind.WHILE, BlockKind.IFIMAGE, BlockKind.IFCOLOR,
    BlockKind.DEF, BlockKind.CALL, BlockKind.INCLUDE
)

/** What is being dragged: either a new block from the palette or an existing block. */
private class DragPayload(val kind: BlockKind?, val node: BlockNode?)

/**
 * Scratch-style editor.
 *  - Pinch to zoom, drag empty space (or past the touch slop) to move around.
 *  - togglePalette() opens a side list of blocks: tap to append, long-press to drag one in.
 *  - Drag the ☰ handle to move a block; drop it on the red bar that appears to delete it.
 *  - Touch blocks have a small preview thumbnail; tap it for the full-screen preview.
 */
class BlockEditorView(context: Context) : FrameLayout(context) {

    /** Called after every change (structure or field text). */
    var onChanged: (() -> Unit)? = null

    /** Called when a block's thumbnail is tapped and it can be drawn. */
    var onPreview: ((GesturePreview) -> Unit)? = null

    /** While true the workspace ignores touches (a script is running). */
    var locked = false

    val model: List<BlockNode> get() = roots

    private val roots = mutableListOf<BlockNode>()
    private val density = resources.displayMetrics.density
    private val zoom = ZoomPanLayout(context)
    private val workspace = LinearLayout(context)
    private val palette = ScrollView(context)
    private val trash = TextView(context)
    private val nodeViews = HashMap<BlockNode, View>()
    private val thumbs = HashMap<BlockNode, MiniPreview>()
    private var runningNode: BlockNode? = null
    private var errorNodes: Set<BlockNode> = emptySet()

    init {
        workspace.orientation = LinearLayout.VERTICAL
        workspace.setPadding(dp(6), dp(6), dp(6), dp(120))
        zoom.addView(workspace)
        addView(zoom, FrameLayout.LayoutParams(MATCH, MATCH))

        buildPalette()
        val plp = FrameLayout.LayoutParams(dp(200), MATCH, Gravity.START)
        plp.setMargins(dp(4), dp(4), 0, dp(60))
        addView(palette, plp)

        val bin = Icons.get(context, "delete", 24)
        trash.text = if (bin != null) "Drop here to delete" else "🗑  Drop here to delete"
        trash.setCompoundDrawablesRelativeWithIntrinsicBounds(bin, null, null, null)
        trash.setPadding(dp(16), 0, dp(16), 0)
        trash.setTextColor(Color.WHITE)
        trash.gravity = Gravity.CENTER
        trash.setBackgroundColor(TRASH_IDLE)
        trash.alpha = 0f
        trash.setOnDragListener { v, ev ->
            val payload = ev.localState as? DragPayload
            when (ev.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    if (payload?.node != null) {
                        v.alpha = 1f
                        true
                    } else {
                        false
                    }
                }
                DragEvent.ACTION_DRAG_ENTERED -> {
                    v.setBackgroundColor(TRASH_HOT)
                    true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    v.setBackgroundColor(TRASH_IDLE)
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    v.alpha = 0f
                    v.setBackgroundColor(TRASH_IDLE)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    val node = payload?.node
                    if (node != null) {
                        findParent(roots, node)?.remove(node)
                        post {
                            render()
                            changed()
                        }
                    }
                    true
                }
                else -> true
            }
        }
        addView(trash, FrameLayout.LayoutParams(MATCH, dp(52), Gravity.BOTTOM))

        val icon = Icons.get(context, "fit", 24)
        val fit: View = if (icon != null) {
            ImageView(context).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.CENTER
            }
        } else {
            TextView(context).apply {
                text = "⤢"
                textSize = 20f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            }
        }
        fit.contentDescription = "Fit"
        fit.background = rounded(0xAA000000.toInt(), 20)
        fit.setOnClickListener { zoom.toggleFit() }
        val rlp = FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END)
        rlp.setMargins(0, 0, dp(10), dp(60))
        addView(fit, rlp)

        render()
    }

    // ------------------------------------------------------------------
    // public API
    // ------------------------------------------------------------------

    fun setModel(nodes: List<BlockNode>) {
        roots.clear()
        roots.addAll(nodes)
        render()
        post { zoom.fit(animate = false) }
    }

    fun togglePalette() {
        palette.visibility = if (palette.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    /** Outlines the block that is executing right now (null clears it). */
    fun showRunning(node: BlockNode?) {
        val old = runningNode
        if (old === node) return
        runningNode = node
        old?.let { stroke(it) }
        node?.let { stroke(it) }
        if (node != null) nodeViews[node]?.let { zoom.reveal(it) }
    }

    /** Outlines blocks that have errors in red. */
    fun showErrors(nodes: Set<BlockNode>) {
        val changed = (errorNodes - nodes) + (nodes - errorNodes)
        errorNodes = nodes
        changed.forEach { stroke(it) }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        locked || super.onInterceptTouchEvent(ev)

    // ------------------------------------------------------------------
    // palette (side list)
    // ------------------------------------------------------------------

    private fun buildPalette() {
        val col = LinearLayout(context)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(8), dp(8), dp(8), dp(8))
        for (cat in Category.values()) {
            val h = TextView(context)
            h.text = cat.title.uppercase()
            h.textSize = 11f
            h.setTypeface(null, Typeface.BOLD)
            h.setTextColor(cat.color)
            h.setPadding(dp(4), dp(8), 0, dp(4))
            col.addView(h)
            for (k in BlockKind.values().filter { it.category == cat && it.shape != Shape.DATA }) col.addView(pill(k))
        }
        palette.addView(col)
        palette.background = rounded(0xF2202020.toInt(), 12)
        palette.elevation = dp(8).toFloat()
        palette.visibility = View.GONE
    }

    private fun pill(kind: BlockKind): View {
        val tv = TextView(context)
        tv.text = kind.title
        tv.setTextColor(Color.WHITE)
        tv.setTypeface(null, Typeface.BOLD)
        tv.textSize = 14f
        tv.setPadding(dp(12), dp(10), dp(12), dp(10))
        tv.background = rounded(kind.category.color, 10)
        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.setMargins(0, 0, 0, dp(6))
        tv.layoutParams = lp
        tv.setOnClickListener {
            if (!locked) {
                roots.add(BlockNode(kind))
                render()
                changed()
            }
        }
        tv.setOnLongClickListener {
            if (!locked) {
                startDrag(tv, DragPayload(kind, null))
                // get out of the way so there is room to drop
                post { palette.visibility = View.GONE }
            }
            true
        }
        return tv
    }

    private fun startDrag(shadowOf: View, payload: DragPayload) {
        shadowOf.startDragAndDrop(
            ClipData.newPlainText("block", "block"),
            View.DragShadowBuilder(shadowOf),
            payload,
            0
        )
    }

    // ------------------------------------------------------------------
    // workspace rendering
    // ------------------------------------------------------------------

    private fun render() {
        workspace.removeAllViews()
        nodeViews.clear()
        thumbs.clear()
        renderList(roots, workspace)
        zoom.extraWidth = dp(28) * depth(roots)
        applyStrokes()
    }

    private fun renderList(list: MutableList<BlockNode>, parent: LinearLayout) {
        parent.addView(zone(list, 0))
        for ((i, node) in list.withIndex()) {
            parent.addView(blockView(node))
            parent.addView(zone(list, i + 1))
        }
    }

    /** A thin drop target between blocks (a bigger hint when the list is empty). */
    private fun zone(list: MutableList<BlockNode>, index: Int): View {
        val empty = list.isEmpty()
        val v = TextView(context)
        if (empty) {
            v.text = "Drop blocks here"
            v.textSize = 12f
            v.setTextColor(0xFF888888.toInt())
            v.gravity = Gravity.CENTER
        }
        v.layoutParams = LinearLayout.LayoutParams(MATCH, if (empty) dp(36) else dp(16))
        v.setOnDragListener { view, ev ->
            val payload = ev.localState as? DragPayload
            when (ev.action) {
                DragEvent.ACTION_DRAG_STARTED -> payload != null
                DragEvent.ACTION_DRAG_ENTERED -> {
                    view.setBackgroundColor(0x5500C853)
                    true
                }
                DragEvent.ACTION_DRAG_LOCATION -> {
                    autoScroll(view, ev)
                    true
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                    view.setBackgroundColor(0)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    view.setBackgroundColor(0)
                    if (payload != null) drop(payload, list, index)
                    true
                }
                else -> true
            }
        }
        return v
    }

    private fun blockView(node: BlockNode): View {
        val box = LinearLayout(context)
        box.orientation = LinearLayout.VERTICAL
        box.background = rounded(node.kind.category.color, 10)
        box.setPadding(dp(8), dp(6), dp(8), dp(6))
        box.layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        nodeViews[node] = box

        val header = LinearLayout(context)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL

        val grip = TextView(context)
        grip.text = "☰"
        grip.textSize = 22f
        grip.setTextColor(Color.WHITE)
        grip.setPadding(dp(4), dp(4), dp(12), dp(4))
        grip.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN && !locked) {
                startDrag(box, DragPayload(null, node))
                true
            } else {
                false
            }
        }
        header.addView(grip)

        val flow = FlowLayout(context)
        val parts = node.kind.display.split("{}")
        for (i in parts.indices) {
            val text = parts[i].trim()
            if (text.isNotEmpty()) flow.addView(label(text))
            if (i < parts.size - 1 && i < node.fields.size) {
                if (node.kind == BlockKind.IFPIXEL && i == 2) {
                    val swatch = View(context)
                    swatch.layoutParams = ViewGroup.LayoutParams(dp(24), dp(24))
                    setSwatch(swatch, node.fields[2])
                    flow.addView(field(node, i) { s -> setSwatch(swatch, s) })
                    flow.addView(swatch)
                } else {
                    flow.addView(field(node, i))
                }
            }
        }
        header.addView(flow, LinearLayout.LayoutParams(0, WRAP, 1f))

        if (node.kind.category == Category.TOUCH && node.kind != BlockKind.FINGER) {
            val thumb = MiniPreview(context, node)
            thumb.onOpen = { p ->
                if (p == null) {
                    Toast.makeText(context, "Preview needs plain numbers (no \$variables)", Toast.LENGTH_SHORT).show()
                } else {
                    onPreview?.invoke(p)
                }
            }
            thumbs[node] = thumb
            val tlp = LinearLayout.LayoutParams(dp(44), dp(44))
            tlp.setMargins(dp(6), 0, dp(2), 0)
            header.addView(thumb, tlp)
        }

        val del = TextView(context)
        del.text = "✕"
        del.textSize = 18f
        del.setTextColor(Color.WHITE)
        del.setPadding(dp(12), dp(4), dp(4), dp(4))
        del.setOnClickListener {
            if (!locked) {
                findParent(roots, node)?.remove(node)
                render()
                changed()
            }
        }
        header.addView(del)
        box.addView(header)

        when (node.kind.shape) {
            Shape.LINES -> box.addView(linesField(node))
            Shape.C -> box.addView(inner(node.children))
            Shape.IF -> {
                box.addView(inner(node.children))
                box.addView(label("else").also { it.setPadding(dp(4), dp(4), 0, dp(2)) })
                box.addView(inner(node.elseChildren))
            }
            Shape.STACK -> {}
            Shape.DATA -> box.addView(label(summary(node)))
        }
        return box
    }

    /** A recording is shown as one line, never as thousands of fields. */
    private fun summary(node: BlockNode): String {
        val events = node.lines.map { it.trim().split(" ") }.filter { it.size == 5 }
        val seconds = (node.lines.lastOrNull()?.trim()?.substringBefore(' ')?.toLongOrNull() ?: 0L) / 1_000_000.0
        val fingers = events.map { it[1] }.toSet().size
        val rotation = node.fields.getOrNull(1)?.substringAfterLast(' ')?.toIntOrNull() ?: 0
        val way = if (rotation % 2 == 0) "portrait" else "landscape"
        return "${events.size} events · ${"%.1f".format(seconds)} s · $fingers finger(s) · $way"
    }

    private fun inner(list: MutableList<BlockNode>): View {
        val c = LinearLayout(context)
        c.orientation = LinearLayout.VERTICAL
        c.background = rounded(0x33FFFFFF, 8)
        c.setPadding(dp(4), dp(2), dp(4), dp(2))
        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.setMargins(dp(14), dp(4), 0, dp(4))
        c.layoutParams = lp
        renderList(list, c)
        return c
    }

    private fun label(text: String): TextView {
        val t = TextView(context)
        t.text = text
        t.textSize = 14f
        t.setTypeface(null, Typeface.BOLD)
        t.setTextColor(Color.WHITE)
        return t
    }

    private fun field(node: BlockNode, index: Int, onText: ((String) -> Unit)? = null): View {
        val e = EditText(context)
        e.setText(node.fields[index])
        e.setTextColor(Color.BLACK)
        e.textSize = 14f
        e.setSingleLine(true)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = rounded(Color.WHITE, 8)
        e.setPadding(dp(8), dp(4), dp(8), dp(4))
        val wide = node.kind in WIDE_KINDS
        e.minWidth = if (wide) dp(200) else dp(44)
        if (node.kind == BlockKind.TAP && index == 2) {
            e.hint = "auto"
            e.setHintTextColor(0xFF9E9E9E.toInt())
        }
        e.addTextChangedListener(afterText { s ->
            node.fields[index] = s
            refreshThumbs(node)
            onText?.invoke(s)
            changed()
        })
        return e
    }

    private fun linesField(node: BlockNode): View {
        val e = EditText(context)
        e.hint = node.kind.lineHint + "  (one per line)"
        e.setText(node.lines.joinToString("\n"))
        e.setTextColor(Color.BLACK)
        e.setHintTextColor(0xFF888888.toInt())
        e.typeface = Typeface.MONOSPACE
        e.textSize = 13f
        e.minLines = 2
        e.gravity = Gravity.TOP or Gravity.START
        e.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = rounded(Color.WHITE, 8)
        e.setPadding(dp(8), dp(6), dp(8), dp(6))
        val lp = LinearLayout.LayoutParams(MATCH, WRAP)
        lp.setMargins(dp(14), dp(6), 0, dp(2))
        e.layoutParams = lp
        e.addTextChangedListener(afterText { s ->
            node.lines.clear()
            node.lines.addAll(s.split("\n"))
            refreshThumbs(node)
            changed()
        })
        return e
    }

    /** Small square next to the color field showing the color that was typed. */
    private fun setSwatch(v: View, text: String) {
        val t = text.trim()
        val color = if (HEX_COLOR.matches(t)) Color.parseColor(t) else 0x33FFFFFF
        v.background = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(6).toFloat()
            setStroke(dp(2), Color.WHITE)
        }
    }

    // ------------------------------------------------------------------
    // drag and drop logic
    // ------------------------------------------------------------------

    private fun drop(p: DragPayload, list: MutableList<BlockNode>, index: Int) {
        val kind = p.kind
        if (kind != null) {
            list.add(index.coerceIn(0, list.size), BlockNode(kind))
        } else {
            val node = p.node ?: return
            if (containsList(node, list)) return // cannot drop a block inside itself
            val src = findParent(roots, node) ?: return
            val from = src.indexOf(node)
            var to = index
            if (src === list && from < to) to--
            src.removeAt(from)
            list.add(to.coerceIn(0, list.size), node)
        }
        post {
            render()
            changed()
        }
    }

    private fun containsList(node: BlockNode, target: MutableList<BlockNode>): Boolean {
        if (node.children === target || node.elseChildren === target) return true
        return node.children.any { containsList(it, target) } ||
            node.elseChildren.any { containsList(it, target) }
    }

    private fun findParent(list: MutableList<BlockNode>, node: BlockNode): MutableList<BlockNode>? {
        if (list.any { it === node }) return list
        for (n in list) {
            val inThen = findParent(n.children, node)
            if (inThen != null) return inThen
            val inElse = findParent(n.elseChildren, node)
            if (inElse != null) return inElse
        }
        return null
    }

    /** Pans the workspace while a block is dragged near the top or bottom edge. */
    private fun autoScroll(v: View, ev: DragEvent) {
        val loc = IntArray(2)
        val zloc = IntArray(2)
        v.getLocationOnScreen(loc)
        zoom.getLocationOnScreen(zloc)
        val y = loc[1] + ev.y * zoom.scale - zloc[1]
        val edge = dp(72)
        if (y < edge) zoom.panBy(0f, dp(14).toFloat())
        else if (y > zoom.height - edge) zoom.panBy(0f, -dp(14).toFloat())
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun applyStrokes() {
        nodeViews.keys.forEach { stroke(it) }
    }

    private fun stroke(node: BlockNode) {
        val g = nodeViews[node]?.background as? GradientDrawable ?: return
        when {
            node === runningNode -> g.setStroke(dp(3), Color.WHITE)
            node in errorNodes -> g.setStroke(dp(3), 0xFFFF1744.toInt())
            else -> g.setStroke(0, 0)
        }
    }

    /** Extra width for deep nesting, so inner blocks are not squeezed. */
    private fun depth(list: List<BlockNode>): Int =
        list.maxOfOrNull { n ->
            val inner = maxOf(depth(n.children), depth(n.elseChildren))
            if (n.children.isEmpty() && n.elseChildren.isEmpty()) 0 else inner + 1
        } ?: 0

    private fun changed() {
        onChanged?.invoke()
    }

    private val dirtyThumbs = HashSet<BlockNode>()
    private val thumbTask = Runnable {
        for (n in dirtyThumbs) thumbs[n]?.refresh()
        dirtyThumbs.clear()
    }

    private fun refreshThumbs(changed: BlockNode) {
        pathTo(roots, changed, dirtyThumbs)
        removeCallbacks(thumbTask)
        postDelayed(thumbTask, 100)
    }

    /** Adds [target] and every block that contains it to [out]. */
    private fun pathTo(list: List<BlockNode>, target: BlockNode, out: MutableSet<BlockNode>): Boolean {
        for (n in list) {
            if (n === target || pathTo(n.children, target, out) || pathTo(n.elseChildren, target, out)) {
                out.add(n)
                return true
            }
        }
        return false
    }

    private fun dp(v: Int) = (v * density).toInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun afterText(block: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            block(s?.toString() ?: "")
        }
    }

    private companion object {
        val TRASH_IDLE = 0xCCB71C1C.toInt()
        val TRASH_HOT = 0xFFFF1744.toInt()
    }
}

/** Lays children out left to right and wraps to a new row when the width runs out. */
class FlowLayout(context: Context) : ViewGroup(context) {
    private val gap = (6 * resources.displayMetrics.density).toInt()

    private var cachedRows: List<List<View>> = emptyList()
    private var cachedWidth = -1

    private fun rows(maxW: Int): List<List<View>> {
        val rows = ArrayList<List<View>>()
        var cur = ArrayList<View>()
        var x = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val w = c.measuredWidth
            if (cur.isNotEmpty() && x + w > maxW) {
                rows.add(cur)
                cur = ArrayList()
                x = 0
            }
            cur.add(c)
            x += w + gap
        }
        if (cur.isNotEmpty()) rows.add(cur)
        return rows
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val maxW = View.MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility != View.GONE) {
                c.measure(
                    View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
            }
        }
        var h = 0
        cachedRows = rows(maxW) // children were just measured, so always recompute here
        cachedWidth = maxW
        for ((idx, row) in cachedRows.withIndex()) {
            h += row.maxOf { it.measuredHeight }
            if (idx > 0) h += gap
        }
        setMeasuredDimension(View.MeasureSpec.getSize(widthSpec), h + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var y = paddingTop
        for (row in if (maxW == cachedWidth) cachedRows else rows(maxW)) {
            val rowH = row.maxOf { it.measuredHeight }
            var x = paddingLeft
            for (c in row) {
                val top = y + (rowH - c.measuredHeight) / 2
                c.layout(x, top, x + c.measuredWidth, top + c.measuredHeight)
                x += c.measuredWidth + gap
            }
            y += rowH + gap
        }
    }
}
