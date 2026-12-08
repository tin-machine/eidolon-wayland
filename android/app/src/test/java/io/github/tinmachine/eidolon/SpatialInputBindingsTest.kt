package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpatialInputBindingsTest {
    private val foot = SpatialInputBindings.FOOT
    private val rightBack = MicroGesture.RIGHT_BACK

    @Test
    fun appInheritanceCommonAndDisabledAreDifferentSavedChoices() {
        val defaults = SpatialInputBindings(footPreset = true)
        assertEquals(SpatialInputAction.SCROLL_BACK, defaults.resolve(rightBack, foot).action)
        val common = defaults.assign(foot, rightBack, SpatialInputBindings.COMMON)
        val disabled = defaults.assign(foot, rightBack, SpatialInputBindings.DISABLED)
        assertNull(common.resolve(rightBack, foot).action)
        assertNull(disabled.resolve(rightBack, foot).action)

        assertEquals(SpatialInputAction.HUD, common.assign(null, rightBack, SpatialInputAction.HUD.id).resolve(rightBack, foot).action)
        assertNull(disabled.assign(null, rightBack, SpatialInputAction.HUD.id).resolve(rightBack, foot).action)
        assertEquals(SpatialInputAction.SCROLL_BACK, disabled.assign(foot, rightBack, null).resolve(rightBack, foot).action)
    }

    @Test
    fun unknownActionRemainsUnavailableInsteadOfFallingBack() {
        val settings = SpatialInputBindings().assign(null, MicroGesture.LEFT_BACK, "future.action")
        val unknown = settings.resolve(MicroGesture.LEFT_BACK, foot)
        assertEquals("future.action", unknown.id)
        assertNull(unknown.action)
        assertEquals(SpatialInputAction.SUMMON, settings.assign(null, MicroGesture.LEFT_BACK, null)
            .resolve(MicroGesture.LEFT_BACK, foot).action)
    }
}
