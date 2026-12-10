package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RegisteredConnectionsTest {
    private val installation = "1".repeat(32)
    private val key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEB"
    private fun profile(user: String) = LinuxConnectionProfile.propose(
        LinuxConnectionDraft("PC $user", "192.0.2.2", "22", user, key), installation, null)

    @Test fun freshInstallationDoesNotRegisterHostsFromStartupPreferences() {
        assertTrue(migrateRegisteredConnections(false, null, emptyList(), setOf("remote-linux", "termux-local")).isEmpty())
    }

    @Test fun importsConfiguredProvidersAndRetainsAdditionalLinuxAndWindowsIdentity() {
        val primary = profile("first")
        val second = profile("second")
        val id = "3".repeat(32)
        val record = LinuxStorageRecord.from(StorageCapture.from(installation, second),
            StorageInstallationId("4".repeat(32)), ProfileStorageId(id))
        val linux = LauncherConnection.Linux(id, "Second", LauncherConnectionStore.Slots.first, second, record,
            UbuntuSystemdPin("/usr/bin/waypipe", "5".repeat(64)), "6".repeat(32))
        val windows = LauncherConnection.Windows("7".repeat(32), "Office", "pc.example", 3389, "user", null, emptyList())
        val rows = migrateRegisteredConnections(true, primary, listOf(linux, windows),
            setOf("ubuntu:${primary.binding()}", id, windows.id))
        assertEquals(listOf(LauncherSource.UBUNTU, LauncherSource.TERMUX, linux.source, windows.source), rows.map { it.source })
        assertEquals(listOf(true, false, true, false), rows.map { it.startup })
        assertEquals(primary.displayName, rows.first().name)
        assertEquals(linux.copy(startup = true), rows[2])
        assertEquals(windows, rows.last())
        val renamed = rows[2].updated(name = "Lab")
        val entry = LauncherEntry("token", "Editor", "", true, null, "editor.desktop")
        val target = LauncherTarget(AppRef.Hosted(id, "editor.desktop"), linux.source, linux.name, entry)
        val resolved = target.resolve(renamed.source, renamed.id, renamed.name,
            LauncherUi(connected = true, catalogComplete = true, entries = listOf(entry)), emptyList(), null, LauncherCapacity())
        assertNull(resolved.refusal)
        assertEquals("Lab", resolved.host)
        assertEquals(rows[0].source, rows[0].updated(name = "Linux PC").source)
    }

    @Test fun startupFollowsThePinnedPrimaryAndTermuxPairing() {
        val saved = profile("owner")
        val rows = migrateRegisteredConnections(true, saved, emptyList(), setOf("ubuntu:stale", "termux-local"))
        assertEquals(listOf(false, true), rows.map { it.startup })
    }
}
