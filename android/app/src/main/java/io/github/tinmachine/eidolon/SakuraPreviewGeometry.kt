package io.github.tinmachine.eidolon

import kotlin.math.*
import kotlin.random.Random

internal data class SakuraParameters(
    val count: Int = 48,
    val sizeScale: Float = 1f,
    val durationMs: Int = 1200,
    val fieldWidthScale: Float = 1f,
    val fieldHeightScale: Float = 1f,
    val direction: MotionDirection = MotionDirection.RIGHT,
) {
    init {
        require(fieldWidthScale in .5f..3f && fieldHeightScale in .5f..3f)
        require(count in 1..96 && sizeScale in .5f..2f && durationMs in 150..3000)
    }
}

/** The sample and window snapshot use the same window-local grid and petal silhouettes. */
internal class SakuraPreviewGeometry private constructor(
    private val opening: Boolean,
    val parameters: SakuraParameters,
    private val tiles: List<Tile>,
) : MotionPreviewGeometry(tiles.map { it.rectangle }, petalColors(parameters.count)), WindowMaskGeometry {
    constructor(opening: Boolean, artwork: List<PreviewRectangle> = previewWindowArtwork,
                parameters: SakuraParameters = SakuraParameters()) : this(opening, parameters, subdivide(artwork))

    private data class Tile(val cell: Int, val rectangle: PreviewRectangle)
    private class Petal(random: Random, scale: Float) {
        val lane = (random.nextFloat() - .5f) * .43f
        val delay = random.nextFloat() * .13f
        val size = (.008f + random.nextFloat() * .014f) * scale
        val phase = random.nextFloat() * 6.283f
        val spin = (random.nextFloat() - .5f) * 13f
        val near = .065f + random.nextFloat() * .115f
        var x = 0f
        var y = 0f
        var startX = 0f
        var startY = 0f
        var goalX = 0f
        var goalY = 0f
    }
    private val random = Random(115)
    private val petals = List(parameters.count) { Petal(random, parameters.sizeScale) }
    private val halfFieldWidth = W * parameters.fieldWidthScale / 2
    private val halfFieldHeight = H * parameters.fieldHeightScale / 2
    private val visited = BooleanArray(COLUMNS * ROWS)
    private var step = -1
    private var complete = false
    override val imageIndexCount = tiles.size * 6

    init {
        drawTiles()
        tiles.forEachIndexed { index, tile ->
            val r = tile.rectangle
            val u = (r.left + W / 2) / W
            val v = (.5f - r.top / H)
            val right = (r.right + W / 2) / W
            val bottom = (.5f - r.bottom / H)
            floatArrayOf(u, v, right, v, right, bottom, u, bottom).copyInto(uvs, index * 8)
        }
    }

    override fun update(elapsedMs: Float): Boolean {
        if (complete) return false
        if (elapsedMs >= parameters.durationMs) {
            complete = true
            visited.fill(true)
            drawTiles()
            positions.fill(0f, rectangleVertices * 3)
            return true
        }
        val until = (elapsedMs / parameters.durationMs * STEPS).toInt().coerceIn(0, STEPS - 1)
        if (until <= step) return false
        // Integrate across skipped display frames. Only upload the last petal pose.
        while (step < until) {
            step++
            if (step == FIRST_PASS || step == SECOND_PASS) assignGapTargets()
            for ((index, petal) in petals.withIndex()) advance(petal, index, step == until)
        }
        drawTiles()
        return true
    }

    private fun drawTiles() {
        tiles.forEachIndexed { i, tile ->
            if (visited[tile.cell] == opening) rectangle(i, tile.rectangle)
            else positions.fill(0f, i * 12, i * 12 + 12)
        }
    }

    /** Target remaining holes. Reserve a neighbourhood so the whole flock does not chase one cell. */
    private fun assignGapTargets() {
        val reserved = BooleanArray(visited.size)
        for (petal in petals) {
            petal.startX = petal.x
            petal.startY = petal.y
            // Aim back across the window on each return flight; search the actual mask near that lane.
            val direction = parameters.direction
            val reflected = -petal.startX / W * direction.x - petal.startY / H * direction.y
            val lane = (petal.lane - .025f * sin(petal.phase)) / H
            val aimX = (W * (direction.x * reflected - direction.y * lane)).coerceIn(-W*.42f, W*.42f)
            val aimY = (H * (direction.y * reflected + direction.x * lane)).coerceIn(-H*.48f, H*.48f)
            var nearest = -1
            var best = Float.POSITIVE_INFINITY
            for (i in visited.indices) {
                if (visited[i] || reserved[i]) continue
                val x = centerX(i % COLUMNS)
                val y = centerY(i / COLUMNS)
                if (abs(x) > halfFieldWidth || abs(y) > halfFieldHeight) continue
                val dx = x - aimX
                val dy = y - aimY
                val distance = dx * dx + dy * dy
                if (distance < best) { nearest = i; best = distance }
            }
            if (nearest < 0) {
                petal.goalX = halfFieldWidth + petal.size
                petal.goalY = petal.lane * parameters.fieldHeightScale
                continue
            }
            val col = nearest % COLUMNS
            val row = nearest / COLUMNS
            petal.goalX = centerX(col)
            petal.goalY = centerY(row)
            val radius = ceil(petal.size / CELL_W).toInt()
            for (y in max(0, row-radius)..min(ROWS-1, row+radius)) {
                for (x in max(0, col-radius)..min(COLUMNS-1, col+radius)) reserved[y*COLUMNS+x] = true
            }
        }
    }

    private fun advance(p: Petal, index: Int, draw: Boolean) {
        val t = step.toFloat() / STEPS
        val phase = p.phase + 7f * t
        if (step < FIRST_PASS) {
            val laneY = p.lane + .030f * sin(phase) + .018f * sin(4f*t + p.phase)
            val travel = -.51f + .95f * step / FIRST_PASS + .16f * laneY - p.delay + .020f * cos(phase)
            val direction = parameters.direction
            // Rotate in normalized window coordinates so vertical streaks use the window height.
            val along = travel / W
            val across = laneY / H
            p.x = W * (direction.x * along - direction.y * across) * parameters.fieldWidthScale
            p.y = H * (direction.y * along + direction.x * across) * parameters.fieldHeightScale
        } else {
            val first = step < SECOND_PASS
            val start = if (first) FIRST_PASS else SECOND_PASS
            val end = if (first) SECOND_PASS else STEPS
            val fraction = (step - start + 1f) / (end - start)
            val eased = fraction * fraction * (3f - 2f*fraction)
            p.x = p.startX + (p.goalX - p.startX)*eased
            p.y = p.startY + (p.goalY - p.startY)*eased + .012f*sin(PI.toFloat()*fraction)*sin(p.phase)
        }
        val turn = p.phase + p.spin*t
        val rx = cos(turn)
        val ry = sin(turn)
        val across = cos(phase*.73f)*.7f + .3f
        // Ease petals in and out at the field edge; the window mask always stays at W × H.
        val margin = min(halfFieldWidth - abs(p.x), halfFieldHeight - abs(p.y))
        val size = min(p.size, max(0f, margin / 1.2f))
        if (size > 0f) stamp(p, size, rx, ry, across)
        if (!draw) return
        val z = -p.near + .027f*sin(phase)
        val tilt = sin(phase*.73f)*.75f
        var vertexIndex = rectangleVertices + index * outline.size * 3
        for (i in outline.indices) {
            vertex(vertexIndex++, p.x, p.y, z)
            for (j in 0..1) {
                val (u,v) = outline[(i+j) % outline.size]
                val dx = u*size*across
                val dy = v*size
                vertex(vertexIndex++, p.x + dx*rx - dy*ry, p.y + dx*ry + dy*rx, z + u*size*tilt)
            }
        }
    }

    private fun stamp(p: Petal, size: Float, rx: Float, ry: Float, across: Float) {
        if (abs(across) < .001f) return
        val radius = size * 1.2f
        val left = max(0, floor((p.x-radius+W/2)/CELL_W).toInt())
        val right = min(COLUMNS-1, floor((p.x+radius+W/2)/CELL_W).toInt())
        val bottom = max(0, floor((p.y-radius+H/2)/CELL_H).toInt())
        val top = min(ROWS-1, floor((p.y+radius+H/2)/CELL_H).toInt())
        for (row in bottom..top) for (col in left..right) {
            val i = row*COLUMNS+col
            if (visited[i]) continue
            val dx = centerX(col)-p.x
            val dy = centerY(row)-p.y
            val u = (dx*rx+dy*ry)/(size*across)
            val v = (-dx*ry+dy*rx)/size
            if (insidePetal(u,v)) visited[i] = true
        }
    }

    companion object {
        private const val W = .62f
        private const val H = .388f
        private const val COLUMNS = 64
        private const val ROWS = 40
        private const val CELL_W = W/COLUMNS
        private const val CELL_H = H/ROWS
        private const val STEPS = 240
        private const val FIRST_PASS = 164
        private const val SECOND_PASS = 204
        private fun centerX(col: Int) = (col+.5f)*CELL_W-W/2
        private fun centerY(row: Int) = (row+.5f)*CELL_H-H/2
        private val outline = arrayOf(
            0f to -.98f, -.54f to -.50f, -.67f to .18f, -.53f to .77f, -.24f to .96f,
            .04f to .71f, .35f to .97f, .63f to .65f, .65f to .12f, .43f to -.58f,
        )
        private val pinks = intArrayOf(0xfff681b3.toInt(), 0xffffafce.toInt(), 0xfff15e9d.toInt(),
            0xffffd5e4.toInt(), 0xffe970a9.toInt())
        private fun petalColors(count: Int) = IntArray(count * outline.size) { pinks[it / outline.size % pinks.size] }

        private fun insidePetal(x: Float, y: Float): Boolean {
            var inside = false
            var a = outline.last()
            for (b in outline) {
                if ((a.second > y) != (b.second > y) &&
                    x < a.first + (y-a.second)*(b.first-a.first)/(b.second-a.second)) inside = !inside
                a = b
            }
            return inside
        }

        private fun subdivide(artwork: List<PreviewRectangle>) = buildList {
            for (r in artwork) for (row in 0 until ROWS) for (col in 0 until COLUMNS) {
                val left = max(r.left, col*CELL_W - W/2)
                val right = min(r.right, (col+1)*CELL_W - W/2)
                val bottom = max(r.bottom, row*CELL_H - H/2)
                val top = min(r.top, (row+1)*CELL_H - H/2)
                if (left < right && bottom < top) add(Tile(row*COLUMNS+col, r.copy(left=left,
                    right=right, bottom=bottom, top=top)))
            }
        }
    }
}
