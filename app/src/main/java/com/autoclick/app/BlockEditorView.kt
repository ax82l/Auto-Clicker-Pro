package com.autoclick.app

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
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
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.autoclick.core.BlockKind
import com.autoclick.core.BlockNode
import com.autoclick.core.Category
import com.autoclick.core.Shape

private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** What is being dragged: either a new block from the palette or an existing block. */
private class DragPayload(val kind: BlockKind?, val node: BlockNode?)

/**
 * Scratch-style editor. Drag blocks from the palette (or tap one to append it),
 * drag the ☰ handle to move a block, drop a block on the palette to delete it.
 * C-shaped blocks (repeat, while, if/else) hold other blocks.
 */
class BlockEditorView(context: Context) : LinearLayout(context) {

    /** Called after every change (structure or field text). */
    var onChanged: (() -> Unit)? = null

    /** While true the workspace ignores touches (a script is running). */
    var locked = false

    val model: List<BlockNode> get() = roots

    private val roots = mutableListOf<BlockNode>()
    private val density = resources.displayMetrics.density
    private val scroll = ScrollView(context)
    private val workspace = LinearLayout(context)
    private val palette = LinearLayout(context)
    private val pills = LinearLayout(context)
    private val nodeViews = HashMap<BlockNode, View>()
    private var runningNode: BlockNode? = null
    private var errorNodes: Set<BlockNode> = emptySet()

    init {
        orientation = LinearLayout.VERTICAL

        workspace.orientation = LinearLayout.VERTICAL
        workspace.setPadding(dp(4), dp(4), dp(4), dp(40))
        scroll.addView(workspace, LinearLayout.LayoutParams(MATCH, WRAP))
        addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))

        palette.orientation = LinearLayout.VERTICAL
        val tabs = LinearLayout(context)
        for (c in Category.values()) {
            val b = Button(context)
            b.text = c.title
            b.isAllCaps = false
            b.setOnClickListener { selectCategory(c) }
            tabs.addView(b, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        palette.addView(tabs)
        val hs = HorizontalScrollView(context)
        pills.orientation = LinearLayout.HORIZONTAL
        hs.addView(pills)
        palette.addView(hs)
        addView(palette, LinearLayout.LayoutParams(MATCH, WRAP))

        // Dropping an existing block on the palette deletes it.
        palette.setOnDragListener { v, ev ->
            val payload = ev.localState as? DragPayload
            when (ev.action) {
                DragEvent.ACTION_DRAG_STARTED -> payload?.node != null
                DragEvent.ACTION_DRAG_ENTERED -> {
                    v.setBackgroundColor(0x55FF3B30)
                    true
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                    v.setBackgroundColor(0)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    v.setBackgroundColor(0)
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

        // Auto-scroll while dragging near the top or bottom edge of the workspace.
        workspace.setOnDragListener { v, ev ->
            when (ev.action) {
                DragEvent.ACTION_DRAG_STARTED -> ev.localState is DragPayload
                DragEvent.ACTION_DRAG_LOCATION -> {
                    autoScroll(v, ev)
                    true
                }
                else -> true
            }
        }

        selectCategory(Category.TOUCH)
        render()
    }

    // ------------------------------------------------------------------
    // public API
    // ------------------------------------------------------------------

    fun setModel(nodes: List<BlockNode>) {
        roots.clear()
        roots.addAll(nodes)
        render()
    }

    /** Outlines the block that is executing right now (null clears it). */
    fun showRunning(node: BlockNode?) {
        runningNode = node
        applyStrokes()
        if (node != null) {
            val v = nodeViews[node]
            if (v != null) v.requestRectangleOnScreen(Rect(0, 0, v.width, v.height))
        }
    }

    /** Outlines blocks that have errors in red. */
    fun showErrors(nodes: Set<BlockNode>) {
        errorNodes = nodes
        applyStrokes()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean =
        locked || super.onInterceptTouchEvent(ev)

    // ------------------------------------------------------------------
    // palette
    // ------------------------------------------------------------------

    private fun selectCategory(c: Category) {
        pills.removeAllViews()
        for (k in BlockKind.values().filter { it.category == c }) pills.addView(pill(k))
    }

    private fun pill(kind: BlockKind): View {
        val tv = TextView(context)
        tv.text = kind.title
        tv.setTextColor(Color.WHITE)
        tv.setTypeface(null, Typeface.BOLD)
        tv.textSize = 14f
        tv.setPadding(dp(14), dp(10), dp(14), dp(10))
        tv.background = rounded(kind.category.color, 12)
        val lp = LinearLayout.LayoutParams(WRAP, WRAP)
        lp.setMargins(dp(4), dp(4), dp(4), dp(6))
        tv.layoutParams = lp
        tv.setOnClickListener {
            if (!locked) {
                roots.add(BlockNode(kind))
                render()
                changed()
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        tv.setOnLongClickListener {
            if (!locked) startDrag(tv, DragPayload(kind, null))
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
        renderList(roots, workspace)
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
        v.layoutParams = LinearLayout.LayoutParams(MATCH, if (empty) dp(36) else dp(12))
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
            val label = parts[i].trim()
            if (label.isNotEmpty()) flow.addView(label(label))
            if (i < node.fields.size) flow.addView(field(node, i))
        }
        header.addView(flow, LinearLayout.LayoutParams(0, WRAP, 1f))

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
        }
        return box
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

    private fun field(node: BlockNode, index: Int): View {
        val e = EditText(context)
        e.setText(node.fields[index])
        e.setTextColor(Color.BLACK)
        e.textSize = 14f
        e.setSingleLine(true)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = rounded(Color.WHITE, 8)
        e.setPadding(dp(8), dp(4), dp(8), dp(4))
        val wide = node.kind == BlockKind.IF || node.kind == BlockKind.WHILE
        e.minWidth = if (wide) dp(200) else dp(44)
        e.addTextChangedListener(afterText { s ->
            node.fields[index] = s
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
            changed()
        })
        return e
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

    private fun autoScroll(v: View, ev: DragEvent) {
        val loc = IntArray(2)
        val sloc = IntArray(2)
        v.getLocationOnScreen(loc)
        scroll.getLocationOnScreen(sloc)
        val y = loc[1] + ev.y - sloc[1]
        val edge = dp(72)
        if (y < edge) scroll.scrollBy(0, -dp(14))
        else if (y > scroll.height - edge) scroll.scrollBy(0, dp(14))
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private fun applyStrokes() {
        for ((node, view) in nodeViews) {
            val g = view.background as? GradientDrawable ?: continue
            when {
                node === runningNode -> g.setStroke(dp(3), Color.WHITE)
                node in errorNodes -> g.setStroke(dp(3), 0xFFFF1744.toInt())
                else -> g.setStroke(0, 0)
            }
        }
    }

    private fun changed() {
        onChanged?.invoke()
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
}

/** Lays children out left to right and wraps to a new row when the width runs out. */
class FlowLayout(context: Context) : ViewGroup(context) {
    private val gap = (6 * resources.displayMetrics.density).toInt()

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
        for ((idx, row) in rows(maxW).withIndex()) {
            h += row.maxOf { it.measuredHeight }
            if (idx > 0) h += gap
        }
        setMeasuredDimension(View.MeasureSpec.getSize(widthSpec), h + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l - paddingLeft - paddingRight
        var y = paddingTop
        for (row in rows(maxW)) {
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
