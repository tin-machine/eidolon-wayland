package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class OpticalPreviewGeometryTest {
    private val artwork = listOf(PreviewRectangle(-.31f, -.194f, .31f, .194f, 0f, -1))

    private fun frame(effect: OpticalEffect, opening: Boolean, p: Float,
                      direction: MotionDirection = effect.direction ?: MotionDirection.RIGHT): OpticalPreviewGeometry {
        val theme = OpticalMotionTheme(effect.name, effect.name, effect)
        return OpticalPreviewGeometry(opening, theme, direction, artwork).apply { update(p * theme.durationMs) }
    }

    @Test fun fadeUsesPremultipliedOpacityAndTheExactEndpoints() {
        for (opening in listOf(true, false)) {
            assertEquals(if (opening) 0 else -1, frame(OpticalEffect.FADE, opening, 0f).colors.first())
            assertEquals(0x80808080.toInt(), frame(OpticalEffect.FADE, opening, .5f).colors.first())
            assertEquals(if (opening) -1 else 0, frame(OpticalEffect.FADE, opening, 1f).colors.first())
        }
    }

    @Test fun expansionAndCollapseUseTheSameCenterLine() {
        val a = frame(OpticalEffect.LINE, true, .35f)
        val b = frame(OpticalEffect.LINE, false, .65f)
        assertEquals(a.positions[1], b.positions[1], .00001f)
        assertTrue(a.positions[1] in .01f..0.1f)
        assertEquals(-a.positions[1], a.positions[7], .00001f)
        assertEquals(.194f, frame(OpticalEffect.LINE, true, 1f).positions[1], .00001f)
    }

    @Test fun echoOutlastsTheWindowImage() {
        val closed = frame(OpticalEffect.WIREFRAME, false, .72f)
        assertEquals(0, closed.colors.first())
        assertTrue(closed.colors.drop(4).any { it != 0 })
        assertTrue(frame(OpticalEffect.WIREFRAME, false, 1f).colors.all { it == 0 })
    }

    @Test fun scanlineSweepsInTheSelectedDirectionAndUsesOppositeMaskForClosing() {
        val topDown = frame(OpticalEffect.SCANLINE, true, .5f)
        val bottomUp = frame(OpticalEffect.SCANLINE, true, .5f, MotionDirection.UP)
        val closing = frame(OpticalEffect.SCANLINE, false, .5f)
        val imageVertices = topDown.imageIndexCount / 6 * 4
        assertEquals(0, topDown.colors.first())
        assertEquals(-1, bottomUp.colors.first())
        assertEquals(-1, topDown.colors[imageVertices - 1])
        assertEquals(0, bottomUp.colors[imageVertices - 1])
        for (i in 0 until imageVertices) {
            assertEquals(255f, (topDown.colors[i] ushr 24) + (closing.colors[i] ushr 24).toFloat(), 1f)
        }
        assertTrue(topDown.colors.drop(imageVertices).any { it != 0 })
        assertTrue(frame(OpticalEffect.SCANLINE, true, 1f).colors.take(imageVertices).all { it == -1 })
    }

    @Test fun particleFormationReversesDisintegrationAndEndsWithTheWindow() {
        val opening = ParticlePreviewGeometry(artwork, opening = true)
        val closing = ParticlePreviewGeometry(artwork)
        assertTrue(opening.colors.take(4).all { it == 0 })
        opening.update(150f)
        closing.update(150f)
        assertArrayEquals(opening.positions, closing.positions, 0f)
        opening.update(300f)
        assertTrue(opening.colors.take(4).all { it == -1 })
        assertTrue(opening.positions.drop(12).all { it == 0f })
    }

    @Test fun allFiveBuiltInsCanBeSelectedForBothEvents() {
        val choices = WindowMotionChoice.builtins.mapNotNull { choice ->
            (choice.theme as? OpticalMotionTheme)?.also {
                assertEquals(MotionPreviewEffect.OPTICAL_OPEN, choice.opening)
                assertEquals(MotionPreviewEffect.OPTICAL_CLOSE, choice.closing)
            }
        }
        assertEquals(OpticalEffect.entries.toSet(), choices.map { it.effect }.toSet())
        assertEquals(300, WindowMotionChoice.builtins.single { it.id == "PARTICLES" }.theme?.durationMs)
    }
}
