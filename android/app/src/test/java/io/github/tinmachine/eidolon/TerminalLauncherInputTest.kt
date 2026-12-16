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

    @Test fun restoringOneActionChecksBothTheOtherTerminalActionsAndCommonKeys() {
        val defaults = TerminalAction.entries.associateWith { it.default }
        val paste = TerminalAction.PASTE
        val history = TerminalAction.HISTORY
        val bindings = defaults + mapOf(history to paste.default, paste to "F2")
        val appOnly = SpatialInputBindings().assignKey(SpatialInputBindings.FOOT, SpatialInputAction.HUD, "F2")
        val common = appOnly.assignKey(null, SpatialInputAction.HUD, history.default)
        assertTrue(terminalShortcutConflict(paste, paste.default, bindings, common)!!.contains(history.label))
        assertTrue(terminalShortcutConflict(history, history.default, bindings, common)!!.contains(SpatialInputAction.HUD.label))
        assertNull(terminalShortcutConflict(paste, "", bindings, common))
        assertNull(terminalShortcutConflict(paste, "F2", bindings, appOnly))
        assertNull(terminalShortcutConflict(history, history.default, bindings, appOnly))
        assertTrue(defaults.all { (a, v) -> terminalShortcutConflict(a, v, defaults, appOnly) == null })
    }

    @Test fun onlyConfirmedShellExitCanAutoCloseAndFailuresKeepReconnect() {
        assertFalse(TerminalConnectionStatus.Ready.reconnect)
        assertFalse(TerminalConnectionStatus.Opening.reconnect)
        assertTrue(TerminalConnectionStatus.OpenTimeout.reconnect)
        assertEquals("終了 7", TerminalConnectionStatus.fromWire("exit 7").label)
        assertTrue(TerminalConnectionStatus.fromWire("exit 0").shellExited)
        val reasons = listOf("channel_open_failed", "channel_rejected", "channel_open_timeout", "setup_timeout",
            "pty_rejected", "shell_rejected", "disconnected", "missing_exit_status", "exit_signal",
            "channel_failure", "write_failed", "output_queue_full", "unknown")
        val states = reasons.map { TerminalConnectionStatus.fromWire(it) }
        assertEquals(reasons.size, states.map { it.reason }.distinct().size)
        assertTrue(states.all { it.reconnect && !it.shellExited })
        assertFalse(TerminalConnectionStatus.fromWire("exit invalid").shellExited)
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
