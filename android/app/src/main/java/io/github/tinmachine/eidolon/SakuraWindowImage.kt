package io.github.tinmachine.eidolon

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.view.PixelCopy
import android.view.Surface
import kotlin.math.roundToInt

/** A single, downscaled copy of the content rectangle. PixelCopy owns the request until callback. */
internal class SakuraWindowImage(
    private val surface: Surface,
    private val content: Rect,
    val visible: (Boolean) -> Unit,
    val current: () -> Boolean,
) {
    fun request(handler: Handler, done: (Bitmap?) -> Unit) {
        val scale = minOf(1f, 768f / maxOf(content.width(), content.height()))
        val bitmap = Bitmap.createBitmap((content.width()*scale).roundToInt().coerceAtLeast(1),
            (content.height()*scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface, content, bitmap, { code ->
                if (code == PixelCopy.SUCCESS) done(bitmap)
                else { bitmap.recycle(); done(null) }
            }, handler)
        } catch (failure: RuntimeException) {
            bitmap.recycle()
            throw failure
        }
    }
}
