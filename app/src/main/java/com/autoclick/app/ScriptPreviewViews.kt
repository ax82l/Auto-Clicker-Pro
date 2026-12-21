package com.autoclick.app

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.autoclick.core.DryEvent
import com.autoclick.core.DryRun
import com.autoclick.core.ScreenInfo
import kotlin.math.max
import kotlin.math.min

/**
 * Plays back a simulated run of the whole script on an empty screen: every gesture is drawn
 * where and as the script does it. Long pauses are shortened so the playback stays watchable.
 */
class ScriptPreviewCanvas(
    context: Context,
    private val result: DryRun.Result,
    private val screen: ScreenInfo
) : View(context) {

    private val density = resources.displayMetrics.density
    private var progress = 1f

    private val events: List<DryEvent> = result.events
    private val displayStart = LongArray(events.size)
    private val displayEnd = LongArray(events.size)
    private val displayTotal: Long

    init {
        var disp = 0L
        var prevEnd = 0L
        for ((i, e) in events.withIndex()) {
            val gap = max(0L, e.startMs - prevEnd)
            disp += min(gap, MAX_GAP_MS)
            displayStart[i] = disp
            displayEnd[i] = disp + max(e.endMs - e.startMs, MIN_EVENT_MS)
            disp = displayEnd[i]
            prevEnd = e.endMs
        }
        displayTotal = disp
    }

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
        strokeWidth = 4 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val faded = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55222222
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val finger = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x553D8BFF }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222222.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF555555.toInt()
        textSize = 12 * density
    }
    private val warn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFD32F2F.toInt()
        textSize = 12 * density
    }
    private val path = Path()

    fun replay() {
        animator.cancel()
        // Real speed, but a very long script is squeezed into 90 seconds.
        animator.setDuration(min(max(displayTotal, 800L), 90_000L))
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
        val t = progress * displayTotal
        var current = 0

        // only the recent finished gestures stay visible, or the screen turns black
        val firstShown = max(0, events.size - 60)
        for (i in firstShown until events.size) {
            if (displayStart[i] > t) break
            current = i + 1
            val e = events[i]
            val rawDur = max(e.endMs - e.startMs, 1L)
            val displayDur = displayEnd[i] - displayStart[i]
            val local = t - displayStart[i]
            val active = local < displayDur
            val k = displayDur.toFloat() / rawDur // slow-down factor of very short gestures

            for (s in e.strokes) {
                val n = s.points.size
                val p = if (!active) {
                    1f
                } else {
                    ((local / k - s.startMs) / max(s.durationMs, 1)).coerceIn(0f, 1f)
                }
                if (n == 1) {
                    val px = s.points[0].x * sx
                    val py = s.points[0].y * sy
                    canvas.drawCircle(px, py, 6 * density, if (active) dot else faded)
                    if (active && p < 1f) canvas.drawCircle(px, py, 20 * density, finger)
                } else {
                    val f = p * (n - 1)
                    val seg = f.toInt().coerceAtMost(n - 2)
                    val frac = f - seg
                    val a = s.points[seg]
                    val b = s.points[seg + 1]
                    val cx = (a.x + (b.x - a.x) * frac) * sx
                    val cy = (a.y + (b.y - a.y) * frac) * sy
                    path.reset()
                    path.moveTo(s.points[0].x * sx, s.points[0].y * sy)
                    for (q in 1..seg) path.lineTo(s.points[q].x * sx, s.points[q].y * sy)
                    path.lineTo(cx, cy)
                    canvas.drawPath(path, if (active) ink else faded)
                    if (active && p < 1f) canvas.drawCircle(cx, cy, 20 * density, finger)
                }
            }
        }

        val seconds = (progress * result.totalMs) / 1000f
        canvas.drawText(
            "Gesture $current of ${events.size}   ·   ${"%.1f".format(seconds)} s of ${"%.1f".format(result.totalMs / 1000f)} s",
            16 * density, 48 * density, text
        )
        var y = 68 * density
        if (result.truncated) {
            canvas.drawText("The simulation was cut off (endless loop or a very long script).", 16 * density, y, warn)
            y += 18 * density
        }
        if (result.error != null) {
            canvas.drawText("Stopped by an error — ${result.error}", 16 * density, y, warn)
        }
    }

    private companion object {
        const val MAX_GAP_MS = 500L
        const val MIN_EVENT_MS = 250L
    }
}

object ScriptPreviewDialog {
    /**
     * [pixelMatch] is what pixel / image / color checks answered in the simulation;
     * [onToggleMatch] is called with the opposite answer when the user flips it.
     */
    fun show(
        activity: Activity,
        result: DryRun.Result,
        pixelMatch: Boolean,
        onToggleMatch: (Boolean) -> Unit
    ) {
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val canvas = ScriptPreviewCanvas(activity, result, ScreenUtil.info(activity))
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
        val match = Button(activity)
        match.text = if (pixelMatch) "Screen checks: match" else "Screen checks: no match"
        match.isAllCaps = false
        match.setOnClickListener {
            dialog.dismiss()
            onToggleMatch(!pixelMatch)
        }
        val close = Button(activity)
        close.text = "Close"
        close.isAllCaps = false
        close.setOnClickListener { dialog.dismiss() }
        bar.addView(replay)
        bar.addView(match)
        bar.addView(close)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = (24 * activity.resources.displayMetrics.density).toInt()
        root.addView(bar, lp)

        dialog.setContentView(root)
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}
