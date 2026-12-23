package com.autoclick.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.Display
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Screen refresh timing, used to replay a touch at the same point of a frame. */
object Vsync {
    fun periodUs(ctx: Context): Long {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val hz = dm.getDisplay(Display.DEFAULT_DISPLAY)?.refreshRate ?: 60f
        return Math.round(1_000_000.0 / hz)
    }

    /** Time of the next refresh, on the System.nanoTime clock. */
    suspend fun next(): Long = suspendCoroutine { cont ->
        Handler(Looper.getMainLooper()).post {
            Choreographer.getInstance().postFrameCallback { cont.resume(it) }
        }
    }
}
