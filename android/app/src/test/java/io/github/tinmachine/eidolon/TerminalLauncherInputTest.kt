package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class TerminalLauncherInputTest {
    @Test fun catalogContainsProductionTerminalAndOnlyDebugOutline() {
        assertEquals(listOf(TerminalLauncher.TERMUX), TerminalLauncher.available(false))
        assertEquals(TerminalLauncher.entries, TerminalLauncher.available(true))
        for (builtin in TerminalLauncher.entries)
            assertEquals(AppRef.BuiltIn(builtin.id), AppRef.forEntry(LauncherSource.EIDOLON, builtin.entry()))
    }

    @Test fun terminalDefaultsAreDistinctAndDoNotShadowFixedShortcuts() {
        val labels = TerminalAction.entries.map { it.default }
        assertEquals(listOf("Ctrl+Space", "Ctrl+F", "Ctrl+V"), labels)
        assertTrue(labels.all { ShortcutChord.parse(it)?.label == it })
    }

    @Test fun menuRequiresNeutralAndACompletedShortPressWithinOneTrackingInterval() {
        val p = LeftMenuPress()
        assertFalse(p.sample(true, 10))
        assertFalse(p.sample(false, 20))
        assertFalse(p.sample(true, 30))
        assertTrue(p.sample(false, 170))
        assertFalse(p.sample(false, 205))
        assertFalse(p.sample(true, 300))
        assertFalse(p.sample(false, 900))
        assertFalse(p.sample(true, 1000))
        assertFalse(p.sample(null, 1050))
        assertFalse(p.sample(false, 1100))
    }
}
