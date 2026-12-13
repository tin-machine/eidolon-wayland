package io.github.tinmachine.eidolon

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.LruCache
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.max
import org.json.JSONObject

internal data class TerminalAppearance(
    val px: Int = 24,
    val outline: Boolean = true,
    val fixedColor: Int? = null,
    val textFont: Int = 0,
    val symbols: Int = 2,
    val transparentCells: Boolean = false,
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

internal data class TerminalFrame(
    val status: String,
    val cells: List<TerminalCell>,
    val cursor: Pair<Int, Int>?,
) {
    companion object {
        fun decode(json: String): TerminalFrame {
            val root = JSONObject(json)
            val raw = root.getJSONArray("cells")
            val cells =
                List(raw.length()) { i ->
                    val a = raw.getJSONArray(i)
                    TerminalCell(
                        a.getInt(0),
                        a.getInt(1),
                        a.getInt(2),
                        a.getString(3),
                        a.getInt(4) or Color.BLACK,
                        if (a.isNull(5)) null else a.getInt(5) or Color.BLACK,
                        a.getInt(6),
                    )
                }
            val c = root.optJSONArray("cursor")
            return TerminalFrame(
                root.getString("status"),
                cells,
                c?.let { it.getInt(0) to it.getInt(1) },
            )
        }
    }
}

internal data class TerminalGrid(val cols: Int, val rows: Int, val width: Int, val height: Int)

internal fun terminalGrid(width: Int, height: Int, px: Int) =
    TerminalGrid(
        (width / ((px + 1) / 2)).coerceIn(2, 512),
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
        for (c in state.cells) {
            val x = (c.x * cw).toFloat()
            val baseline = (c.y * ch + px * .88f + 2)
            if (c.text.isNotBlank()) {
                val cp = c.text.codePointAt(0)
                val body =
                    if (appearance.textFont == 0 && c.flags and 1 != 0) 1 else appearance.textFont
                val slot = if (symbol(cp) && appearance.symbols >= 0) appearance.symbols else body
                val edge =
                    if (appearance.outline) appearance.fixedColor ?: autoColors.get(c.color)
                    else c.color
                val glyph =
                    if (c.text.length == Character.charCount(cp))
                        raster(GlyphKey(slot, cp, px, c.color, edge))
                            ?: run {
                                val fallback = if (slot == body) appearance.symbols else body
                                if (fallback >= 0 && fallback != slot)
                                    raster(GlyphKey(fallback, cp, px, c.color, edge))
                                else null
                            }
                    else null
                if (glyph != null) {
                    paint.color = Color.WHITE
                    canvas.drawBitmap(glyph.image, x + glyph.left, baseline - glyph.top, paint)
                } else {
                    paint.color = c.color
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
            if (c.flags and 2 != 0) {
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
        state.cursor?.let { (x, y) ->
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
