package io.github.tinmachine.eidolon

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HandTapGripTest {
    private val app = HandTapAssignment(
        LauncherSource.UBUNTU, "ubuntu:host-a", "example.desktop", true, "Example", "builtin:script", "Ubuntu",
    )
    private val fingers = HandTapSlot(WristSide.LEFT, HandTapFace.BACK, HandTapRegion.FINGERS)
    private val center = HandTapSlot(WristSide.LEFT, HandTapFace.BACK, HandTapRegion.CENTER)
    private val appPoint = Offset(.75f, .2f)
    private val fingersPoint = Offset(.25f, .2f)
    private val centerPoint = Offset(.25f, .7f)
    private val saved = mutableListOf<Pair<HandTapSlot, HandTapAssignment>>()
    private val claimed = mutableListOf<Long>()
    private val released = mutableListOf<Long>()
    private val grip = HandTapGrip(
        { slot, assignment -> saved.add(slot to assignment) },
        { claimed.add(it) },
        { released.add(it) },
    ).apply {
        panelSize = IntSize(800, 500)
        apps.add { Rect(450f, 10f, 790f, 200f) to app }
        targets.add { Rect(150f, 25f, 290f, 200f) to fingers }
        targets.add { Rect(150f, 250f, 290f, 450f) to center }
    }

    private fun sample(pressed: Boolean, point: Offset?, id: Long = 7L, available: Boolean = true) =
        grip.sample(WristSide.RIGHT, id, pressed, available) { point }

    private fun grab() {
        sample(false, appPoint)
        sample(true, appPoint)
        assertSame(app, grip.drag?.app)
    }

    @Test fun releaseUsesCurrentSlotAndPreservesHostAndAppId() {
        grab()
        sample(true, fingersPoint)
        assertEquals(fingers, grip.drag?.target)
        sample(false, centerPoint)
        assertEquals(listOf(center to app), saved)
        assertNull(grip.drag)
        assertEquals(listOf(7L), claimed)
        assertEquals(claimed, released)
    }

    @Test fun releaseOffPanelClearsThePreviewWithoutSaving() {
        grab()
        sample(true, fingersPoint)
        sample(false, null)
        assertNull(grip.drag)
        assertTrue(saved.isEmpty())
        assertEquals(claimed, released)
    }

    @Test fun trackingLossAndControllerReplacementCancelTheDrag() {
        grab()
        grip.lose(WristSide.RIGHT)
        sample(false, centerPoint)
        assertTrue(saved.isEmpty())
        grab()
        sample(false, centerPoint, id = 8L)
        assertNull(grip.drag)
        assertTrue(saved.isEmpty())
        assertEquals(listOf(7L, 7L), released)
    }

    @Test fun anotherHandCannotReleaseTheDrag() {
        grab()
        grip.sample(WristSide.LEFT, 8L, false, true) { fingersPoint }
        assertSame(app, grip.drag?.app)
        sample(false, centerPoint)
        assertEquals(listOf(center to app), saved)
    }

    @Test fun aHeldGripMustReturnToNeutralBeforeStarting() {
        sample(true, appPoint)
        sample(true, appPoint)
        sample(false, centerPoint)
        assertNull(grip.drag)
        assertTrue(saved.isEmpty())
        grab()
        sample(false, centerPoint, available = false)
        assertTrue(saved.isEmpty())
        assertEquals(claimed, released)
    }

    @Test fun closingTheSettingsCancelsAndClearsHitAreas() {
        grab()
        grip.closePanel()
        sample(false, centerPoint)
        assertNull(grip.drag)
        assertTrue(grip.apps.isEmpty())
        assertTrue(grip.targets.isEmpty())
        assertTrue(saved.isEmpty())
    }
}
