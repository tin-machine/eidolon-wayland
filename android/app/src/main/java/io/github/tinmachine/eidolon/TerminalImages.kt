package io.github.tinmachine.eidolon

import android.graphics.Bitmap
import android.util.LruCache
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Owned by one model worker. Each distinct Sixel is transferred once while cached. */
internal class TerminalImages(private val session: Long) {
    private val cache = LruCache<String, Bitmap>(8)

    fun load(index: Int, key: String): Bitmap? {
        cache.get(key)?.let { return it }
        val bytes = NativeBridge.nativePtyImage(session, index) ?: return null
        if (bytes.size < 8) return null
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val width = data.int
        val height = data.int
        if (width !in 1..512 || height !in 1..512 || data.remaining() != width * height * 4) return null
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.copyPixelsFromBuffer(data)
            cache.put(key, it)
        }
    }
}
