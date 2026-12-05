package io.github.tinmachine.eidolon

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

internal interface WindowMaskGeometry {
    val imageIndexCount: Int
}

internal data class MotionPoint(val x: Float, val y: Float)

private const val WIDTH = .62f
private const val HEIGHT = .388f
private const val COLUMNS = 64
private const val ROWS = 40

/** Maps a window point onto axes parallel and perpendicular to the chosen direction. */
private class MotionAxes(private val direction: MotionDirection, footprint: WindowMotionFootprint?) {
    private val aspect = footprint?.let { it.width / it.height } ?: WIDTH / HEIGHT
    private val alongExtent = abs(direction.x) * aspect + abs(direction.y)
    private val acrossExtent = abs(direction.y) * aspect + abs(direction.x)

    fun along(nx: Float, ny: Float) = (nx * aspect * direction.x + ny * direction.y) / alongExtent
    fun across(nx: Float, ny: Float) = (-nx * aspect * direction.y + ny * direction.x) / acrossExtent

    fun toWindow(along: Float, across: Float): MotionPoint {
        val u = along * alongExtent
        val v = across * acrossExtent
        return MotionPoint(
            (u * direction.x - v * direction.y) * WIDTH / (2 * aspect),
            (u * direction.y + v * direction.x) * HEIGHT / 2,
        )
    }
}

private data class WipeBand(val low: Float, val high: Float, val start: Float, val end: Float, val sign: Float)

/** Single and multiple wipes both use first passage of a moving boundary. */
private class MotifPath(private val theme: MotionTheme, private val axes: MotionAxes, seed: Int) {
    val brush = theme.strategy == RevealStrategy.BRUSH_TRAIL
    val bands = if (theme.strategy == RevealStrategy.STAGGERED_RIBBONS) {
        val random = Random(seed)
        val order = (0..4).shuffled(random)
        val edges = listOf(-1f) + List(4) { i -> -.6f + .4f * i + (random.nextFloat() - .5f) * .12f } + 1f
        List(5) { i ->
            val start = .055f * order[i]
            WipeBand(edges[i] - .026f, edges[i + 1] + .026f, start, start + .72f + random.nextFloat() * .045f,
                if (i % 2 == 0) 1f else -1f)
        }
    } else listOf(WipeBand(-1f, 1f, 0f, 1f, 1f))

    private fun wave(cross: Float): Float = when (theme.motif) {
        MotionMotif.WAVES -> .13f * sin(6f * cross)
        MotionMotif.LIGHT_CURTAIN -> .10f * sin(7f * cross)
        MotionMotif.CLOUDS -> .07f * cos(9f * cross)
        else -> .045f * sin(4f * cross)
    }

    fun head(progress: Float, across: Float, band: WipeBand) =
        band.sign * (-1.18f + 2.36f * (progress - band.start) / (band.end - band.start) + wave(across))

    // Four connected passes. Each return takes the brush into the next strip of untouched area.
    fun brushHead(progress: Float): MotionPoint {
        val t = progress * 7f
        val section = floor(t).toInt().coerceIn(0, 6)
        val f = (t - section).coerceIn(0f, 1f)
        val row = section / 2
        val end = if (row % 2 == 0) 1f else -1f
        val lane = -.75f + row * .5f
        return if (section % 2 == 0) {
            MotionPoint(end * (-1.14f + f * 2.28f), lane + .043f * sin(f * 2 * PI.toFloat()))
        } else {
            MotionPoint(end * 1.14f, lane + .5f * f)
        }
    }

    private val brushSamples = if (brush) List(169) { brushHead(it / 168f) } else emptyList()

    fun arrival(nx: Float, ny: Float): Float {
        val along = axes.along(nx, ny)
        val across = axes.across(nx, ny)
        if (brush) {
            for ((index, point) in brushSamples.withIndex()) {
                val dx = (point.x - along) / .18f
                val dy = (point.y - across) / .28f
                if (dx * dx + dy * dy <= 1f) return index / 168f
            }
            return 1f
        }
        var earliest = 1f
        for (band in bands) {
            if (across in band.low..band.high) {
                val fraction = (along * band.sign + 1.18f - wave(across)) / 2.36f
                earliest = min(earliest, band.start + fraction * (band.end - band.start))
            }
        }
        return earliest
    }
}

internal class MotifMotionGeometry private constructor(
    private val opening: Boolean,
    private val theme: MotionTheme,
    direction: MotionDirection,
    footprint: WindowMotionFootprint?,
    seed: Int,
    private val tiles: List<Tile>,
    private val art: MotifArtwork,
) : MotionPreviewGeometry(tiles.map { it.rectangle }, art.colors), WindowMaskGeometry {
    constructor(opening: Boolean, theme: MotionTheme, direction: MotionDirection,
                artwork: List<PreviewRectangle> = previewWindowArtwork, footprint: WindowMotionFootprint? = null,
                seed: Int = 115) : this(opening, theme, direction, footprint, seed, tiles(artwork), MotifArtwork(theme, seed))

    private data class Tile(val rectangle: PreviewRectangle, val nx: Float, val ny: Float)
    private val axes = MotionAxes(direction, footprint)
    private val path = MotifPath(theme, axes, seed)
    private val arrival = FloatArray(tiles.size) { path.arrival(tiles[it].nx, tiles[it].ny) }
    private var progress = -1f
    override val imageIndexCount = tiles.size * 6

    init {
        tiles.forEachIndexed { index, tile ->
            val r = tile.rectangle
            val left = .5f + r.left / WIDTH
            val right = .5f + r.right / WIDTH
            val top = .5f - r.top / HEIGHT
            val bottom = .5f - r.bottom / HEIGHT
            floatArrayOf(left, top, right, top, right, bottom, left, bottom).copyInto(uvs, index * 8)
        }
        update(0f)
    }

    override fun update(elapsedMs: Float): Boolean {
        val p = (elapsedMs / theme.durationMs).coerceIn(0f, 1f)
        if (p == progress) return false
        progress = p
        for ((i, tile) in tiles.withIndex()) {
            if ((p > 0f && p >= arrival[i]) == opening) rectangle(i, tile.rectangle)
            else positions.fill(0f, i * 12, i * 12 + 12)
        }
        if (p == 0f || p == 1f) {
            positions.fill(0f, rectangleVertices * 3)
        } else {
            art.draw(p, path.brush, path::brushHead,
                { i -> with(path.bands[i]) { MotifBand(low, high, p in start..end, sign) } },
                { i, across -> path.head(p, across, path.bands[i]) },
                axes::toWindow,
            ) { index, x, y, z -> vertex(rectangleVertices + index, x, y, z) }
        }
        return true
    }

    companion object {
        private fun tiles(artwork: List<PreviewRectangle>) = buildList {
            val dw = WIDTH / COLUMNS
            val dh = HEIGHT / ROWS
            for (r in artwork) for (row in 0 until ROWS) for (col in 0 until COLUMNS) {
                val x = col * dw - WIDTH / 2
                val y = row * dh - HEIGHT / 2
                val left = max(r.left, x)
                val right = min(r.right, x + dw)
                val bottom = max(r.bottom, y)
                val top = min(r.top, y + dh)
                if (left < right && bottom < top) add(Tile(
                    r.copy(left = left, right = right, bottom = bottom, top = top),
                    2 * (col + .5f) / COLUMNS - 1, 2 * (row + .5f) / ROWS - 1,
                ))
            }
        }
    }
}
