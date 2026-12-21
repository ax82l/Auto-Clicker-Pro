package com.autoclick.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Shows a screenshot. Drag a rectangle and press Save to store that part as a template image
 * (used by 'find'). Tap a point to see its coordinates and color (copy them for 'pixel' checks).
 */
class TemplateCaptureActivity : Activity() {

    companion object {
        const val EXTRA_SHOT = "shot"
    }

    private lateinit var shot: Bitmap
    private lateinit var select: SelectView
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_SHOT)
        val bmp = if (path != null) BitmapFactory.decodeFile(path) else null
        if (bmp == null) {
            Toast.makeText(this, "No screenshot", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        shot = bmp

        val root = FrameLayout(this)
        select = SelectView(this, shot)
        select.onPick = { x, y, rgb ->
            info.text = "x=$x  y=$y  color=" + "#%06X".format(rgb)
        }
        root.addView(select, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.VERTICAL
        bar.setBackgroundColor(0xDD000000.toInt())
        bar.setPadding(dp(8), dp(6), dp(8), dp(6))

        info = TextView(this)
        info.setTextColor(Color.WHITE)
        info.textSize = 13f
        info.text = "Drag to select a region to save. Tap a point to read its color."
        bar.addView(info)

        val row = LinearLayout(this)
        row.addView(button("Save region") { saveRegion() }, weighted())
        row.addView(button("Copy pixel") { copyPixel() }, weighted())
        row.addView(button("Close") { finish() }, weighted())
        bar.addView(row)

        root.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(root)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun weighted() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun button(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.textSize = 13f
        b.setOnClickListener { onClick() }
        return b
    }

    private fun saveRegion() {
        val r = select.selection()
        if (r == null || r.width() < 4 || r.height() < 4) {
            Toast.makeText(this, "Drag to select a region first", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this)
        input.setSingleLine(true)
        input.hint = "template name (e.g. coin)"
        AlertDialog.Builder(this)
            .setTitle("Save template")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Give it a name", Toast.LENGTH_SHORT).show()
                } else {
                    val crop = Bitmap.createBitmap(shot, r.left, r.top, r.width(), r.height())
                    TemplateStore.save(this, name, crop)
                    val clean = TemplateStore.clean(name)
                    copy("find $clean sim 90")
                    Toast.makeText(
                        this,
                        "Saved. Use:  if find $clean sim 90  (copied)",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyPixel() {
        val p = select.picked()
        if (p == null) {
            Toast.makeText(this, "Tap a point first", Toast.LENGTH_SHORT).show()
            return
        }
        copy("pixel ${p.first} ${p.second} " + "#%06X".format(select.pickedColor()))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun copy(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("autoclick", text))
    }
}

/** The screenshot, fitted to the view, with a selection rectangle and a crosshair. */
private class SelectView(context: Context, private val bmp: Bitmap) : View(context) {

    var onPick: ((Int, Int, Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val paintBmp = Paint(Paint.FILTER_BITMAP_FLAG)
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E676.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
    }
    private val dim = Paint().apply { color = 0x66000000 }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF1744.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }

    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var downX = 0f
    private var downY = 0f
    private var curX = 0f
    private var curY = 0f
    private var dragging = false
    private var sel: RectF? = null
    private var pick: Pair<Int, Int>? = null
    private var pickRgb = 0

    /** Selection in image pixels, clamped to the image. */
    fun selection(): android.graphics.Rect? {
        val r = sel ?: return null
        val l = max(0, r.left.toInt())
        val t = max(0, r.top.toInt())
        val rr = min(bmp.width, r.right.toInt())
        val b = min(bmp.height, r.bottom.toInt())
        return if (rr > l && b > t) android.graphics.Rect(l, t, rr, b) else null
    }

    fun picked(): Pair<Int, Int>? = pick

    fun pickedColor(): Int = pickRgb

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        scale = min(w / bmp.width.toFloat(), h / bmp.height.toFloat())
        offX = (w - bmp.width * scale) / 2
        offY = (h - bmp.height * scale) / 2
    }

    private fun toImageX(vx: Float) = (vx - offX) / scale
    private fun toImageY(vy: Float) = (vy - offY) / scale

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                curX = e.x
                curY = e.y
                dragging = true
            }
            MotionEvent.ACTION_MOVE -> {
                curX = e.x
                curY = e.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                val moved = abs(e.x - downX) > 12 * density || abs(e.y - downY) > 12 * density
                if (moved) {
                    sel = RectF(
                        toImageX(min(downX, e.x)), toImageY(min(downY, e.y)),
                        toImageX(max(downX, e.x)), toImageY(max(downY, e.y))
                    )
                } else {
                    val x = toImageX(e.x).toInt()
                    val y = toImageY(e.y).toInt()
                    if (x in 0 until bmp.width && y in 0 until bmp.height) {
                        pick = x to y
                        pickRgb = bmp.getPixel(x, y) and 0xFFFFFF
                        onPick?.invoke(x, y, pickRgb)
                    }
                }
                invalidate()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.translate(offX, offY)
        canvas.scale(scale, scale)
        canvas.drawBitmap(bmp, 0f, 0f, paintBmp)
        canvas.restore()

        val shown: RectF? = if (dragging) {
            RectF(min(downX, curX), min(downY, curY), max(downX, curX), max(downY, curY))
        } else {
            sel?.let {
                RectF(it.left * scale + offX, it.top * scale + offY, it.right * scale + offX, it.bottom * scale + offY)
            }
        }
        if (shown != null) {
            canvas.drawRect(0f, 0f, width.toFloat(), shown.top, dim)
            canvas.drawRect(0f, shown.bottom, width.toFloat(), height.toFloat(), dim)
            canvas.drawRect(0f, shown.top, shown.left, shown.bottom, dim)
            canvas.drawRect(shown.right, shown.top, width.toFloat(), shown.bottom, dim)
            canvas.drawRect(shown, box)
        }
        pick?.let { p ->
            val cx = p.first * scale + offX
            val cy = p.second * scale + offY
            canvas.drawCircle(cx, cy, 10 * density, cross)
            canvas.drawLine(cx - 18 * density, cy, cx + 18 * density, cy, cross)
            canvas.drawLine(cx, cy - 18 * density, cx, cy + 18 * density, cross)
        }
    }
}
