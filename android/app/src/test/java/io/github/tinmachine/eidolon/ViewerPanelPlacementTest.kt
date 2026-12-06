package io.github.tinmachine.eidolon

import androidx.compose.ui.geometry.Rect
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class ViewerPanelPlacementTest {
    @Test fun copyFollowsTheSelectedShelfCardOnATiltedShelf() {
        val shelf = requireNotNull(ViewerPanelPlacement.facing(Vector3(1f, 1.7f, 0f), Vector3(2f, 1.3f, 2f)))
        for ((x, y) in listOf(.12f to .20f, .78f to .20f, .78f to .84f)) {
            val bounds = Rect(x - .1f, y - .04f, x + .1f, y + .04f)
            val pose = shelfCardCopyPose(shelf, bounds)
            val local = shelf.inverse() * pose
            assertEquals(x, local.t.x / APP_SHELF_WIDTH + .5f, .0001f)
            assertEquals(y, .5f - local.t.y / APP_SHELF_HEIGHT, .0001f)
            assertEquals(-.06f, local.t.z, .0001f)
            assertEquals(1f, kotlin.math.abs(local.q.w), .0001f)
        }
    }

    private fun faces(eye: Vector3, panel: Pose) {
        val delta = panel.t - eye
        val distance = sqrt(delta.x * delta.x + delta.y * delta.y + delta.z * delta.z)
        val q = panel.q
        assertEquals(delta.x / distance, 2 * (q.x * q.z + q.w * q.y), .00001f)
        assertEquals(delta.y / distance, 2 * (q.y * q.z - q.w * q.x), .00001f)
        assertEquals(delta.z / distance, 1 - 2 * (q.x * q.x + q.y * q.y), .00001f)
    }

    @Test fun angledWindowScalesEitherDepthDirectionAndUsesTheCurrentEyeForFacing() {
        val eye = Vector3(1f, 2f, 3f)
        val start = Vector3(4f, 2f, 7f) // radial unit vector (0.6, 0, 0.8)
        val drag = requireNotNull(ViewerPanelPlacement.Drag.start(start, eye, ViewerPanelPlacement.DepthScale.WINDOW))
        val movedEye = Vector3(1f, 1.7f, 2.8f)
        val raw = Vector3(4.14f, 2.25f, 7.02f) // 10 cm outward and 10 cm to the side
        val panel = requireNotNull(drag.pose(raw, movedEye))
        assertEquals(4.68f, panel.t.x, .00001f)
        assertEquals(2.25f, panel.t.y, .00001f)
        assertEquals(7.74f, panel.t.z, .00001f)
        faces(movedEye, panel)

        val pulled = requireNotNull(drag.pose(Vector3(3.94f, 2f, 6.92f), eye))
        assertEquals(3.4f, pulled.t.x, .00001f)
        assertEquals(2f, pulled.t.y, .00001f)
        assertEquals(6.2f, pulled.t.z, .00001f)
        faces(eye, pulled)

        for (position in listOf(start, Vector3(4.08f, 2.3f, 6.94f))) {
            val next = requireNotNull(drag.pose(position, eye))
            assertEquals(position.x, next.t.x, .00001f)
            assertEquals(position.y, next.t.y, .00001f)
            assertEquals(position.z, next.t.z, .00001f)
            faces(eye, next)
        }
    }

    @Test fun controlsApplyTheirOriginalDepthMultipliers() {
        val eye = Vector3(0f, 1f, 0f)
        val start = Vector3(0f, 1f, 2f)
        val drag = requireNotNull(ViewerPanelPlacement.Drag.start(start, eye, ViewerPanelPlacement.DepthScale.CONTROLS))
        assertEquals(2.5f, requireNotNull(drag.pose(Vector3(0f, 1f, 2.1f), eye)).t.z, .00001f)
        assertEquals(1.9f, requireNotNull(drag.pose(Vector3(0f, 1f, 1.9f), eye)).t.z, .00001f)
    }

    @Test fun aboveAndBelowTheEyeAreValidButCoincidentOrNonfinitePositionsAreNot() {
        val eye = Vector3(0f, 1.5f, 0f)
        for (y in listOf(0f, 3f)) faces(eye, requireNotNull(ViewerPanelPlacement.facing(eye, Vector3(0f, y, 0f))))
        assertNull(ViewerPanelPlacement.facing(eye, eye))
        assertNull(ViewerPanelPlacement.Drag.start(eye, eye, ViewerPanelPlacement.DepthScale.WINDOW))
        assertNull(ViewerPanelPlacement.facing(eye, Vector3(Float.NaN, 1f, 2f)))
    }
}
