package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import org.junit.Assert.*
import org.junit.Test

class ShortcutButtonMoveTest {
    private val mover = ShortcutButtonMove()
    private val eye = Vector3(0f)
    private val start = ShortcutButtonMove.Target(41, Pose(Vector3(0f, 0f, 2f)))

    private fun input(id: Long, down: Boolean, depth: Float = 0f) =
        ShortcutButtonMove.Pointer(id, Pose(Vector3(0f, 0f, depth)), down)

    private fun frame(vararg inputs: ShortcutButtonMove.Pointer, hit: Boolean = true) =
        mover.sample(eye, inputs.toList()) { if (hit) start else null }

    @Test fun eitherControllerOrHandCanMoveAndReleaseTheSameButton() {
        for (source in listOf(7L, 8L, -2L, -3L)) {
            mover.cancel()
            assertNull(frame(input(source, true)))
            frame(input(source, false))
            assertEquals(ShortcutButtonMove.Phase.GRABBED, frame(input(source, true))?.phase)
            val moved = requireNotNull(frame(input(source, true, .1f), hit = false))
            assertEquals(3f, moved.pose.t.z, .0001f)
            val placed = requireNotNull(frame(input(source, false, .1f), hit = false))
            assertEquals(ShortcutButtonMove.Phase.PLACED, placed.phase)
            assertEquals(moved.target, placed.target)
            assertEquals(moved.pose.t.z, placed.pose.t.z, .0001f)
            assertNull(mover.source)
        }
    }

    @Test fun missedPressCannotTransferAndTrackingLossOrOutOfRangeRestoresOriginalPose() {
        frame(input(7, false), input(-2, false))
        assertNull(frame(input(7, true), input(-2, false), hit = false))
        assertNull(frame(input(7, true), input(-2, false)))
        frame(input(7, false), input(-2, false))
        frame(input(7, true), input(-2, false))
        assertEquals(7L, frame(input(7, true, .05f), input(-2, true))?.source)
        val lost = requireNotNull(frame(input(-2, true)))
        assertEquals(ShortcutButtonMove.Phase.CANCELLED, lost.phase)
        assertEquals(2f, lost.pose.t.z, .0001f)
        assertNull(frame(input(-2, true)))

        frame(input(-2, false))
        frame(input(-2, true))
        assertNull(frame(input(-2, true, .3f)))
        val outside = requireNotNull(frame(input(-2, false, .3f)))
        assertEquals(ShortcutButtonMove.Phase.CANCELLED, outside.phase)
        assertEquals(2f, outside.pose.t.z, .0001f)
    }
}
