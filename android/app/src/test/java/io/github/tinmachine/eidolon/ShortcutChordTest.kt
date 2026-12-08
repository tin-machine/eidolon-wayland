package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class ShortcutChordTest {
    private val ctrl = setOf(ShortcutModifier.Ctrl)
    private val previous = SpatialInputAction.PREVIOUS
    private val next = SpatialInputAction.NEXT
    private val foot = SpatialInputBindings.FOOT
    private val f2 = ShortcutChord("F2", emptySet())

    @Test fun protectsTypingAndFixedKeysIncludingMouseExtraModifiers() {
        for (label in listOf("A", "Shift+A", "Ctrl+Alt+L", "Shift+Space", "Ctrl+Alt+Shift+M", "F13", "Ctrl+Ctrl+A")) {
            assertNull(label, ShortcutChord.parse(label))
        }
        for (label in listOf("F1", "F12", "Ctrl+F", "Alt+PageDown", "Shift+Up")) {
            assertEquals(label, ShortcutChord.parse(label)?.label)
        }
    }

    @Test fun keyboardProfilesInheritIndependentlyFromGesturesAndMissingKeysPassThrough() {
        val config = SpatialInputBindings().assignKey(null, previous, f2.label)
            .assignKey(foot, previous, SpatialInputBindings.DISABLED)
        assertEquals(previous, config.keyAction(null, f2))
        assertNull(config.keyAction(foot, f2))
        assertEquals(previous, config.assignKey(foot, previous, null).keyAction(foot, f2))
        assertEquals(previous, config.resolve(MicroGesture.LEFT_LEFT, foot).action)
        assertNull(config.keyAction(null, ShortcutChord("K", ctrl)))
        assertNull(config.assignKey(null, SpatialInputAction.SUMMON, "F1").keyAction(null, ShortcutChord("F1", emptySet())))
        assertFalse(config.enabled)
    }

    @Test fun readsBuild231AndKeepsGesturesWhenSavingNewShortcuts() {
        val previousSettings = """{"schemaVersion":1,"defaultsVersion":1,"enabled":true,"footPreset":true,
            "common":{"micro.left.tap":"hud.toggle"},"apps":{"linux:foot":{"micro.right.back":"disabled"}}}"""
        val original = SpatialInputStore.decode(previousSettings)
        assertTrue(original.keyboardChords.isEmpty())
        val edited = original.assignKey(null, previous, "Ctrl+P").assignKey(foot, previous, SpatialInputBindings.DISABLED)
        val saved = SpatialInputStore.decode(SpatialInputStore.encode(edited).toString())
        assertEquals(edited, saved)
        assertEquals(original.resolve(MicroGesture.RIGHT_BACK, foot), saved.resolve(MicroGesture.RIGHT_BACK, foot))
        assertEquals(previous, saved.keyAction(null, ShortcutChord("P", ctrl)))
        assertNull(saved.keyAction(foot, ShortcutChord("P", ctrl)))
    }

    @Test fun detectsConflictsAcrossInheritedAndExplicitOverridesAndRejectsAmbiguousStoredKeys() {
        val config = SpatialInputBindings().assignKey(foot, next, f2.label)
        assertNotNull(config.keyConflict(previous, null, f2.label))
        assertNotNull(config.keyConflict(previous, foot, f2.label))
        assertNull(config.keyConflict(previous, "linux:firefox", f2.label))
        assertNull(config.assignKey(null, previous, f2.label).keyAction(foot, f2))
        val explicit = config.assignKey(foot, previous, "F3")
        assertNull(explicit.keyConflict(previous, null, f2.label))
    }

    @Test fun ownedPressRunsOnceAndRetainsItsReleaseAcrossFocusReset() {
        val keys = ShortcutKeyPresses()
        var count = 0
        fun press() = keys.down(1, 7, 12, false) { ShortcutKeyDispatch(false) { count++ } }
        assertTrue(press())
        assertTrue(press())
        keys.reset()
        assertTrue(keys.owns(1, 7, 12))
        keys.released(1, 7, 12, false)
        assertFalse(keys.owns(1, 7, 12))
        assertEquals(1, count)
    }

    @Test fun terminalScrollWaitsForBothModifiersOfItsKeyboardAndCancelsOnInterruption() {
        val keys = ShortcutKeyPresses()
        var count = 0
        fun start() {
            keys.down(1, 10, 1, true) { null }
            keys.down(1, 11, 2, true) { null }
            assertTrue(keys.down(1, 12, 3, false) { ShortcutKeyDispatch(true) { count++ } })
            keys.released(1, 12, 3, false)
        }
        fun finish() {
            keys.released(1, 10, 1, false)
            keys.released(1, 11, 2, false)
        }
        start()
        keys.released(2, 10, 1, false)
        keys.released(1, 11, 2, false)
        assertEquals(0, count)
        keys.released(1, 10, 1, false)
        assertEquals(1, count)
        start()
        keys.down(1, 13, 4, false) { null }
        finish()
        start()
        keys.reset()
        finish()
        start()
        keys.removed(1)
        finish()
        assertEquals(1, count)
    }
}
