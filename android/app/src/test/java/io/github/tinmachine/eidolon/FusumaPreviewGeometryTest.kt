package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FusumaPreviewGeometryTest {
    private val leftFrame = previewWindowArtwork.size * 4

    private fun width(geometry: FusumaPreviewGeometry, firstVertex: Int): Float =
        geometry.positions[(firstVertex + 1) * 3] - geometry.positions[firstVertex * 3]

    @Test
    fun openingRevealsTheWindowAndKeepsItVisible() {
        val geometry = FusumaPreviewGeometry(opening = true)
        assertEquals(.31f, width(geometry, leftFrame), .0001f)
        assertFalse(geometry.update(100f))
        geometry.update(425f)
        assertEquals(.155f, width(geometry, leftFrame), .0001f)
        geometry.update(620f)
        assertEquals(0f, width(geometry, leftFrame), 0f)
        assertTrue(width(geometry, 0) > 0f)
    }

    @Test
    fun closingCoversTheWindowBeforeSlidingBehindTheSeam() {
        val geometry = FusumaPreviewGeometry(opening = false)
        assertEquals(0f, width(geometry, leftFrame), 0f)
        assertTrue(width(geometry, 0) > 0f)

        geometry.update(765f)
        assertEquals(.155f, width(geometry, leftFrame), .0001f)
        assertEquals(-.31f, geometry.positions[leftFrame * 3], .0001f)
        assertTrue(width(geometry, 0) > 0f)

        geometry.update(960f)
        assertEquals(.31f, width(geometry, leftFrame), .0001f)
        assertEquals(0f, width(geometry, 0), 0f)
        assertFalse(geometry.update(1010f))

        geometry.update(1230f)
        assertEquals(.155f, width(geometry, leftFrame), .0001f)
        assertEquals(0f, geometry.positions[(leftFrame + 1) * 3], 0f)
        assertEquals(0f, width(geometry, 0), 0f)

        geometry.update(FusumaPreviewGeometry.CLOSE_DURATION_MS.toFloat())
        assertTrue(geometry.positions.all { it == 0f })
    }

    @Test
    fun pullSlidesAtFullSizeUntilItReachesTheSeam() {
        val geometry = FusumaPreviewGeometry(opening = false)
        val firstPull = leftFrame + 8
        geometry.update(960f)
        val initialWidth = width(geometry, firstPull)
        val initialLeft = geometry.positions[firstPull * 3]
        assertTrue(initialWidth > 0f)

        geometry.update(1130f)
        assertEquals(initialWidth, width(geometry, firstPull), .0001f)
        assertTrue(geometry.positions[firstPull * 3] > initialLeft)
        geometry.update(1230f)
        assertEquals(0f, width(geometry, firstPull), 0f)
    }
}
