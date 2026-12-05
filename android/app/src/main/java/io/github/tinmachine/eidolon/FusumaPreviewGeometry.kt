package io.github.tinmachine.eidolon

import kotlin.math.sqrt

/** Paper panels slide at constant scale and are clipped separately on either side of the seam. */
internal class FusumaPreviewGeometry(
    private val opening: Boolean,
    private val artwork: List<PreviewRectangle> = previewWindowArtwork,
) : MotionPreviewGeometry(artwork + doorArtwork + doorArtwork) {
    private data class Frame(val travel: Float, val showWindow: Boolean)

    private var previous: Frame? = null

    init {
        update(0f)
    }

    override fun update(elapsedMs: Float): Boolean {
        val frame = if (opening) {
            Frame(1f - eased((elapsedMs - OPEN_HOLD_MS) / SLIDE_MS), true)
        } else if (elapsedMs < COVER_MS) {
            Frame(eased((elapsedMs - CLOSE_HOLD_MS) / SLIDE_MS), true)
        } else {
            Frame(1f + eased((elapsedMs - COVER_MS - SEAM_HOLD_MS) / VANISH_MS), false)
        }
        if (previous == frame) return false
        if (previous?.showWindow != frame.showWindow) {
            if (frame.showWindow) artwork.forEachIndexed { index, bounds -> rectangle(index, bounds) }
            else positions.fill(0f, 0, artwork.size * 12)
        }
        val shift = (frame.travel - 1f) * HALF_WIDTH
        doorArtwork.forEachIndexed { index, piece ->
            val left = piece.left + shift
            val right = piece.right + shift
            val offset = artwork.size + index
            rectangle(offset, piece, left.coerceAtLeast(-HALF_WIDTH), right.coerceAtMost(0f))
            rectangle(offset + doorArtwork.size, piece, (-right).coerceAtLeast(0f), (-left).coerceAtMost(HALF_WIDTH))
        }
        previous = frame
        return true
    }

    companion object {
        private const val HALF_WIDTH = .31f
        private const val OPEN_HOLD_MS = 230
        private const val SLIDE_MS = 390
        private const val OPEN_WINDOW_MS = 500
        const val CLOSE_HOLD_MS = 570
        private const val SEAM_HOLD_MS = 110
        private const val VANISH_MS = 320
        private const val COVER_MS = CLOSE_HOLD_MS + SLIDE_MS
        const val OPEN_DURATION_MS = OPEN_HOLD_MS + SLIDE_MS + OPEN_WINDOW_MS
        const val CLOSE_DURATION_MS = COVER_MS + SEAM_HOLD_MS + VANISH_MS

        private fun eased(value: Float): Float {
            val t = value.coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private val doorArtwork = buildList {
            add(PreviewRectangle(-HALF_WIDTH, -.194f, 0f, .194f, -.016f, 0xff554739.toInt()))
            add(PreviewRectangle(-.304f, -.187f, -.006f, .187f, -.017f, 0xffe8ddbe.toInt()))
            // The black recessed pull sits low and close to the meeting edge. Build it from
            // narrow strips so clipping keeps the visible slice of the circle at full scale.
            val handleX = -.066f
            val handleY = -.031f
            fun disk(radius: Float, z: Float, color: Int) {
                val strips = 22
                for (i in 0 until strips) {
                    val y0 = radius * (2f * i / strips - 1f)
                    val y1 = radius * (2f * (i + 1) / strips - 1f)
                    val midY = (y0 + y1) / 2f
                    val width = sqrt(radius * radius - midY * midY)
                    add(PreviewRectangle(handleX - width, handleY + y0, handleX + width, handleY + y1, z, color))
                }
            }
            disk(.021f, -.019f, 0xff5c4a39.toInt())
            disk(.016f, -.021f, 0xff25221f.toInt())
        }
    }
}
