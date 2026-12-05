package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppRefTest {
    @Test fun distinctHostsKeepIdenticalDesktopIdsSeparate() {
        val entry = LauncherEntry("session-token", "Firefox", "builtin:web", true, null, "firefox.desktop")
        val gentoo = LauncherSource("gentoo", "Gentoo", true)
        val ubuntu = LauncherSource("ubuntu", "Ubuntu", true)
        assertNotEquals(AppRef.forEntry(gentoo, entry, gentoo.profile), AppRef.forEntry(ubuntu, entry, ubuntu.profile))
        assertEquals(AppRef.forEntry(gentoo, entry, gentoo.profile),
            AppRef.forEntry(gentoo.copy(title = "Renamed"), entry.copy(id = "new-session-token"), gentoo.profile))
    }

    @Test fun builtInSettingsDoNotUseTheRemoteAppBudget() {
        val route = SettingsRoute.HUD
        assertEquals(AppRef.BuiltIn("settings.hud"), AppRef.forEntry(LauncherSource.EIDOLON, route.entry(), "eidolon"))
        assertNotEquals(AppRef.Hosted("remote-linux", route.id), AppRef.BuiltIn(route.id))
        assertNull(LauncherCapacity(used = LauncherCapacity.MAX_APPS).refusal(LauncherSource.EIDOLON))
        assertEquals(SettingsRoute.entries.size, SettingsRoute.entries.map(SettingsRoute::id).toSet().size)
    }
}
