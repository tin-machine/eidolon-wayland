package io.github.tinmachine.eidolon

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

internal sealed interface LauncherConnection {
    val id: String
    val name: String
    val startup: Boolean get() = false
    val source: LauncherSource
        get() = LauncherSource(id, name, this is Linux)

    /** The provider owns pairing and recovery data. The directory owns registration. */
    data class LocalProfile(override val source: LauncherSource, override val name: String,
                            override val startup: Boolean = false) : LauncherConnection {
        override val id get() = source.profile
        init { require(source == LauncherSource.TERMUX || source == LauncherSource.UBUNTU) }
    }

    fun updated(name: String = this.name, startup: Boolean = this.startup): LauncherConnection = when (this) {
        is LocalProfile -> copy(name = name, startup = startup)
        is Linux -> copy(name = name, startup = startup)
        is Windows -> copy(name = name).also { require(!startup) }
    }

    data class Linux(
        override val id: String,
        override val name: String,
        val slot: Int,
        val profile: ConnectionProfileV2.Value,
        val storage: LinuxStorageRecord,
        val waypipe: UbuntuSystemdPin,
        val clientKeyId: String? = null,
        override val startup: Boolean = false,
    ) : LauncherConnection {
        fun systemdBinding(): String = waypipe.encode().put("schema", 1)
            .put("storage", JSONObject(storage.canonical().decodeToString())).toString()

        override fun toString() = "LinuxConnection(<private>)"
    }

    data class Windows(
        override val id: String,
        override val name: String,
        val host: String,
        val port: Int,
        val username: String,
        val certificate: String?,
        val apps: List<RemoteApp>,
    ) : LauncherConnection {
        init {
            require(host.length in 1..253 && host.split('.').all { WindowsLabel.matches(it) })
            require(port in 1..65535)
            require(username.isNotBlank() && username.length <= 160 && username.none(Char::isISOControl))
            require(certificate == null || LinuxStorageIdentity.hex(certificate, 64))
            require(apps.size <= 32 && apps.map { it.alias }.toSet().size == apps.size)
        }

        override fun toString() = "WindowsConnection(<private>)"
    }

    data class RemoteApp(val alias: String, val name: String) {
        init {
            require(alias.isNotBlank() && alias.length <= 128 && alias.none(Char::isISOControl))
            require(validName(name))
        }
    }

    companion object {
        private val WindowsLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        fun validName(value: String) = value.isNotBlank() && value.length <= 80 && value.none(Char::isISOControl)
        fun newId() = UUID.randomUUID().toString().replace("-", "")
    }
}

/** Atomic registration directory, including hosts whose transport state has a dedicated provider. */
internal class LauncherConnectionStore(root: File, private val installation: String) {
    private val file = AtomicFile(File(root, "launcher-connections.json"))

    private val removal = AtomicFile(File(root, "connection-removal.json"))

    fun beginRemoval(plan: ConnectionRemoval) {
        check(!removal.baseFile.exists())
        val data = plan.encode().encodeToByteArray()
        val output = removal.startWrite()
        try {
            output.write(data)
            removal.finishWrite(output)
        } catch (failure: Exception) {
            removal.failWrite(output)
            throw failure
        }
        check(removal.openRead().use { it.readBytes() }.contentEquals(data))
    }

    fun finishRemoval(purge: (ConnectionRemoval) -> Unit) {
        val raw = try { removal.openRead().bufferedReader().use { it.readText() } }
        catch (missing: FileNotFoundException) { if (removal.baseFile.exists()) throw missing else return }
        val plan = ConnectionRemoval.decode(raw)
        val rows = load { error("CONNECTION_MIGRATION_PENDING") }
        val kept = rows.filterNot { it.id == plan.id }
        if (kept.size != rows.size) save(kept)
        purge(plan)
        removal.delete()
        check(!removal.baseFile.exists())
    }

    fun load(migrate: (List<LauncherConnection>) -> List<LauncherConnection>): List<LauncherConnection> {
        val bytes = try {
            file.openRead().use { it.readNBytes(MaxBytes + 1) }
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            null
        }
        if (bytes == null) return migrate(emptyList()).also(::save)
        require(bytes.size <= MaxBytes)
        val envelope = JSONObject(bytes.decodeToString())
        val schema = envelope.getInt("schema")
        require(schema == 2 || schema == 1 && bytes.size <= LegacyMaxBytes)
        val rows = envelope.getJSONArray("connections")
        require(rows.length() <= if (schema == 1) MaxConnections else MaxConnections + 2)
        val connections = List(rows.length()) { index -> decode(rows.getJSONObject(index), schema) }
        validate(connections)
        return if (schema == 1) migrate(connections).also(::save) else connections
    }

    fun save(connections: List<LauncherConnection>) {
        validate(connections)
        val bytes = JSONObject().put("schema", 2)
            .put("connections", JSONArray(connections.map(::encode))).toString().encodeToByteArray()
        require(bytes.size <= MaxBytes)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
        check(file.openRead().use { it.readNBytes(MaxBytes + 1) }.contentEquals(bytes)) { "CONNECTION_WRITE_FAILED" }
    }

    private fun decode(value: JSONObject, schema: Int): LauncherConnection {
        val id = value.getString("id")
        val name = value.getString("name")
        val startup = if (schema == 2) value.get("startup") as Boolean else false
        return when (value.getString("type")) {
            "termux", "primary-linux" -> {
                val source = if (value.getString("type") == "termux") LauncherSource.TERMUX else LauncherSource.UBUNTU
                require(schema == 2 && id == source.profile)
                LauncherConnection.LocalProfile(source, name, startup)
            }
            "linux" -> {
                val profile = LinuxConnectionProfile.decode(value.getString("profile").encodeToByteArray(), installation)
                val storage = LinuxStorageIdentityCodec.decode(value.getString("storage").encodeToByteArray())
                storage.matchesCapture(StorageCapture.from(installation, profile))
                require(storage.profileStorageId.value == id)
                LauncherConnection.Linux(id, name, value.getInt("slot"), profile, storage,
                    UbuntuSystemdPin.decode(value.getString("waypipe")),
                    if (value.has("client_key_id")) value.getString("client_key_id") else null, startup)
            }
            "windows" -> {
                require(!startup)
                val apps = value.getJSONArray("apps")
                require(apps.length() <= 32)
                LauncherConnection.Windows(id, name, value.getString("host"), value.getInt("port"),
                    value.getString("username"), value.optString("certificate").ifEmpty { null },
                    List(apps.length()) { apps.getJSONObject(it).let { row ->
                        LauncherConnection.RemoteApp(row.getString("alias"), row.getString("name"))
                    } })
            }
            else -> error("CONNECTION_TYPE_INVALID")
        }
    }

    private fun encode(connection: LauncherConnection): JSONObject =
        JSONObject().put("id", connection.id).put("name", connection.name).put("startup", connection.startup).apply {
            when (connection) {
                is LauncherConnection.LocalProfile -> put("type", if (connection.source == LauncherSource.TERMUX) "termux" else "primary-linux")
                is LauncherConnection.Linux -> put("type", "linux").put("slot", connection.slot)
                    .put("profile", ConnectionProfileV2Codec.encode(connection.profile).decodeToString())
                    .put("storage", connection.storage.canonical().decodeToString())
                    .put("waypipe", connection.waypipe.encode().toString()).put("client_key_id", connection.clientKeyId)
                is LauncherConnection.Windows -> put("type", "windows").put("host", connection.host)
                    .put("port", connection.port).put("username", connection.username)
                    .put("certificate", connection.certificate.orEmpty())
                    .put("apps", JSONArray(connection.apps.map { JSONObject().put("alias", it.alias).put("name", it.name) }))
            }
        }

    private fun validate(connections: List<LauncherConnection>) {
        require(connections.count { it !is LauncherConnection.LocalProfile } <= MaxConnections && connections.map { it.id }.toSet().size == connections.size)
        require(connections.all {
            if (it is LauncherConnection.LocalProfile) it.name.isNotBlank() && it.name.length <= 160 && it.name.none(Char::isISOControl)
            else LinuxStorageIdentity.hex(it.id, 32) && LauncherConnection.validName(it.name)
        })
        val linux = connections.filterIsInstance<LauncherConnection.Linux>()
        require(linux.all { it.slot in Slots } && linux.map { it.slot }.distinct().size == linux.size)
        require(linux.all { it.clientKeyId == null || LinuxStorageIdentity.hex(it.clientKeyId, 32) })
        require(linux.map { it.storage.hostUserBinding }.distinct().size == linux.size)
    }

    companion object {
        val Slots = (LauncherCapacity.workspaces.last - 3)..LauncherCapacity.workspaces.last
        private const val MaxConnections = 16
        private const val LegacyMaxBytes = 128 * 1024
        // Leave room for registration metadata when upgrading a full schema 1 directory.
        private const val MaxBytes = LegacyMaxBytes + 4 * 1024
    }
}
