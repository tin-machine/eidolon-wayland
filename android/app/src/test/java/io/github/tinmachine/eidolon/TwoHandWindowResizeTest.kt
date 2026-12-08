package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoHandWindowResizeTest {
    private val left = TwoHandWindowResize.Source(TwoHandWindowResize.Side.LEFT, TwoHandWindowResize.Input.CONTROLLER, 1)
    private val right = TwoHandWindowResize.Source(TwoHandWindowResize.Side.RIGHT, TwoHandWindowResize.Input.CONTROLLER, 2)
    private val key = InputWindowKey(1, "1", "2", "3", "4")
    private val window = TwoHandWindowResize.Window(
        key,
        Pose(Vector3(0f, 0f, -2f)),
        TwoHandWindowResize.Size(1000, 800, WindowPhysicalSize(1f, .8f))
    )

    private fun ray(x: Float, y: Float) = TwoHandWindowResize.Ray(Vector3(x, y, 0f), Vector3(0f, 0f, -1f))

    private fun begin(resize: TwoHandWindowResize, window: TwoHandWindowResize.Window = this.window) {
        assertNull(resize.press(left, ray(-.2f, 0f), window))
        assertEquals(TwoHandWindowResize.Change.Preview(window, window.size), resize.press(right, ray(.2f, 0f), window))
    }

    @Test fun gripHandoffUsesTheMovedWindowsTiltedPlaneForBothRays() {
        val resize = TwoHandWindowResize()
        val pose = ViewerPanelPlacement.facing(Vector3(0f, 1.6f, 0f), Vector3(1f, 1f, 1.5f))!!
        val moved = window.copy(pose = pose)
        fun worldRay(x: Float): TwoHandWindowResize.Ray {
            val origin = pose * Vector3(x, 0f, -1f)
            return TwoHandWindowResize.Ray(origin, pose * Vector3(x, 0f, 0f) - origin)
        }
        assertNull(resize.press(left, worldRay(-.3f), moved, capturedByGrip = true))
        assertEquals(TwoHandWindowResize.Change.Preview(moved, moved.size),
            resize.press(right, worldRay(.3f), moved, capturedByGrip = true))
        val change = resize.move(right, worldRay(.5f)) as TwoHandWindowResize.Change.Preview
        assertEquals(moved, change.window)
        assertEquals(1200, change.size.width)
        assertEquals(800, change.size.height)
    }

    @Test fun alignedHandsStartWithoutJumpAndCanExpandBothAxesBeyondTheWindow() {
        val resize = TwoHandWindowResize()
        begin(resize)
        val preview = resize.move(right, ray(.7f, .3f)) as TwoHandWindowResize.Change.Preview
        assertEquals(1500, preview.size.width)
        assertEquals(1100, preview.size.height)
        assertEquals(1.5f, preview.size.physical.width, .00001f)
        assertEquals(1.1f, preview.size.physical.height, .00001f)
        val commit = resize.release(right) as TwoHandWindowResize.Change.Commit
        assertEquals(key, commit.window.key)
        assertEquals(preview.size, commit.size)
        assertNull(resize.release(left))
        assertNull(resize.target)
    }

    @Test fun rightCanStartAndAWindowGenerationOrInputFamilyCannotBeMixed() {
        val resize = TwoHandWindowResize()
        assertNull(resize.press(right, ray(.2f, 0f), window))
        val other = window.copy(key = key.copy(generation = "5"))
        assertNull(resize.press(left, ray(-.2f, 0f), other))
        val syntheticLeft = left.copy(input = TwoHandWindowResize.Input.DEBUG)
        assertNull(resize.press(syntheticLeft, ray(-.2f, 0f), window))
        assertNull(resize.press(right.copy(id = 6), ray(.2f, 0f), window))
        assertNotNull(resize.press(left, ray(-.2f, 0f), window))
        assertNull(resize.trackingLost(syntheticLeft))
        assertEquals(TwoHandWindowResize.Change.Cancel(window, TwoHandWindowResize.CancelReason.UNCHANGED_SIZE), resize.release(left))
    }

    @Test fun trackingLossOrAnInvalidRayDiscardsThePreviewWithoutCommit() {
        val resize = TwoHandWindowResize()
        begin(resize)
        resize.move(left, ray(-.45f, .15f))
        assertEquals(TwoHandWindowResize.Change.Cancel(window, TwoHandWindowResize.CancelReason.TRACKING_LOST), resize.trackingLost(left))
        assertNull(resize.release(right))
        assertNull(resize.move(right, ray(.7f, .3f)))
        begin(resize)
        val backwards = ray(.2f, 0f).copy(direction = Vector3(0f, 0f, 1f))
        assertEquals(TwoHandWindowResize.Change.Cancel(window, TwoHandWindowResize.CancelReason.INVALID_RAY), resize.move(right, backwards))
        assertNull(resize.release(left))
    }

    @Test fun aSingleGripReportsReleaseAndTrackingLossSeparately() {
        val resize = TwoHandWindowResize()
        resize.press(left, ray(-.2f, 0f), window)
        assertEquals(TwoHandWindowResize.Change.Cancel(window, TwoHandWindowResize.CancelReason.RELEASED_BEFORE_PREVIEW), resize.release(left))
        resize.press(right, ray(.2f, 0f), window)
        assertEquals(TwoHandWindowResize.Change.Cancel(window, TwoHandWindowResize.CancelReason.TRACKING_LOST), resize.trackingLost(right))
        assertNull(resize.target)
    }

    @Test fun logicalAndPhysicalLimitsKeepTheOriginalPixelDensity() {
        val resize = TwoHandWindowResize()
        begin(resize)
        val max = (resize.move(right, ray(30f, 30f)) as TwoHandWindowResize.Change.Preview).size
        assertEquals(6144, max.width)
        assertEquals(6144, max.height)
        assertEquals(6.144f, max.physical.width, .00001f)
        assertEquals(6.144f, max.physical.height, .00001f)
        val narrow = window.copy(size = TwoHandWindowResize.Size(400, 320, WindowPhysicalSize(400f / 1024, 320f / 1024)))
        resize.cancel()
        resize.press(left, ray(-.19f, -.15f), narrow)
        resize.press(right, ray(.19f, .15f), narrow)
        val min = (resize.move(right, ray(-.19f, -.15f)) as TwoHandWindowResize.Change.Preview).size
        assertEquals(320, min.width)
        assertEquals(256, min.height)
        assertEquals(320f / 1024, min.physical.width, .00001f)
        assertEquals(.25f, min.physical.height, .00001f)
    }

    @Test fun previewAndReleaseUseTheWindowsMeasuredBufferLimit() {
        val resize = TwoHandWindowResize()
        val decorated = window.copy(limit = TwoHandWindowResize.Limit(6134, 6144))
        begin(resize, decorated)
        val preview = resize.move(right, ray(30f, 30f)) as TwoHandWindowResize.Change.Preview
        assertEquals(6134, preview.size.width)
        assertEquals(6144, preview.size.height)
        assertEquals(preview.size, (resize.release(right) as TwoHandWindowResize.Change.Commit).size)
    }
}
