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
        drag.sample(home, eye, LauncherHandleDrag.Pointer(source, Pose(Vector3(x, 0f, z)), mask), hit, placingApp = false)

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
        assertNull(drag.sample(home, eye, null, false, placingApp = false).drop)
        assertNull(sample(1, x = 1f).drop)
        assertNull(drag.owner)
    }

    @Test fun shortcutUsesWindowDepthAndTestsTheDisplayedCardTravelOnRelease() {
        val start = Pose(Vector3(0f, 0f, 2f))
        fun at(button: Int, z: Float, x: Float = 0f) = drag.sample(start, eye,
            LauncherHandleDrag.Pointer(7, Pose(Vector3(x, 0f, z)), button), aimed = z == 0f, placingApp = true)

        for (direction in listOf(-1f, 1f)) {
            at(0, 0f)
            at(1, 0f)
            val small = at(1, direction * .01f)
            assertEquals(HandleFeedback.HELD, small.feedback)
            assertEquals(2f + direction * .1f, small.pose.t.z, .0001f)
            assertEquals(HandleFeedback.READY, at(1, direction * .021f).feedback)
            val moved = at(1, direction * .1f, x = .05f)
            assertEquals(2f + direction, moved.pose.t.z, .0001f)
            assertEquals(.05f, moved.pose.t.x, .0001f)
            val drop = requireNotNull(at(0, direction * .1f, x = .05f).drop)
            assertEquals(0f, drop.t.distanceTo(moved.pose.t), .0001f)
        }
        for (outside in listOf(-.15f, .21f)) {
            at(0, 0f)
            at(1, 0f)
            assertEquals(HandleFeedback.OUT_OF_RANGE, at(1, outside).feedback)
            assertNull(at(0, outside).drop)
        }
    }

    @Test fun windowsAndLauncherCopiesSnapshotTheSameSettingOnEachGrab() {
        val initialGain = WindowDragSettings.multiplier.value
        val center = Pose(Vector3(0f, 0f, 2f))
        val owner = WindowMoveIdentity(1, "app", 1, 1, 7, 1)
        fun card(button: Int, depth: Float) = drag.sample(center, eye,
            LauncherHandleDrag.Pointer(7, Pose(Vector3(0f, 0f, depth)), button), aimed = true, placingApp = true)

        try {
            for (gain in listOf(1, 4, 20)) {
                WindowDragSettings.setMultiplier(gain)
                val window = WindowMoveCapture(owner, WindowMotionPose.at(), WindowMotionPose.at(z = 2.0), 0, eye)
                drag.reset()
                card(0, 0f)
                card(1, 0f)
                WindowDragSettings.setMultiplier(7)
                for (depth in listOf(-.05f, .05f)) {
                    val expected = 2f + gain * depth
                    assertEquals(expected, card(1, depth).pose.t.z, .0001f)
                    val preview = requireNotNull(window.preview(owner, WindowMotionPose.at(z = depth.toDouble()), 1))
                    assertEquals(expected.toDouble(), preview.p[2], .0001)
                }
            }
            WindowDragSettings.setMultiplier(0)
            WindowDragSettings.setMultiplier(21)
            assertEquals(7, WindowDragSettings.multiplier.value)
        } finally {
            WindowDragSettings.setMultiplier(initialGain)
        }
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
