package io.github.tinmachine.eidolon

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

internal data class MotifBand(val low: Float, val high: Float, val active: Boolean, val sign: Float)

/** Original vector artwork. The mask never samples the ornament's alpha. */
internal class MotifArtwork(theme: MotionTheme, seed: Int) {
    private data class Triangle(val color: Int, val a: MotionPoint, val b: MotionPoint, val c: MotionPoint)
    private data class Copy(val cross: Float, val delay: Float, val phase: Float, val scale: Float, val variant: Int)
    private val random = Random(seed)
    private val motif = theme.motif
    private val strips = motif in setOf(MotionMotif.WAVES, MotionMotif.LIGHT_RIBBON, MotionMotif.LIGHT_CURTAIN,
        MotionMotif.WAGARA_RIBBONS)
    private val bandCount = if (theme.strategy == RevealStrategy.STAGGERED_RIBBONS) 5 else 1
    private val copiesPerBand = when (motif) {
        MotionMotif.CLOUDS -> 9
        MotionMotif.WAGARA_RIBBONS -> 12
        MotionMotif.WAVES, MotionMotif.LIGHT_RIBBON, MotionMotif.LIGHT_CURTAIN -> 28
        else -> 23
    }
    private val copies = List(bandCount * copiesPerBand) {
        Copy(random.nextFloat(), random.nextFloat(), random.nextFloat() * 6.28f,
            .65f + .50f * random.nextFloat(), random.nextInt(4))
    }
    private val bandPatterns = List(bandCount) { it % 4 }.shuffled(random)
    private val shapes = copies.mapIndexed { i, copy ->
        shape(motif, if (strips) bandPatterns[i / copiesPerBand] else copy.variant)
    }
    val colors = shapes.flatMap { shape -> shape.map { it.color } }.toIntArray()

    fun draw(
        progress: Float,
        brush: Boolean,
        brushHead: (Float) -> MotionPoint,
        band: (Int) -> MotifBand,
        head: (Int, Float) -> Float,
        toWindow: (Float, Float) -> MotionPoint,
        vertex: (Int, Float, Float, Float) -> Unit,
    ) {
        var index = 0
        for ((i, copy) in copies.withIndex()) {
            val lane = i / copiesPerBand
            val range = band(lane)
            val step = (range.high - range.low) / copiesPerBand
            val phase = copy.phase + progress * 6f
            val cross = if (strips) range.low + (i % copiesPerBand + .5f) * step
                else range.low + (range.high - range.low) * copy.cross + .033f * sin(phase)
            val trail = if (brush) brushHead((progress - (i % copiesPerBand) * .0032f).coerceAtLeast(0f))
                else MotionPoint(0f, 0f)
            val lead = if (brush) trail.x else head(lane, cross)
            val drift = when (motif) {
                MotionMotif.CLOUDS -> .24f
                MotionMotif.BUBBLES, MotionMotif.SNOW -> .35f
                else -> .28f
            }
            val anchor = toWindow(lead - range.sign * copy.delay * drift, if (brush) trail.y + cross * .27f else cross)
            val spin = if (motif == MotionMotif.AUTUMN_LEAVES) phase else .5f * sin(phase)
            val size = when (motif) {
                MotionMotif.CLOUDS -> .046f
                MotionMotif.SNOW -> .011f
                MotionMotif.BUBBLES -> .017f
                else -> .022f
            } * copy.scale
            val visible = (brush || range.active) && lead in -1.22f..1.28f
            fun put(p: MotionPoint) {
                if (!visible) vertex(index++, 0f, 0f, 0f)
                else if (strips) {
                    val across = if (brush) trail.y + (cross + p.y * step / 2) * .27f else cross + p.y * step / 2
                    val along = if (brush) trail.x else head(lane, across)
                    val q = toWindow(along + range.sign * p.x * .13f, across)
                    vertex(index++, q.x, q.y, -.068f)
                } else {
                    val x = anchor.x + size * (p.x * cos(spin) - p.y * sin(spin))
                    val y = anchor.y + size * (p.x * sin(spin) + p.y * cos(spin))
                    vertex(index++, x, y, -.052f - copy.delay * .055f)
                }
            }
            for (triangle in shapes[i]) {
                put(triangle.a)
                put(triangle.b)
                put(triangle.c)
            }
        }
    }

    companion object {
        // Vertex colors are premultiplied for the motif's unlit blending material.
        private fun color(rgb: Int, alpha: Int = 255): Int {
            val red = (rgb shr 16 and 255) * alpha / 255
            val green = (rgb shr 8 and 255) * alpha / 255
            return (alpha shl 24) or (red shl 16) or (green shl 8) or ((rgb and 255) * alpha / 255)
        }

        private fun shape(motif: MotionMotif, variant: Int): List<Triangle> = buildList {
            fun tri(c: Int, x: Float, y: Float, u: Float, v: Float, w: Float, z: Float) =
                add(Triangle(c, MotionPoint(x, y), MotionPoint(u, v), MotionPoint(w, z)))
            fun rect(c: Int, left: Float, bottom: Float, right: Float, top: Float) {
                tri(c, left, bottom, right, bottom, right, top)
                tri(c, left, bottom, right, top, left, top)
            }
            fun line(c: Int, x: Float, y: Float, u: Float, v: Float, width: Float) {
                val length = kotlin.math.hypot(u - x, v - y)
                val dx = (y - v) * width / length
                val dy = (u - x) * width / length
                tri(c, x + dx, y + dy, u + dx, v + dy, u - dx, v - dy)
                tri(c, x + dx, y + dy, u - dx, v - dy, x - dx, y - dy)
            }
            fun disk(c: Int, x: Float, y: Float, rx: Float, ry: Float = rx, inner: Float = 0f) {
                for (i in 0 until 16) {
                    val a = i * PI.toFloat() / 8
                    val b = (i + 1) * PI.toFloat() / 8
                    val ax = rx * cos(a); val ay = ry * sin(a)
                    val bx = rx * cos(b); val by = ry * sin(b)
                    tri(c, x + ax * inner, y + ay * inner, x + ax, y + ay, x + bx, y + by)
                    if (inner > 0f) tri(c, x + ax * inner, y + ay * inner, x + bx, y + by, x + bx * inner, y + by * inner)
                }
            }
            when (motif) {
                MotionMotif.AUTUMN_LEAVES -> {
                    val c = color(listOf(0xef5143, 0xe87838, 0xf6b547, 0xb73549)[variant])
                    val outline = listOf(0f to 1f, .2f to .44f, .77f to .75f, .53f to .15f, .88f to -.08f,
                        .3f to -.48f, 0f to -.39f, -.3f to -.48f, -.88f to -.08f, -.53f to .15f, -.77f to .75f, -.2f to .44f)
                    for (i in outline.indices) {
                        val (x, y) = outline[i]
                        val (u, v) = outline[(i + 1) % outline.size]
                        tri(c, 0f, .12f, x, y, u, v)
                    }
                    line(color(0x994235), 0f, .7f, 0f, -.77f, .035f)
                }
                MotionMotif.SNOW -> {
                    val c = color(0xe9fbff)
                    for (i in 0 until 6) {
                        val a = i * PI.toFloat() / 3
                        val x = cos(a); val y = sin(a)
                        line(c, 0f, 0f, x, y, .053f)
                        for (side in listOf(-1, 1)) {
                            val b = a + side * .65f
                            line(c, .51f * x, .51f * y, .51f * x + .31f * cos(b), .51f * y + .31f * sin(b), .041f)
                        }
                    }
                }
                MotionMotif.FEATHERS -> {
                    val shaft = color(0xc4d5ea)
                    val plume = color(0xf4f9ff)
                    for (i in 0 until 7) {
                        val x = -.55f + i * .18f
                        val width = .4f - .05f * i
                        tri(plume, x, x * .28f, x + .22f, x * .28f + width, x + .21f, x * .28f)
                        tri(plume, x, x * .28f, x + .29f, x * .28f - width * .7f, x + .21f, x * .28f)
                    }
                    line(shaft, -.98f, -.27f, .86f, .24f, .032f)
                }
                MotionMotif.CLOUDS -> {
                    disk(color(0xb4d2eb, 185), -.54f, 0f, .54f, .46f)
                    disk(color(0xd9edfc, 215), 0f, .22f, .63f, .55f)
                    disk(color(0xe9f4ff, 228), .51f, .02f, .61f, .46f)
                }
                MotionMotif.BUBBLES -> {
                    disk(color(0x2f9bf7, 38), 0f, 0f, .92f)
                    disk(color(0x97dbff, 180), 0f, 0f, .94f, .94f, .83f)
                    disk(color(0xe4fdff, 225), -.35f, .36f, .16f, .10f)
                }
                MotionMotif.WAVES -> {
                    rect(color(0x168ed9, 140), -.97f, -1f, -.21f, 1f)
                    rect(color(0x5cd2f5, 214), -.30f, -1f, .12f, 1f)
                    tri(color(0xe3fcff), -.24f, -1f, .12f, 0f, -.24f, 1f)
                }
                MotionMotif.LIGHT_RIBBON -> {
                    rect(color(0xd974fc, 95), -.81f, -1f, .32f, 1f)
                    rect(color(0xffbdf8, 212), -.32f, -1f, .18f, 1f)
                    rect(color(0xfff7ff), -.09f, -1f, .06f, 1f)
                }
                MotionMotif.LIGHT_CURTAIN -> {
                    rect(color(0x403fdb, 80), -.98f, -1f, .34f, 1f)
                    rect(color(0x5dcde6, 128), -.73f, -1f, .20f, 1f)
                    tri(color(0x9dffca, 195), -.55f, -1f, .15f, -1f, .01f, 1f)
                    line(color(0xb9ffee, 214), .02f, -1f, .12f, 1f, .035f)
                }
                MotionMotif.WAGARA_RIBBONS -> {
                    val base = color(listOf(0x263c70, 0x8f3436, 0x224f45, 0x905123)[variant])
                    val gold = color(0xf0d49e)
                    rect(base, -.98f, -1f, .32f, 1f)
                    when (variant) {
                        0 -> for (r in listOf(.26f, .45f, .63f)) {
                            for (i in 0 until 6) {
                                val a = i * PI.toFloat() / 6
                                val b = (i + 1) * PI.toFloat() / 6
                                line(gold, -.34f + r * cos(a), -.73f + r * sin(a) * 2.4f,
                                    -.34f + r * cos(b), -.73f + r * sin(b) * 2.4f, .024f)
                            }
                        }
                        1 -> for (i in 0 until 6) {
                            val a = i * PI.toFloat() / 3
                            line(gold, -.34f, 0f, -.34f + .53f * cos(a), .98f * sin(a), .025f)
                        }
                        2 -> {
                            rect(gold, -.98f, -1f, -.33f, 0f)
                            rect(gold, -.33f, 0f, .32f, 1f)
                        }
                        else -> {
                            line(gold, -.90f, .9f, -.34f, -.75f, .04f)
                            line(gold, -.34f, -.75f, .23f, .9f, .04f)
                        }
                    }
                }
            }
        }
    }
}
