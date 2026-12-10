package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class LauncherAppTest {
    private val gentoo = LauncherSource("gentoo-id", "Gentoo", true)
    private val ubuntu = LauncherSource.UBUNTU
    private val firefox = LauncherEntry("old-token", "Firefox", "browser", true, null, "firefox.desktop")
    private val catalog = LauncherUi(connected = true, catalogComplete = true, entries = listOf(firefox))
    private fun target(source: LauncherSource, host: String) =
        LauncherTarget(AppRef.forEntry(source, firefox, host), source, source.title, firefox)
    private val button = target(gentoo, gentoo.profile)

    private fun LauncherTarget.at(state: LauncherUi, source: LauncherSource? = this.source,
                                 connection: String? = (ref as? AppRef.Hosted)?.connection,
                                 binding: String? = null, capacity: LauncherCapacity = LauncherCapacity()) =
        resolve(source, connection, source?.title, state, listOf(firefox), binding, capacity)

    @Test fun offlinePressWaitsForLiveCatalogAndUsesItsNewLaunchToken() {
        val offline = LauncherUi(menuRefreshFailed = true, firstFailure = "CONNECT_TIMEOUT")
        val wait = PendingLauncherOpen(button, false, 1, 1, 100, offline)
        assertTrue(button.at(offline).needsConnection)
        assertEquals(PendingLauncherOpen.Outcome.WAIT, wait.evaluate(button.at(offline), 1))
        val loading = offline.copy(busy = true, menuRefreshFailed = false, firstFailure = null)
        assertEquals(PendingLauncherOpen.Outcome.WAIT, wait.evaluate(button.at(loading), 2))
        val ready = button.at(catalog.copy(entries = listOf(firefox.copy(id = "new-token"))))
        assertEquals(PendingLauncherOpen.Outcome.OPEN, wait.evaluate(ready, 3))
        assertEquals("new-token", ready.entry.id)
        assertEquals(PendingLauncherOpen.Outcome.TIMEOUT, wait.evaluate(ready, 101))
    }

    @Test fun reconnectReportsNewFailureAndRefusesRemovedOrReboundTargets() {
        val offline = LauncherUi(firstFailure = "CONNECT_TIMEOUT")
        val wait = PendingLauncherOpen(button, true, 4, 2, 100, offline)
        wait.observe(offline.copy(busy = true))
        assertEquals(PendingLauncherOpen.Outcome.FAILED, wait.evaluate(button.at(offline), 10))
        assertEquals(PendingLauncherOpen.Outcome.REFUSED, wait.evaluate(button.at(catalog.copy(entries = emptyList())), 20))
        val rebound = button.at(offline, gentoo, "another-host")
        assertFalse(rebound.needsConnection)
        assertEquals(PendingLauncherOpen.Outcome.REFUSED, wait.evaluate(rebound, 30))
    }

    @Test fun twoFirefoxButtonsResolveIndependentlyAndPressUsesCurrentCatalog() {
        val ubuntuButton = target(ubuntu, "ubuntu:binding")
        var gentooState = catalog
        val renamed = firefox.copy(id = "new-token", label = "Firefox ESR", icon = "new-icon")
        fun read(item: LauncherTarget) = if (item.ref == button.ref) item.at(gentooState) else item.at(catalog)
        val calls = mutableListOf<Pair<String, String>>()
        fun press(item: LauncherTarget) = openResolvedLauncherApp(item, ::read) {
            calls += it.connection to it.entry.id
        }
        assertEquals("Firefox · Gentoo", read(button).title)
        assertEquals("Firefox · Ubuntu", read(ubuntuButton).title)
        gentooState = LauncherUi()
        assertEquals("Gentoo 未接続", press(button))
        assertNull(press(ubuntuButton))
        gentooState = catalog.copy(menuRefreshFailed = true)
        assertEquals("Gentoo のアプリ一覧を確認できません", press(button))
        gentooState = catalog.copy(entries = emptyList())
        assertEquals("Gentoo で対象のアプリが見つかりません", press(button))
        gentooState = catalog.copy(entries = listOf(renamed))
        assertEquals("Firefox ESR · Gentoo", read(button).title)
        assertEquals("new-icon", read(button).entry.icon)
        assertNull(press(button))
        assertEquals(listOf("ubuntu:binding" to "old-token", "gentoo-id" to "new-token"), calls)
    }

    @Test fun staleHostAndIncompleteOrAmbiguousCatalogCannotLaunch() {
        assertNotNull(button.at(catalog, null).refusal)
        assertNotNull(button.at(catalog, ubuntu, "ubuntu:other").refusal)
        assertNotNull(target(ubuntu, "ubuntu:old").at(catalog, ubuntu, "ubuntu:new").refusal)
        assertEquals("Gentoo のアプリ一覧を確認できません",
            button.at(catalog.copy(catalogComplete = false, entries = emptyList())).refusal)
        assertNotNull(button.at(catalog.copy(menuRefreshing = true)).refusal)
        assertNotNull(button.at(catalog.copy(entries = listOf(firefox, firefox.copy(id = "other")))).refusal)
        assertNotNull(button.at(catalog.copy(entries = listOf(firefox.copy(id = "firefox.desktop", desktopId = null)))).refusal)
        val renamed = gentoo.copy(title = "作業机")
        assertEquals("Firefox · 作業机", button.at(catalog, renamed).title)
    }

    @Test fun legacyHandAndFavoriteKeysKeepTheirIdentity() {
        for ((source, old, host, entry) in listOf(
            Case(ubuntu, "UBUNTU", "ubuntu:original", firefox),
            Case(LauncherSource.TERMUX, "TERMUX", "termux-local", firefox.copy(id = "chromium-termux", desktopId = null)),
        )) {
            val id = entry.desktopId ?: entry.id
            val raw = org.json.JSONObject().put("source", old).put("host", host).put("app", id)
                .put("desktop", entry.desktopId != null).put("label", entry.label).put("icon", entry.icon)
                .put("hostLabel", source.title).toString()
            val target = checkNotNull(HandTapAssignment.decode(raw)).target
            assertEquals("$host:$id", target.ref.key())
            assertEquals(AppRef.forEntry(source, entry, host), target.ref)
            assertNull(target.at(catalog.copy(entries = listOf(entry))).refusal)
        }
    }
    private data class Case(val source: LauncherSource, val old: String, val host: String, val entry: LauncherEntry)

    @Test fun termuxButtonKeepsPairingAndRegisteredFile() {
        val source = LauncherSource.TERMUX
        val entry = firefox.copy(id = "custom-script", desktopId = null)
        val target = LauncherTarget(AppRef.Hosted(source.profile, entry.id), source, source.title, entry, "pair-a", "apps.toml")
        val state = catalog.copy(entries = listOf(entry), path = "apps.toml")
        assertNull(target.at(state, binding = "pair-a").refusal)
        assertNotNull(target.at(state, binding = "pair-b").refusal)
        assertNotNull(target.at(state.copy(path = "other.toml"), binding = "pair-a").refusal)
    }

    @Test fun delayedRetryKeepsOriginalTermuxFileForLegacyHandAssignment() {
        val source = LauncherSource.TERMUX
        val entry = firefox.copy(id = "custom-script", desktopId = null)
        val target = HandTapAssignment(source, source.profile, entry.id, false, entry.label, entry.icon, source.title).target
        val original = catalog.copy(entries = listOf(entry), path = "original.toml")
        val key = target.at(original).key
        val changed = original.copy(path = "other.toml")
        assertNotNull(openResolvedLauncherApp(target, { it.at(changed) }, key) { fail("changed catalog") })
    }

    @Test fun builtInRouteWorksWithNoRemoteAndFullAppCapacity() {
        val source = LauncherSource.EIDOLON
        val entry = SettingsRoute.HAND_TAP.entry()
        val target = LauncherTarget(AppRef.BuiltIn(entry.id), source, source.title, entry)
        val opened = mutableListOf<AppRef>()
        val reason = openResolvedLauncherApp(target, {
            it.at(catalog.copy(entries = listOf(entry)), capacity = LauncherCapacity(used = LauncherCapacity.MAX_APPS))
        }) { opened += it.target.ref }
        assertNull(reason)
        assertEquals(listOf(AppRef.BuiltIn("settings.hand-tap")), opened)
    }
}
