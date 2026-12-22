package com.autoclick.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/**
 * Icons are generated at build time from the PNGs in the repository's Icons/ folder. A
 * missing file is not an error: the caller then shows its text glyph.
 */
object Icons {
    fun get(context: Context, name: String, sizeDp: Int): Drawable? {
        val res = context.resources
        val id = res.getIdentifier("ic_$name", "drawable", context.packageName)
        if (id == 0) return null
        val source = (context.getDrawable(id) as? BitmapDrawable)?.bitmap ?: return context.getDrawable(id)
        val px = (sizeDp * res.displayMetrics.density).toInt()
        return BitmapDrawable(res, Bitmap.createScaledBitmap(source, px, px, true))
    }
}
