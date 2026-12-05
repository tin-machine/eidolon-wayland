package io.github.tinmachine.eidolon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal enum class OpticalEffect(val durationMs: Int, val direction: MotionDirection? = null) {
    FADE(120), LINE(180), WIREFRAME(180), PARTICLES(300), SCANLINE(220, MotionDirection.DOWN);

    val requiresImage get() = this == FADE || this == SCANLINE
}

/** Owns window-image quads first, then untextured line, outline, or scan-head quads. */
internal class OpticalPreviewGeometry private constructor(
    private val opening: Boolean,
    private val theme: OpticalMotionTheme,
    private val layout: Layout,
) : MotionPreviewGeometry(layout.image.map { it.bounds } + layout.light.map { it.bounds }), WindowMaskGeometry {

    constructor(opening: Boolean, theme: OpticalMotionTheme, direction: MotionDirection,
                artwork: List<PreviewRectangle>, footprint: WindowMotionFootprint? = null) :
        this(opening, theme, layout(theme.effect, artwork, direction, footprint))

    private data class Quad(val bounds: PreviewRectangle, val arrival: Float = 0f)
    private data class Layout(val image: List<Quad>, val light: List<Quad>)

    override val imageIndexCount = layout.image.size * 6
    private var previous = -1f

    init {
        layout.image.forEachIndexed { index, quad -> windowUvs(index, quad.bounds) }
        update(0f)
    }

    override fun update(elapsedMs: Float): Boolean {
        val progress = (elapsedMs / theme.durationMs).coerceIn(0f, 1f)
        if (progress == previous) return false
        previous = progress
        val visible = if (opening) progress else 1f - progress
        val scale = if (theme.effect == OpticalEffect.LINE) visible * visible else 1f
        layout.image.forEachIndexed { index, quad ->
            val bounds = quad.bounds
            val opacity = when (theme.effect) {
                OpticalEffect.FADE -> ease(visible)
                OpticalEffect.WIREFRAME -> if (opening) ease((progress - .22f) / .66f) else 1f - ease(progress / .63f)
                OpticalEffect.SCANLINE -> {
                    val scanned = ease((progress - quad.arrival) / SOFT_WIDTH)
                    if (opening) scanned else 1f - scanned
                }
                else -> 1f
            }
            if (opacity == 0f || scale == 0f) positions.fill(0f, index * 12, index * 12 + 12)
            else rectangle(index, if (scale == 1f) bounds else bounds.copy(top = bounds.top * scale,
                bottom = bounds.bottom * scale))
            rectangleOpacity(index, bounds.color, opacity)
        }
        layout.light.forEachIndexed { index, quad ->
            val opacity = when (theme.effect) {
                OpticalEffect.LINE -> (1f - visible) * ease(progress * 12) * ease((1f - progress) * 12)
                OpticalEffect.WIREFRAME -> sin(PI.toFloat() * progress).coerceAtLeast(0f) *
                    if (opening) 1f else .88f
                OpticalEffect.SCANLINE -> (1f - abs(progress - quad.arrival - .036f) * 25f).coerceIn(0f, 1f) *
                    ease(progress * 20) * ease((1f - progress) * 20) * .88f
                else -> 0f
            }
            val target = layout.image.size + index
            if (opacity == 0f) positions.fill(0f, target * 12, target * 12 + 12)
            else rectangle(target, quad.bounds)
            rectangleOpacity(target, quad.bounds.color, opacity)
        }
        return true
    }

    companion object {
        private const val WIDTH = .62f
        private const val HEIGHT = .388f
        private const val SOFT_WIDTH = .077f

        private fun ease(value: Float): Float {
            val p = value.coerceIn(0f, 1f)
            return p * p * (3f - 2f * p)
        }

        private fun layout(effect: OpticalEffect, artwork: List<PreviewRectangle>, direction: MotionDirection,
                           footprint: WindowMotionFootprint?): Layout {
            val cyan = 0xff83efff.toInt()
            fun light(x0: Float, y0: Float, x1: Float, y1: Float, color: Int = cyan) =
                Quad(PreviewRectangle(x0, y0, x1, y1, -.012f, color))
            val light = when (effect) {
                OpticalEffect.LINE -> listOf(
                    light(-.31f, -.011f, .31f, .011f, 0xff246293.toInt()),
                    light(-.305f, -.003f, .305f, .003f),
                )
                OpticalEffect.WIREFRAME -> closingWindowArtwork.map { Quad(it.copy(color = cyan, z = -.012f)) } +
                    listOf(
                        light(-.307f, .148f, .307f, .150f, 0xff459ac2.toInt()),
                        light(-.265f, .154f, -.205f, .161f),
                        light(.246f, .154f, .283f, .161f),
                        light(-.308f, -.188f, -.263f, -.182f),
                        light(.263f, -.188f, .308f, -.182f),
                    )
                else -> emptyList()
            }
            if (effect != OpticalEffect.SCANLINE) return Layout(artwork.map { Quad(it) }, light)

            val aspect = footprint?.let { it.width / it.height } ?: WIDTH / HEIGHT
            val dx = direction.x * aspect
            val dy = direction.y
            val extent = abs(dx) + abs(dy)
            val dw = WIDTH / 32
            val dh = HEIGHT / 20
            val full = PreviewRectangle(-WIDTH / 2, -HEIGHT / 2, WIDTH / 2, HEIGHT / 2, -.012f, cyan)
            fun grid(bounds: List<PreviewRectangle>) = buildList {
                for (r in bounds) for (row in 0 until 20) for (column in 0 until 32) {
                    val x = column * dw - WIDTH / 2
                    val y = row * dh - HEIGHT / 2
                    val left = max(x, r.left)
                    val right = min(x + dw, r.right)
                    val bottom = max(y, r.bottom)
                    val top = min(y + dh, r.top)
                    if (left >= right || bottom >= top) continue
                    val nx = 2 * (column + .5f) / 32 - 1
                    val ny = 2 * (row + .5f) / 20 - 1
                    val arrival = (.5f + (nx * dx + ny * dy) / (2 * extent)) * (1f - SOFT_WIDTH)
                    add(Quad(r.copy(left = left, bottom = bottom, right = right, top = top), arrival))
                }
            }
            return Layout(grid(artwork), grid(listOf(full)))
        }
    }
}
