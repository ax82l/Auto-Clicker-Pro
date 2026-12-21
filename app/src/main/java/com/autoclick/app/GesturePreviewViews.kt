package com.autoclick.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.autoclick.core.BlockNode
import com.autoclick.core.GesturePreview
import com.autoclick.core.GesturePreviews
import com.autoclick.core.ScreenInfo
import kotlin.math.max
import kotlin.math.min

/**
 * Small thumbnail inside a touch block. It shows the shape of the gesture (fitted to the
 * box); tapping it opens the full-screen preview.
 */
class MiniPreview(context: Context, private val node: BlockNode) : View(context) {

    /** Called with the current preview, or null if it cannot be drawn (uses variables). */
    var onOpen: ((GesturePreview?) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var preview: GesturePreview? = GesturePreviews.ofNode(node)

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40000000 }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textSize = 18 * density
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()

    init {
        setOnClickListener { onOpen?.invoke(preview) }
    }

    fun refresh() {
        preview = GesturePreviews.ofNode(node)
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val s = (44 * density).toInt()
        setMeasuredDimension(s, s)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRoundRect(RectF(0f, 0f, w, h), 8 * density, 8 * density, bg)

        val p = preview
        if (p == null) {
            canvas.drawText("?", w / 2, h / 2 + 6 * density, label)
            return
        }

        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (stroke in p.strokes) {
            for (pt in stroke) {
                minX = min(minX, pt.x)
                maxX = max(maxX, pt.x)
                minY = min(minY, pt.y)
                maxY = max(maxY, pt.y)
            }
        }
        val pad = 9 * density
        val bw = max(maxX - minX, 1f)
        val bh = max(maxY - minY, 1f)
        val s = min((w - 2 * pad) / bw, (h - 2 * pad) / bh)
        val midX = (minX + maxX) / 2
        val midY = (minY + maxY) / 2

        for (stroke in p.strokes) {
            path.reset()
            stroke.forEachIndexed { i, pt ->
                val x = w / 2 + (pt.x - midX) * s
                val y = h / 2 + (pt.y - midY) * s
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, ink)
            val first = stroke.first()
            canvas.drawCircle(w / 2 + (first.x - midX) * s, h / 2 + (first.y - midY) * s, 3 * density, fill)
            if (stroke.size > 1) {
                val last = stroke.last()
                canvas.drawCircle(
                    w / 2 + (last.x - midX) * s, h / 2 + (last.y - midY) * s, 4 * density, ink
                )
            }
        }
    }
}

/** Full-screen animated drawing of a gesture, scaled from real screen pixels to this view. */
class PreviewCanvas(
    context: Context,
    private val preview: GesturePreview,
    private val screen: ScreenInfo
) : View(context) {

    private val density = resources.displayMetrics.density
    private var progress = 1f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        interpolator = LinearInterpolator()
        addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
    }

    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD6D6D6.toInt() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF222222.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val inkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt() }
    private val finger = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553D8BFF }
    private val ripple = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        color = 0xFF3D8BFF.toInt()
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF555555.toInt()
        textSize = 12 * density
    }
    private val path = Path()

    private fun totalMs(): Long = max(preview.durationMs.toLong(), 700L)

    /** 0..1 progress of stroke [i] on the shared timeline (strokes may start later and last different times). */
    private fun strokeProgress(i: Int): Float {
        val timeMs = this.progress * totalMs()
        val local = (timeMs - preview.startsMs[i]) / max(preview.durationsMs[i], 1)
        return local.coerceIn(0f, 1f)
    }

    fun replay() {
        animator.cancel()
        // Real duration, but never so short that you cannot see it.
        animator.setDuration(totalMs())
        animator.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        replay()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0xFFFAFAFA.toInt())

        val step = 28 * density
        var gy = step / 2
        while (gy < height) {
            var gx = step / 2
            while (gx < width) {
                canvas.drawCircle(gx, gy, 1.5f * density, grid)
                gx += step
            }
            gy += step
        }

        val sx = width / screen.width.toFloat()
        val sy = height / screen.height.toFloat()

        for ((si, stroke) in preview.strokes.withIndex()) {
            val progress = strokeProgress(si)
            val n = stroke.size
            if (n == 1) {
                // tap / hold: a dot with a ripple that spreads while the finger is down
                val px = stroke[0].x * sx
                val py = stroke[0].y * sy
                ripple.alpha = (255 * (1 - progress)).toInt().coerceIn(0, 255)
                canvas.drawCircle(px, py, (10 + 44 * progress) * density, ripple)
                canvas.drawCircle(px, py, 22 * density, finger)
                canvas.drawCircle(px, py, 7 * density, inkFill)
                canvas.drawText(
                    "(${stroke[0].x.toInt()}, ${stroke[0].y.toInt()})",
                    px + 16 * density, py - 16 * density, text
                )
            } else {
                val f = progress * (n - 1)
                val seg = f.toInt().coerceAtMost(n - 2)
                val t = f - seg
                val a = stroke[seg]
                val b = stroke[seg + 1]
                val cx = (a.x + (b.x - a.x) * t) * sx
                val cy = (a.y + (b.y - a.y) * t) * sy

                path.reset()
                path.moveTo(stroke[0].x * sx, stroke[0].y * sy)
                for (k in 1..seg) path.lineTo(stroke[k].x * sx, stroke[k].y * sy)
                path.lineTo(cx, cy)
                canvas.drawPath(path, ink)

                canvas.drawCircle(cx, cy, 22 * density, finger)
                canvas.drawText(
                    "(${stroke[0].x.toInt()}, ${stroke[0].y.toInt()})",
                    stroke[0].x * sx + 12 * density, stroke[0].y * sy - 12 * density, text
                )
                if (progress > 0.99f) {
                    val last = stroke[n - 1]
                    canvas.drawText(
                        "(${last.x.toInt()}, ${last.y.toInt()})",
                        last.x * sx + 12 * density, last.y * sy - 12 * density, text
                    )
                }
            }
        }

        canvas.drawText(
            preview.label + "  (scaled to fit this screen)",
            16 * density, 48 * density, text
        )
    }
}

object GesturePreviewDialog {
    fun show(activity: Activity, preview: GesturePreview) {
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val canvas = PreviewCanvas(activity, preview, ScreenUtil.info(activity))
        canvas.setOnClickListener { canvas.replay() }

        val root = FrameLayout(activity)
        root.addView(
            canvas,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        val bar = LinearLayout(activity)
        val replay = Button(activity)
        replay.text = "Replay"
        replay.isAllCaps = false
        replay.setOnClickListener { canvas.replay() }
        val close = Button(activity)
        close.text = "Close"
        close.isAllCaps = false
        close.setOnClickListener { dialog.dismiss() }
        bar.addView(replay)
        bar.addView(close)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = (32 * activity.resources.displayMetrics.density).toInt()
        root.addView(bar, lp)

        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}
