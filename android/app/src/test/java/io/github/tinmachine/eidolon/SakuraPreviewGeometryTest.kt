package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class SakuraPreviewGeometryTest {
    private val window = listOf(previewWindowArtwork.first())
    private fun mask(g: SakuraPreviewGeometry) = (0 until g.imageIndexCount / 6)
        .map { g.positions[it * 12] < g.positions[it * 12 + 3] }

    @Test fun closingIsTheInverseOfOpeningAlongTheSamePaths() {
        val open = SakuraPreviewGeometry(true, window)
        val close = SakuraPreviewGeometry(false, window)
        var previous = mask(open)
        for (t in listOf(240f, 600f, 815f, 1015f, 1175f)) {
            open.update(t)
            close.update(t)
            val shown = mask(open)
            assertTrue(shown.any { it } && shown.any { !it })
            assertEquals(shown.map { !it }, mask(close))
            assertTrue(shown.indices.all { !previous[it] || shown[it] })
            previous = shown
        }
    }

    @Test fun returnFlightsPaintPreviouslyMissedAreasEvenWhenFramesAreSkipped() {
        val settings = SakuraParameters(12, 1.5f, 1200)
        val skipped = SakuraPreviewGeometry(true, window, settings)
        val stepped = SakuraPreviewGeometry(true, window, settings)
        skipped.update(815f)
        val first = mask(skipped)
        skipped.update(1195f)
        for (ms in 0..1195 step 5) stepped.update(ms.toFloat())
        val last = mask(skipped)
        assertEquals(mask(stepped), last)
        assertTrue(last.count { it } > first.count { it })
        // At the end of the first pass the petals have left the left half behind.
        assertTrue(last.indices.any { it % 64 < 32 && !first[it] && last[it] })
    }

    @Test fun sparseThemeFinishesAtItsOwnDeadlineEvenOnTheFirstCallback() {
        val params = SakuraParameters(1, .5f, 400)
        for (opening in listOf(true, false)) {
            val g = SakuraPreviewGeometry(opening, window, params)
            g.update(399f)
            assertTrue(mask(g).any { it != opening })
            g.update(400f)
            assertTrue(mask(g).all { it == opening })
            assertFalse(g.update(500f))
            val missed = SakuraPreviewGeometry(opening, window, params)
            missed.update(900f)
            assertEquals(mask(g), mask(missed))
        }
    }

    @Test fun sizeAndCountChangeThePaintedArea() {
        fun area(count: Int, scale: Float): Int {
            val g = SakuraPreviewGeometry(true, window, SakuraParameters(count, scale, 1000))
            g.update(500f)
            return mask(g).count { it }
        }
        assertTrue(area(12, 2f) > area(12, .5f))
        assertTrue(area(24, 1f) > area(12, 1f))
    }

    @Test fun flightAreaScalesAxesIndependentlyOfPetalSizeAndWindow() {
        fun simulate(width: Float, height: Float) =
            SakuraPreviewGeometry(true, window, SakuraParameters(48, 1f, 1200, width, height))
                .apply { update(600f) }
        val normal = simulate(1f, 1f)
        val wide = simulate(2f, 1f)
        val tall = simulate(1f, 2f)
        val both = simulate(2f, 2f)
        val first = normal.imageIndexCount / 6 * 12
        var outside = false
        var matchingSize = false
        for (i in first until normal.positions.size step 90) {
            val x = normal.positions[i]
            val y = normal.positions[i+1]
            assertEquals(2*x, wide.positions[i], .00001f)
            assertEquals(y, wide.positions[i+1], .00001f)
            assertEquals(x, tall.positions[i], .00001f)
            assertEquals(2*y, tall.positions[i+1], .00001f)
            if (kotlin.math.abs(x) < .27f && kotlin.math.abs(y) < .15f) {
                for (axis in 0..1) assertEquals(normal.positions[i+3+axis] - normal.positions[i+axis],
                    both.positions[i+3+axis] - both.positions[i+axis], .00001f)
                matchingSize = true
            }
            if ((kotlin.math.abs(both.positions[i]) > .31f || kotlin.math.abs(both.positions[i+1]) > .194f) &&
                both.positions[i+3] != both.positions[i]) outside = true
        }
        assertTrue(outside && matchingSize)
        normal.update(1200f)
        both.update(1200f)
        assertArrayEquals(normal.positions, both.positions, .00001f)
    }
}
