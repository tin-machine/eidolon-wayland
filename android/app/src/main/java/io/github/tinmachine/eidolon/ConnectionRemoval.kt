package io.github.tinmachine.eidolon

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.KeyStore

/** Recorded before the directory or provider files change. Replay only uses fixed, local paths. */
internal class ConnectionRemoval(val id: String, val owner: String?, val keys: Set<String>, val discardDraft: Boolean) {
    init {
        require(id == LauncherSource.TERMUX.profile || id == LinuxConnectionProfile.ID || LinuxStorageIdentity.hex(id, 32))
        require(owner == null || LinuxStorageIdentity.hex(owner, 64))
        require(keys.all { LinuxStorageIdentity.hex(it, 32) })
        require(id != LauncherSource.TERMUX.profile || owner == null && keys.isEmpty() && !discardDraft)
    }

    fun encode() = JSONObject().put("id", id).put("owner", owner.orEmpty())
        .put("keys", JSONArray(keys.toList())).put("discard_draft", discardDraft).toString()

    fun purge(context: Context) = LinuxStorageIo.serialized {
        val root = context.noBackupFilesDir
        removeFiles(root)
        if (keys.isNotEmpty()) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keys.forEach { store.deleteEntry("eidolon.identity.linux.$it") }
        }
        if (id == LinuxConnectionProfile.ID && owner != null) {
            val primary = context.getSharedPreferences("linux_primary_keys", Context.MODE_PRIVATE)
            check(primary.edit().remove(owner).remove("public.$owner").commit())
            val waypipe = context.getSharedPreferences("ubuntu_systemd", Context.MODE_PRIVATE)
            val edit = waypipe.edit()
            waypipe.all.keys.filter { it.startsWith("$owner.") }.forEach(edit::remove)
            check(edit.commit())
        }
        if (discardDraft) check(context.getSharedPreferences("linux_enrollment_draft", Context.MODE_PRIVATE).edit().clear().commit())
    }

    fun checkFiles(root: File) { processFiles(root, false) }
    internal fun removeFiles(root: File) { processFiles(root, true) }

    private fun processFiles(root: File, remove: Boolean) {
        val paths = buildList {
            when (id) {
                LauncherSource.TERMUX.profile -> addAll(listOf("credentials/profile.json", "credentials/profile.json.tmp"))
                LinuxConnectionProfile.ID -> addAll(primaryFiles)
            }
            for (key in keys) for (file in listOf("public.json", "identity.json", "public.json.tmp", "identity.json.tmp"))
                add("linux-keys/$key/$file")
        }
        val directories = buildList {
            if (id == LinuxConnectionProfile.ID) addAll(listOf("linux-storage-v3", "linux-desktop-v3"))
            for (key in keys) add("linux-keys/$key")
        }
        // Check every path before the first unlink, including any unknown entries in owned directories.
        val base = root.canonicalFile
        (paths + directories).forEach { path ->
            var node = base
            for (part in path.split('/')) {
                node = File(node, part)
                check(!Files.isSymbolicLink(node.toPath()))
            }
        }
        paths.forEach { check(!File(base, it).exists() || File(base, it).isFile) }
        directories.forEach { path ->
            val dir = File(base, path)
            if (dir.exists()) check(checkNotNull(dir.list()).all { "$path/$it" in paths })
        }
        if (remove) for (path in paths + directories) Files.deleteIfExists(File(base, path).toPath())
    }

    data class PendingSystemd(val slot: Int, val app: String)

    companion object {
        private val primaryFiles = listOf("linux-profile/remote-linux.json", "linux-storage-v3-anchor.json",
            "linux-storage-v3/record.json", "linux-storage-v3/commit.json", "linux-storage-v3/transaction.json",
            "linux-desktop-v3/connection.json", "linux-desktop-v3/transaction.json",
            "linux-desktop/active-backend.json", "linux-desktop/desktop-pins.json")

        fun decode(raw: String): ConnectionRemoval {
            val value = JSONObject(raw)
            val keys = value.getJSONArray("keys")
            return ConnectionRemoval(value.getString("id"), value.getString("owner").ifEmpty { null },
                (0 until keys.length()).map(keys::getString).toSet(), value.getBoolean("discard_draft"))
        }

        private fun workspaces(files: File) = listOf(files, File(files, "eidolon-termux")) +
            LauncherCapacity.workspaces.map { File(files, "eidolon-workspace-$it") }

        fun pendingSystemd(files: File, owner: String?, storage: String?): List<PendingSystemd> = buildList {
            if (owner == null || storage == null) return@buildList
            require(LinuxStorageIdentity.hex(owner, 64) && LinuxStorageIdentity.hex(storage, 32))
            for ((slot, workspace) in workspaces(files).withIndex()) {
                val directory = File(workspace, "ubuntu_systemd_v1/$owner/$storage")
                if (!directory.exists()) continue
                check(directory.canonicalFile == directory.absoluteFile)
                for (app in checkNotNull(directory.listFiles())) {
                    check(app.canonicalFile == app.absoluteFile && app.isDirectory)
                    val names = checkNotNull(app.list())
                    check(names.none { it.startsWith(".pending-") })
                    if ("pending.json" in names) {
                        check(LinuxStorageIdentity.hex(app.name, 64))
                        add(PendingSystemd(slot, app.name))
                    }
                }
            }
        }

        fun requireRecovered(files: File, id: String, owner: String?, storage: String?) {
            check(pendingSystemd(files, owner, storage).isEmpty()) { "SYSTEMD_CLEANUP_PENDING" }
            for (workspace in workspaces(files)) {
                if (id == LauncherSource.TERMUX.profile) {
                    val file = File(workspace, "transport-state/transport-pending.json")
                    if (file.exists()) {
                        check(file.length() in 1..16384)
                        val journal = JSONObject(file.readText())
                        check(journal.getInt("schema") == 1 && journal.getJSONArray("entries").length() == 0)
                    }
                }
                if (id == LinuxConnectionProfile.ID) {
                    for (name in listOf("linux-desktop-state", "linux-desktop-v3-state"))
                        requireNoPending(File(workspace, name))
                }
            }
        }

        private fun requireNoPending(dir: File) {
            if (dir.exists()) {
                check(dir.canonicalFile == dir.absoluteFile)
                check(checkNotNull(dir.list()).none { it == "pending.json" || it.startsWith(".pending-") })
            }
        }
    }
}
