package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.JsonReader
import android.util.JsonToken
import android.util.LruCache
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.io.StringReader
import kotlin.math.max

internal data class TerminalAppearance(
    val px: Int = 24,
    val outline: Boolean = true,
    val fixedColor: Int? = null,
    val textFont: Int = 0,
    val symbols: Int = 2,
    val transparentCells: Boolean = false,
    val shadow: Boolean = false,
    val shadowColor: Int? = null,
)

internal data class TerminalCell(
    val x: Int,
    val y: Int,
    val width: Int,
    val text: String,
    val color: Int,
    val background: Int?,
    val flags: Int,
)

internal data class SixelTile(val image: Int, val x: Int, val y: Int, val source: android.graphics.RectF, val padding: android.graphics.Rect)

internal data class TerminalFrame(
    val status: String,
    val cells: List<TerminalCell>,
    val cursor: Pair<Int, Int>?,
    val tiles: List<SixelTile> = emptyList(),
    val images: List<Bitmap?> = emptyList(),
) {
    companion object {
        fun decode(json: String, load: (Int, String) -> Bitmap? = { _, _ -> null }): TerminalFrame {
            val tiles = ArrayList<SixelTile>()
            val images = ArrayList<Bitmap?>()
            var status = ""
            var cursor: Pair<Int, Int>? = null
            val cells = ArrayList<TerminalCell>()
            JsonReader(StringReader(json)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) when (reader.nextName()) {
                    "status" -> status = reader.nextString()
                    "cursor" ->
                        if (reader.peek() == JsonToken.NULL) reader.nextNull()
                        else {
                            reader.beginArray()
                            cursor = reader.nextInt() to reader.nextInt()
                            reader.endArray()
                        }
                    "images" -> {
                        reader.beginArray()
                        while (reader.hasNext()) images.add(load(images.size, reader.nextString()))
                        reader.endArray()
                    }
                    "tiles" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val index = reader.nextInt()
                            val x = reader.nextInt()
                            val y = reader.nextInt()
                            fun coord() = reader.nextDouble().toFloat()
                            val rect = android.graphics.RectF(coord(), coord(), coord(), coord())
                            reader.beginArray()
                            val pad = android.graphics.Rect(reader.nextInt(), reader.nextInt(), reader.nextInt(), reader.nextInt())
                            reader.endArray()
                            reader.endArray()
                            tiles.add(SixelTile(index, x, y, rect, pad))
                        }
                        reader.endArray()
                    }
                    "cells" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val x = reader.nextInt()
                            val y = reader.nextInt()
                            val w = reader.nextInt()
                            val text = reader.nextString()
                            val color = reader.nextInt() or Color.BLACK
                            val bg =
                                if (reader.peek() == JsonToken.NULL) {
                                    reader.nextNull()
                                    null
                                } else reader.nextInt() or Color.BLACK
                            cells.add(TerminalCell(x, y, w, text, color, bg, reader.nextInt()))
                            reader.endArray()
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
                reader.endObject()
            }
            return TerminalFrame(status, cells, cursor, tiles, images)
        }
    }
}

internal data class TerminalGrid(val cols: Int, val rows: Int, val width: Int, val height: Int)

internal fun terminalGrid(width: Int, height: Int, px: Int) =
    TerminalGrid(
        (width / ((px + 1) / 2)).coerceIn(2, 683),
        (height / (px + 4)).coerceIn(1, 256),
        width.coerceAtLeast(1),
        height.coerceAtLeast(1),
    )

internal fun terminalOutlineColor(fg: Int): Int {
    val hsv = FloatArray(3)
    Color.colorToHSV(fg, hsv)
    val light = Color.luminance(fg) > .32f
    if (hsv[1] < .12f) return if (light) Color.rgb(25, 25, 25) else Color.WHITE
    hsv[0] = (hsv[0] + 180f) % 360f
    hsv[1] = if (light) .85f else .62f
    hsv[2] = if (light) .27f else 1f
    return Color.HSVToColor(hsv)
}

internal class TerminalScreenView(
    context: Context,
    private val geometry: (TerminalGrid) -> Unit,
    private val activate: () -> Unit,
    private val keys: (KeyEvent) -> Boolean,
) : View(context) {
    private val imageSrc = android.graphics.Rect()
    private val imageDst = android.graphics.Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private data class Glyph(val image: Bitmap, val left: Int, val top: Int)

    private data class GlyphKey(
        val slot: Int,
        val cp: Int,
        val px: Int,
        val fg: Int,
        val edge: Int,
    )

    private data class MaskKey(val slot: Int, val cp: Int, val size: Int)

    private val masks =
        object : LruCache<MaskKey, ByteArray>(2 * 1024 * 1024) {
            override fun sizeOf(key: MaskKey, value: ByteArray) = value.size + 32
        }
    private val autoColors =
        object : LruCache<Int, Int>(256) {
            override fun create(key: Int) = terminalOutlineColor(key)
        }
    private val cache =
        object : LruCache<GlyphKey, Glyph>(4 * 1024 * 1024) {
            override fun sizeOf(key: GlyphKey, value: Glyph) = value.image.allocationByteCount
        }
    var preedit: String = ""
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var frame: TerminalFrame? = null
        set(value) {
            field = value
            invalidate()
        }

    var appearance = TerminalAppearance()
        set(value) {
            if (field == value) return
            field = value
            reportSize()
            invalidate()
        }

    init {
        isFocusableInTouchMode = true
        isClickable = true
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (preImeShortcut(event)) return true
        return super.onKeyPreIme(keyCode, event)
    }

    var preImeShortcut: (KeyEvent) -> Boolean = { false }

    override fun onKeyDown(keyCode: Int, event: KeyEvent) =
        keys(event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent) =
        keys(event) || super.onKeyUp(keyCode, event)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            requestFocus()
            activate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        reportSize()
    }

    fun fontsChanged() {
        masks.evictAll()
        cache.evictAll()
        invalidate()
    }

    private fun reportSize() {
        if (width > 0 && height > 0) geometry(terminalGrid(width, height, appearance.px))
    }

    private fun symbol(c: Int) =
        c in 0xe000..0xf8ff || c in 0xf0000..0xffffd || c in 0x100000..0x10fffd

    private fun raster(key: GlyphKey): Glyph? {
        cache.get(key)?.let {
            return it
        }
        val mask = MaskKey(key.slot, key.cp, key.px)
        val bytes =
            masks.get(mask)
                ?: (NativeBridge.nativeTerminalGlyph(key.slot, key.cp, key.px) ?: byteArrayOf())
                    .also { masks.put(mask, it) }
        if (bytes.isEmpty()) return null
        fun word(i: Int) = ((bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8))
        val w = word(4)
        val h = word(6)
        val colors = IntArray(w * h)
        for (i in colors.indices) {
            val alpha = bytes[8 + i * 2].toInt() and 255
            if (alpha == 0) continue
            val f = bytes[9 + i * 2].toInt() and 255
            fun channel(shift: Int): Int {
                val fill = (key.fg ushr shift) and 255
                val edge = (key.edge ushr shift) and 255
                if (fill == edge || f == alpha) return fill
                if (f == 0) return edge
                return encoded[(linear[fill] * f + linear[edge] * (alpha - f) + alpha / 2) / alpha]
            }
            colors[i] = Color.argb(alpha, channel(16), channel(8), channel(0))
        }
        val glyph =
            Glyph(Bitmap.createBitmap(colors, w, h, Bitmap.Config.ARGB_8888), word(0), word(2))
        cache.put(key, glyph)
        return glyph
    }

    private companion object {
        val linear =
            IntArray(256) { v ->
                val s = v / 255.0
                kotlin.math
                    .round(
                        4095 * (if (s <= .04045) s / 12.92 else Math.pow((s + .055) / 1.055, 2.4))
                    )
                    .toInt()
            }
        val encoded =
            IntArray(4096) { v ->
                val l = v / 4095.0
                kotlin.math
                    .round(
                        255 *
                            (if (l <= .0031308) l * 12.92
                            else 1.055 * Math.pow(l, 1.0 / 2.4) - .055)
                    )
                    .toInt()
            }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.contentDescription = "専用端末の本文"
        val rows = frame?.cells?.groupBy { it.y } ?: return
        info.text =
            rows.values.joinToString("\n") { row ->
                buildString {
                    var col = 0
                    for (cell in row) {
                        repeat((cell.x - col).coerceAtLeast(0)) { append(' ') }
                        append(cell.text)
                        col = cell.x + cell.width
                    }
                }
            }
    }

    override fun onDraw(canvas: Canvas) {
        val state = frame ?: return
        val px = appearance.px
        val cw = (px + 1) / 2
        val ch = px + 4
        for (c in state.cells) {
            if (!appearance.transparentCells && c.background != null) {
                paint.color = c.background
                canvas.drawRect(
                    (c.x * cw).toFloat(),
                    (c.y * ch).toFloat(),
                    ((c.x + c.width) * cw).toFloat(),
                    ((c.y + 1) * ch).toFloat(),
                    paint,
                )
            }
        }
        // Draw every shadow before any foreground so a neighbouring cell can never cover a thin
        // stroke.
        fun drawGlyphs(shadows: Boolean) {
            val delta = if (shadows) max(1, (px + 8) / 12).toFloat() else 0f
            for (c in state.cells) {
                val x = (c.x * cw).toFloat() + delta
                val baseline = (c.y * ch + px * .88f + 2) + delta
                if (c.text.isNotBlank()) {
                    val cp = c.text.codePointAt(0)
                    val body =
                        if (appearance.textFont == 0 && c.flags and 1 != 0) 1
                        else appearance.textFont
                    val slot =
                        if (symbol(cp) && appearance.symbols >= 0) appearance.symbols else body
                    val ink =
                        if (shadows) appearance.shadowColor ?: autoColors.get(c.color) else c.color
                    val edge =
                        if (!shadows && appearance.outline)
                            appearance.fixedColor ?: autoColors.get(c.color)
                        else ink
                    val glyph =
                        if (c.text.length == Character.charCount(cp))
                            raster(GlyphKey(slot, cp, px, ink, edge))
                                ?: run {
                                    val fallback = if (slot == body) appearance.symbols else body
                                    if (fallback >= 0 && fallback != slot)
                                        raster(GlyphKey(fallback, cp, px, ink, edge))
                                    else null
                                }
                        else null
                    if (glyph != null) {
                        paint.color = Color.WHITE
                        canvas.drawBitmap(glyph.image, x + glyph.left, baseline - glyph.top, paint)
                    } else {
                        paint.color = ink
                        paint.textSize = px.toFloat()
                        paint.typeface =
                            Typeface.create(
                                Typeface.MONOSPACE,
                                when (c.flags and 5) {
                                    1 -> Typeface.BOLD
                                    4 -> Typeface.ITALIC
                                    5 -> Typeface.BOLD_ITALIC
                                    else -> Typeface.NORMAL
                                },
                            )
                        canvas.drawText(c.text, x, baseline, paint)
                    }
                }
                if (!shadows && c.flags and 2 != 0) {
                    paint.color = c.color
                    canvas.drawRect(
                        x,
                        baseline + 1,
                        x + c.width * cw,
                        baseline + max(2, px / 12),
                        paint,
                    )
                }
            }
        }
        if (appearance.shadow) drawGlyphs(true)
        drawGlyphs(false)
        for (tile in state.tiles) {
            val image = state.images.getOrNull(tile.image) ?: continue
            val r = tile.source
            imageSrc.set(Math.round(r.left * image.width), Math.round(r.top * image.height),
                Math.round(r.right * image.width), Math.round(r.bottom * image.height))
            val pad = tile.padding
            imageDst.set(tile.x * cw + pad.left, tile.y * ch + pad.top,
                (tile.x + 1) * cw - pad.right, (tile.y + 1) * ch - pad.bottom)
            if (!imageSrc.isEmpty && !imageDst.isEmpty) canvas.drawBitmap(image, imageSrc, imageDst, null)
        }
        state.cursor?.let { (x, y) ->
            if (preedit.isNotEmpty()) {
                paint.typeface = Typeface.MONOSPACE
                paint.textSize = px.toFloat()
                val left =
                    (x * cw)
                        .toFloat()
                        .coerceAtMost((width - paint.measureText(preedit)).coerceAtLeast(0f))
                val top = (y * ch).toFloat()
                paint.color = Color.rgb(32, 40, 48)
                canvas.drawRect(left, top, left + paint.measureText(preedit), top + ch, paint)
                paint.color = Color.WHITE
                paint.isUnderlineText = true
                canvas.drawText(preedit, left, top + px * .88f + 2, paint)
                paint.isUnderlineText = false
            }
            paint.color = Color.WHITE
            canvas.drawRect(
                (x * cw).toFloat(),
                ((y + 1) * ch - 2).toFloat(),
                ((x + 1) * cw).toFloat(),
                ((y + 1) * ch).toFloat(),
                paint,
            )
        }
    }
}
