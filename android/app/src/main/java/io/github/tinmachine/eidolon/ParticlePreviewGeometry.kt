package io.github.tinmachine.eidolon

import kotlin.math.abs
import kotlin.random.Random

/** Local panel coordinates in metres. Positive Z moves away from the viewer. */
internal class ParticlePreviewGeometry(
    private val artwork: List<PreviewRectangle> = previewWindowArtwork,
    private val opening: Boolean = false,
    private val durationMs: Int = OpticalEffect.PARTICLES.durationMs,
) : MotionPreviewGeometry(artwork, triangleColors()), WindowMaskGeometry {
    override val imageIndexCount = artwork.size * 6
    private var progress = -1f
    private class Particle(
        val x: Float, val y: Float, val dx: Float, val dy: Float,
        val depth: Float, val size: Float, val delay: Float,
    )

    private val random = Random(115)
    private val particles = List(COUNT) { index ->
        val column = index % 16
        val row = index / 16
        val x = (column + .2f + .6f * random.nextFloat()) / 16f * .60f - .30f
        val y = (row + .2f + .6f * random.nextFloat()) / 8f * .37f - .185f
        Particle(
            x, y, .27f * x + (random.nextFloat() - .5f) * .09f,
            .38f * y + (random.nextFloat() - .5f) * .12f,
            .05f + .15f * random.nextFloat(), .004f + .006f * random.nextFloat(),
            .14f * (1f - maxOf(abs(x) / .30f, abs(y) / .185f)),
        )
    }
    init {
        artwork.forEachIndexed { index, bounds -> windowUvs(index, bounds) }
        update(0f)
    }

    override fun update(elapsedMs: Float): Boolean {
        val time = (elapsedMs / durationMs).coerceIn(0f, 1f)
        if (time == progress) return false
        progress = time
        val travel = if (opening) 1f - time else time
        if (travel == 0f) positions.fill(0f) else disperse(travel)
        val opacity = (1f - 4f * travel).coerceIn(0f, 1f)
        artwork.forEachIndexed { index, bounds ->
            if (opacity > 0f) rectangle(index, bounds)
            rectangleOpacity(index, bounds.color, opacity)
        }
        return true
    }

    fun disperse(progress: Float) {
        positions.fill(0f, 0, rectangleVertices * 3)
        for ((i, particle) in particles.withIndex()) {
            val t = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
            val travel = t * (2f - t)
            val half = particle.size * (1f - travel * travel).coerceAtLeast(0f)
            val x = particle.x + travel * particle.dx
            val y = particle.y + travel * particle.dy
            val z = travel * particle.depth
            val start = rectangleVertices + 3 * i
            vertex(start, x - half, y - half, z)
            vertex(start + 1, x, y + half, z)
            vertex(start + 2, x + half, y - half, z)
        }
    }

    companion object {
        const val COUNT = 128

        private fun triangleColors(): IntArray {
            val palette = intArrayOf(
                0xff4fd4e7.toInt(), 0xff7ce9f3.toInt(), 0xffa3ebfc.toInt(), 0xffdcfaff.toInt(),
            )
            return IntArray(COUNT) { palette[it % palette.size] }
        }
    }
}
