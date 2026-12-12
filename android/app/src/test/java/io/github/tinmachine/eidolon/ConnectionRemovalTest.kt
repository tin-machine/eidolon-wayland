package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ConnectionRemovalTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val key = "a".repeat(32)
    private val owner = "b".repeat(64)

    private fun put(path: String, text: String = "fixture"): File =
        File(root, path).apply { parentFile.mkdirs(); writeText(text) }

    @Test fun primaryRemovalReplaysAfterPartialDeletionAndKeepsOtherHosts() {
        val plan = ConnectionRemoval(LinuxConnectionProfile.ID, owner, setOf(key), false)
        val files = listOf("linux-profile/remote-linux.json", "linux-storage-v3-anchor.json",
            "linux-storage-v3/record.json", "linux-storage-v3/commit.json", "linux-storage-v3/transaction.json",
            "linux-desktop-v3/transaction.json", "linux-desktop-v3/connection.json", "linux-desktop/active-backend.json",
            "linux-desktop/desktop-pins.json", "linux-keys/$key/identity.json")
        files.forEach { put(it) }
        val kept = listOf("credentials/profile.json", "credentials/identity.json", "credentials-remote-linux/identity.json",
            "linux-keys/${"d".repeat(32)}/identity.json", "linux-desktop/probe.json").map { put(it) }
        File(root, files.first()).delete()
        repeat(2) { ConnectionRemoval.decode(plan.encode()).removeFiles(root) }
        assertTrue(files.none { File(root, it).exists() })
        assertFalse(File(root, "linux-storage-v3").exists())
        assertFalse(File(root, "linux-desktop-v3").exists())
        assertTrue(kept.all { it.readText() == "fixture" })
    }

    @Test fun termuxOnlyRemovesPairingAndAdditionalLinuxOnlyItsOwnKeys() {
        val profile = put("credentials/profile.json")
        val identity = put("credentials/identity.json")
        val primary = put("linux-profile/remote-linux.json")
        val client = put("linux-keys/$key/public.json")
        ConnectionRemoval("c".repeat(32), owner, setOf(key), false).removeFiles(root)
        assertFalse(client.exists())
        assertTrue(profile.exists())
        ConnectionRemoval(LauncherSource.TERMUX.profile, null, emptySet(), false).removeFiles(root)
        assertFalse(profile.exists())
        assertTrue(identity.exists() && primary.exists())
    }

    @Test fun unexpectedFileOrLinkRefusesBeforeRemovingAnyData() {
        val profile = put("linux-profile/remote-linux.json")
        val foreign = put("linux-storage-v3/unrelated.json")
        val plan = ConnectionRemoval(LinuxConnectionProfile.ID, owner, emptySet(), false)
        assertThrows(IllegalStateException::class.java) { plan.removeFiles(root) }
        assertTrue(foreign.exists() && profile.exists())
        foreign.delete()
        Files.createSymbolicLink(File(root, "linux-storage-v3/record.json").toPath(), profile.toPath())
        assertThrows(IllegalStateException::class.java) { plan.removeFiles(root) }
        assertTrue(profile.exists())
    }

    @Test fun pendingWorkIsCheckedInTheOwningWorkspace() {
        val storage = "c".repeat(32)
        val app = "a".repeat(64)
        val journal = put("eidolon-workspace-3/ubuntu_systemd_v1/$owner/$storage/$app/pending.json")
        val pending = ConnectionRemoval.pendingSystemd(root, owner, storage)
        assertEquals(listOf(3), pending.map { it.slot })
        assertEquals(listOf(app), pending.map { it.app })
        assertThrows(IllegalStateException::class.java) { ConnectionRemoval.requireRecovered(root, storage, owner, storage) }
        assertTrue(journal.exists())
        ConnectionRemoval.requireRecovered(root, "d".repeat(32), owner, "d".repeat(32))
        val path = "eidolon-termux/transport-state/transport-pending.json"
        put(path, """{"schema":1,"entries":[{}]}""")
        assertThrows(IllegalStateException::class.java) { ConnectionRemoval.requireRecovered(root, LauncherSource.TERMUX.profile, null, null) }
        put(path, """{"schema":1,"entries":[]}""")
        ConnectionRemoval.requireRecovered(root, LauncherSource.TERMUX.profile, null, null)
    }
}
