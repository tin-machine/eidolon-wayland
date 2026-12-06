package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import org.junit.Assert.*
import org.junit.Test

class LauncherHandleDragTest {
    private val eye = Vector3(0f)
    private val home = Pose(Vector3(0f, 0f, 1f))
    private val drag = LauncherHandleDrag()
    private fun sample(mask: Int, x: Float = 0f, z: Float = 0f, hit: Boolean = true, source: Long = 7) =
        drag.sample(home, eye, LauncherHandleDrag.Pointer(source, Pose(Vector3(x, 0f, z)), mask), hit)

    @Test fun bothControllerButtonsAndPinchMoveTheLabelAndCommitExactlyThePreviewPose() {
        for (button in listOf(1, 2, 4)) {
            drag.reset()
            assertEquals(HandleFeedback.AIMED, sample(0).feedback)
            assertEquals(HandleFeedback.HELD, sample(button).feedback)
            val small = sample(button, x = .08f, hit = false)
            assertEquals(HandleFeedback.HELD, small.feedback)
            assertEquals(.08f, small.pose.t.x, .0001f)
            val ready = sample(button, x = .3f, z = .1f, hit = false)
            assertEquals(HandleFeedback.READY, ready.feedback)
            assertEquals(1.5f, ready.pose.t.z, .0001f)
            val drop = requireNotNull(sample(0, x = .3f, z = .1f, hit = false).drop)
            assertEquals(0f, drop.t.distanceTo(ready.pose.t), .0001f)
            assertNull(sample(0).drop)
        }
    }

    @Test fun rejectedDropsAndTrackingLossNeverCommit() {
        sample(0); sample(1)
        val short = sample(0, x = .1f)
        assertEquals(HandleFeedback.HELD, short.releasedAt)
        assertNull(short.drop)
        sample(1)
        assertEquals(HandleFeedback.OUT_OF_RANGE, sample(1, z = 1f).feedback)
        assertNull(sample(0, z = 1f).drop)
        sample(1)
        assertNull(drag.sample(home, eye, null, false).drop)
        assertNull(sample(1, x = 1f).drop)
        assertNull(drag.owner)
    }

    @Test fun pressingElsewhereThenEnteringHandleCannotStartADragOrTransferIt() {
        sample(0, hit = false); sample(1, hit = false)
        assertEquals(HandleFeedback.AIMED, sample(1).feedback)
        assertNull(drag.owner)
        sample(0); sample(2)
        assertEquals(7L, drag.owner)
        sample(2, source = 8)
        assertNull(drag.owner)
        assertNull(sample(0, source = 8).drop)
    }
}
