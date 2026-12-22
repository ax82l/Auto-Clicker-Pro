package com.autoclick.app

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.min

/**
 * Holds one child and lets you drag it around (one finger on empty space or past the touch
 * slop) and pinch to zoom (two fingers). Taps and text fields inside still work normally.
 */
class ZoomPanLayout(context: Context) : ViewGroup(context) {

    var scale = 1f
        private set

    private var tx = 0f
    private var ty = 0f
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var panning = false

    private val content: View? get() = if (childCount > 0) getChildAt(0) else null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomAround(detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    )

    // ------------------------------------------------------------------
    // public helpers
    // ------------------------------------------------------------------

    fun panBy(dx: Float, dy: Float) {
        tx += dx
        ty += dy
        clampAndApply()
    }

    /** Width added to the content beyond the screen (deeply nested blocks). */
    var extraWidth = 0
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    private var fitted = false
    private var animator: ValueAnimator? = null

    /** Shows everything; a second press goes back to 100 % at the top left. */
    fun toggleFit() {
        if (fitted) animateTo(1f, 0f, 0f, false) else fit(animate = true)
    }

    fun fit(animate: Boolean) {
        val c = content ?: return
        if (c.width == 0 || c.height == 0 || width == 0) return
        val margin = 12 * density
        val s = minOf(1f, (width - 2 * margin) / c.width, (height - 2 * margin) / c.height)
            .coerceAtLeast(MIN_SCALE)
        val x = (width - c.width * s) / 2
        val y = maxOf(0f, (height - c.height * s) / 2).coerceAtMost(margin)
        if (animate) animateTo(s, x, y, true) else {
            scale = s
            tx = x
            ty = y
            fitted = true
            clampAndApply()
        }
    }

    private fun animateTo(s: Float, x: Float, y: Float, fit: Boolean) {
        animator?.cancel()
        val s0 = scale
        val x0 = tx
        val y0 = ty
        fitted = fit
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            addUpdateListener {
                val f = it.animatedValue as Float
                scale = s0 + (s - s0) * f
                tx = x0 + (x - x0) * f
                ty = y0 + (y - y0) * f
                clampAndApply()
            }
            start()
        }
    }

    fun reset() {
        scale = 1f
        tx = 0f
        ty = 0f
        clampAndApply()
    }

    /** Scrolls so that [target] (a view inside the content) is visible. */
    fun reveal(target: View) {
        val c = content ?: return
        var y = 0f
        var v: View? = target
        while (v != null && v !== c) {
            y += v.top
            v = v.parent as? View
        }
        val margin = 24 * density
        val top = ty + y * scale
        val bottom = top + target.height * scale
        if (top < margin) {
            ty += margin - top
        } else if (bottom > height - margin) {
            ty -= bottom - (height - margin)
        }
        clampAndApply()
    }

    // ------------------------------------------------------------------
    // layout
    // ------------------------------------------------------------------

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        // The content may be taller than the screen, so give it unlimited height.
        content?.measure(
            MeasureSpec.makeMeasureSpec(w + extraWidth, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val c = content ?: return
        c.layout(0, 0, c.measuredWidth, c.measuredHeight)
        clampAndApply()
    }

    private fun zoomAround(factor: Float, fx: Float, fy: Float) {
        val newScale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        val k = newScale / scale
        fitted = false
        tx = fx - (fx - tx) * k
        ty = fy - (fy - ty) * k
        scale = newScale
        clampAndApply()
    }

    private fun clampAndApply() {
        val c = content ?: return
        // a whole screen of free room in every direction
        val cw = c.width * scale
        val ch = c.height * scale
        tx = tx.coerceIn(min(0f, width - cw) - width, width.toFloat())
        ty = ty.coerceIn(min(0f, height - ch) - height, height.toFloat())
        c.pivotX = 0f
        c.pivotY = 0f
        c.scaleX = scale
        c.scaleY = scale
        c.translationX = tx
        c.translationY = ty
    }

    // ------------------------------------------------------------------
    // touch
    // ------------------------------------------------------------------

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                panning = false
                animator?.cancel()
            }
            MotionEvent.ACTION_POINTER_DOWN -> return true // pinch
            MotionEvent.ACTION_MOVE -> {
                if (ev.pointerCount == 1 && !panning &&
                    (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop)
                ) {
                    panning = true
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = ev.x
                lastY = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && ev.pointerCount == 1) {
                    tx += ev.x - lastX
                    ty += ev.y - lastY
                    clampAndApply()
                }
                lastX = ev.x
                lastY = ev.y
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = if (ev.actionIndex == 0) 1 else 0
                lastX = ev.getX(i)
                lastY = ev.getY(i)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> panning = false
        }
        return true
    }

    private companion object {
        const val MIN_SCALE = 0.1f
        const val MAX_SCALE = 2.2f
    }
}
