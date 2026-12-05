package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class MotifMotionGeometryTest {
    private val window = listOf(previewWindowArtwork.first())
    private fun mask(g: MotifMotionGeometry) =
        (0 until g.imageIndexCount / 6).map { g.positions[it * 12] < g.positions[it * 12 + 3] }

    @Test fun allNineThemesRenderArtworkAndUseTheSameMaskForOpeningAndClosing() {
        assertEquals(MotionMotif.entries.toSet(), MotionTheme.builtins.map { it.motif }.toSet())
        assertEquals(9, MotionTheme.builtins.map { it.id }.distinct().size)
        val colorSignatures = mutableSetOf<Int>()
        for (theme in MotionTheme.builtins) {
            val open = MotifMotionGeometry(true, theme, theme.direction, window)
            val close = MotifMotionGeometry(false, theme, theme.direction, window)
            colorSignatures += open.colors.contentHashCode()
            assertTrue(mask(open).none { it })
            assertTrue(mask(close).all { it })
            var previous = mask(open)
            var decorativeFrames = 0
            for (percent in listOf(15, 35, 55, 75, 90, 100)) {
                val elapsed = percent * theme.durationMs / 100f
                open.update(elapsed)
                close.update(elapsed)
                val shown = mask(open)
                assertEquals(theme.id, shown.map { !it }, mask(close))
                assertTrue(theme.id, shown.indices.none { previous[it] && !shown[it] })
                assertTrue(theme.id, open.positions.all { it.isFinite() })
                if ((open.imageIndexCount / 6 * 12 until open.positions.size).any { open.positions[it] != 0f }) {
                    decorativeFrames++
                }
                if (percent == 55) assertTrue(theme.id, shown.any { it } && shown.any { !it })
                previous = shown
            }
            assertTrue(theme.id, previous.all { it } && decorativeFrames > 2)
            assertFalse(open.update(theme.durationMs.toFloat() + 100))
        }
        assertEquals(9, colorSignatures.size)
    }

    @Test fun timeOffsetBandsCoverAllDirectionsBeforeTheDeadlineAndReplayWithTheSameSeed() {
        val theme = MotionTheme.builtins.single { it.strategy == RevealStrategy.STAGGERED_RIBBONS }
        for (direction in MotionDirection.entries) {
            for (seed in listOf(115, 42, 815)) {
                val skipped = MotifMotionGeometry(true, theme, direction, window, seed = seed)
                val stepped = MotifMotionGeometry(true, theme, direction, window, seed = seed)
                val other = MotifMotionGeometry(true, theme, direction, window, seed = seed + 1)
                skipped.update(350f)
                other.update(350f)
                for (ms in 0..350 step 5) stepped.update(ms.toFloat())
                assertArrayEquals(skipped.positions, stepped.positions, 0f)
                assertNotEquals(mask(skipped), mask(other))
                skipped.update(theme.durationMs * .97f)
                assertTrue("$direction $seed", mask(skipped).all { it })
            }
        }
    }

    @Test fun directionMovesTheBoundaryAndTheSameMotifCanSelectASeparateStrategy() {
        val theme = MotionTheme.builtins.single { it.motif == MotionMotif.SNOW }
        fun visible(mask: List<Boolean>, indices: IntRange) = indices.count { mask[it] }
        fun evaluate(direction: MotionDirection, strategy: RevealStrategy): List<Boolean> =
            MotifMotionGeometry(true, theme.copy(strategy = strategy), direction, window)
                .apply { update(theme.durationMs * .36f) }.let(::mask)
        val down = evaluate(MotionDirection.DOWN, RevealStrategy.SWEEP)
        val right = evaluate(MotionDirection.RIGHT, RevealStrategy.SWEEP)
        assertTrue(visible(down, 64 * 30 until 64 * 40) > visible(down, 0 until 64 * 10))
        assertTrue(right.filterIndexed { i, _ -> i % 64 < 16 }.count { it } >
            right.filterIndexed { i, _ -> i % 64 >= 48 }.count { it })
        assertNotEquals(right, evaluate(MotionDirection.RIGHT, RevealStrategy.BRUSH_TRAIL))
        assertNotEquals(right, evaluate(MotionDirection.RIGHT, RevealStrategy.STAGGERED_RIBBONS))
    }
}
