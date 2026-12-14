package io.github.tinmachine.eidolon

import android.os.SystemClock
import org.json.JSONObject

/** One independently recoverable Linux workspace. Host-worker only. */
internal class CompanionLinuxSession(
    val slot: Int,
    private val nextRequest: () -> String,
    private val provide: (Long, LinuxCredentialCapture, JSONObject) -> Boolean,
) {
    @Volatile var handle = 0L
        private set
    @Volatile var snapshot: JSONObject? = null
        private set
    var pending = false
        private set
    var message: String? = null
        private set
    private var attempt: LauncherFailures.Attempt? = null
    private var observation: LinuxAppObservation? = null
    private val failures get() = NativeSessionHost.appFailures
    private var selection: String? = null
    private var credentials: LinuxCredentialCapture? = null
    private var profile: ConnectionProfileV2.Value? = null
    private var capture = ""
    private data class Request(val id: String, val type: String)
    private var request: Request? = null
    private var lastRejection: String? = null
    private var connectRequest: String? = null
    private var initialConnectSent = false
    private var inspectSent = false
    private var deadline = 0L
    var stopping = false
        private set
    private val recoveryRetry = DesktopRecoveryRetry()
    private var retired = false
    private var launchSent = false
    private var wasRunning = false
    private var onLaunch: ((Long, String, String) -> Unit)? = null
    private var systemdPolicy: GuiSessionPolicy? = null
    var connection: LauncherConnection.Linux? = null
        private set
    private val hostLabel get() = connection?.name ?: "Ubuntu"

    var occupiesApp = false
        private set
    val recovering get() = handle != 0L && (stopping && occupiesApp || LauncherCapacity.recoveryPending(snapshot))
    var browsing = false
        private set
    var shelf = LauncherUi(linux = true)
        private set
    private var shownCatalog: LinuxDesktopV3Catalog? = null

    fun browse(primary: Long, profile: ConnectionProfileV2.Value, capture: String, scene: Long, xr: String, visible: Boolean,
               systemd: GuiSessionPolicy? = null, connection: LauncherConnection.Linux? = null) {
        if (handle == 0L && !begin(primary, profile, capture, null, scene, xr, visible, forBrowsing = true, systemd = systemd, connection = connection)) {
            shelf = LauncherUi(linux = true, firstFailure = "NOT_READY", message = message ?: "${connection?.name ?: "Ubuntu"} に接続できません")
            return
        }
        if (stopping || this.capture != capture || this.connection?.id != connection?.id) return
        browsing = true
        if (systemdPolicy != null) return
        if (shownCatalog == null) shelf = LauncherUi(linux = true, busy = true, message = "$hostLabel に接続中")
        else if (!wasRunning && request == null && !launchSent) {
            snapshot?.optJSONObject("transport")?.optString("session")?.let {
                pending = true
                shelf = shelf.copy(menuRefreshing = true)
                deadline = SystemClock.elapsedRealtime() + 30000
                command("linux_desktop_v3_inspect", JSONObject().put("session", it))
            }
        }
    }

    fun selectApp(expected: LauncherUi, id: String, policy: GuiSessionPolicy) {
        if (!browsing || stopping || launchSent || request != null ||
            !shelf.connected || shelf.menuRefreshing || shelf.menuRefreshFailed) return
        if (systemdPolicy != null) {
            if (!expected.systemd || expected.runtime != handle || expected.session != shelf.session ||
                expected.capture != capture || expected.revision != shelf.revision ||
                shelf.entries.none { it.id == id && it.available }) return
            systemdPolicy = policy
        } else if (shownCatalog?.accepts(handle, expected.session, expected.capture, expected.revision, id) != true) return
        occupiesApp = true
        val source = connection?.source ?: LauncherSource.UBUNTU
        val entry = expected.entries.first { it.id == id }
        attempt = failures.begin(launcherAppKey(source, expected, entry), entry.label)
        selection = id
        pending = true
        deadline = SystemClock.elapsedRealtime() + 30000
        if (systemdPolicy == null) launch(handle, expected.session)
        shelf = shelf.copy(busy = true, message = "起動中")
    }

    fun begin(
        primary: Long, profile: ConnectionProfileV2.Value, capture: String, app: String?,
        scene: Long, xr: String, visible: Boolean, launched: ((Long, String, String) -> Unit)? = null,
        forBrowsing: Boolean = false, appKey: String? = null, systemd: GuiSessionPolicy? = null,
        connection: LauncherConnection.Linux? = null,
    ): Boolean {
        if (handle != 0L) return false
        val created = if (connection == null) NativeBridge.nativeCreateCompanion(primary, slot)
        else NativeBridge.nativeCreateLinuxHost(primary, slot,
            ConnectionProfileV2Codec.encode(profile).decodeToString(), connection.systemdBinding())
        if (created <= 0L) {
            message = if (created == -NativeBridge.BUSY.toLong()) "追加アプリの描画処理がまだ回収中です。"
                else "追加アプリのウィンドウの準備に失敗しました。接続と回収の状態を確認してください。"
            return false
        }
        handle = created
        this.connection = connection
        if (forBrowsing) shelf = LauncherUi(linux = true, busy = true, message = "$hostLabel に接続中")
        occupiesApp = !forBrowsing
        this.profile = profile
        this.capture = capture
        systemdPolicy = systemd
        selection = app
        attempt = appKey?.let { failures.begin(it, app) }
        onLaunch = launched
        pending = true
        lastRejection = null
        deadline = SystemClock.elapsedRealtime() + 30_000
        message = if (app == null) "追加アプリの回収を確認中" else "追加アプリを準備中"
        if (scene > 0) sceneCommand("scene_ready", "scene", scene.toString())
        sceneCommand("set_xr_state", "state", xr, scene)
        sceneCommand("set_activity_state", "visible", visible, scene)
        return true
    }

    fun sceneCommand(type: String, key: String, value: Any, scene: Long = 0L) {
        if (handle <= 0L) return
        val command = JSONObject().put(key, value)
        if (scene > 0) command.put("expected_scene", scene.toString())
        send(type, command, nextRequest())
    }

    fun stop() {
        if (handle == 0L) return
        selection = null
        onLaunch = null
        attempt?.let(failures::finish)
        attempt = null
        observation = null
        stopping = true
        browsing = false
    }

    fun retryRecovery() {
        recoveryRetry.reset()
        deadline = SystemClock.elapsedRealtime() + 30_000
    }

    private fun send(type: String, args: JSONObject = JSONObject(), id: String = nextRequest()): Boolean =
        NativeBridge.nativeCommand(handle, args.put("schema", 1).put("type", type).put("request_id", id).toString()) ==
            NativeBridge.ACCEPTED

    fun diagnostics(): JSONObject = JSONObject()
        .put("running", wasRunning && !stopping)
        .put("pending", pending)
        .put("transport", snapshot?.optJSONObject("transport")?.optString("state"))
        .put("request", request?.type)
        .put("last_rejection", lastRejection)

    fun tick() {
        val current = handle
        if (current == 0L) return
        val envelope = JSONObject(NativeBridge.nativePoll(current, 64))
        val events = envelope.optJSONArray("events")
        if (events != null) for (index in 0 until events.length()) {
            val event = events.getJSONObject(index)
            val id = event.optString("request_id")
            if (event.optString("type") == "command_complete") {
                val code = event.getString("code")
                NativeSessionHost.completeWindowPose(current, id, code)
                NativeSessionHost.completeImeCommand(current, id, code)
            }
            when (event.optString("type")) {
                "credential_required" -> credentials?.let {
                    val supplied = provide(current, it, event)
                    credentials?.close()
                    credentials = null
                    if (!supplied) fail("追加アプリの SSH 認証要求と保存済みの鍵を照合できませんでした。")
                }
                "command_complete" -> request?.takeIf { id == it.id }?.let { queued ->
                    request = null
                    val code = event.getString("code")
                    if (code != "ACCEPTED" && !stopping &&
                        snapshot?.optJSONObject("transport")?.optBoolean("desktop_pending") != true) {
                        lastRejection = "${queued.type}:$code"
                        fail(when (queued.type) {
                            "connect" -> "追加アプリの SSH 接続を開始できませんでした。"
                            "linux_desktop_v3_inspect" -> "追加アプリ一覧の取得を開始できませんでした。"
                            "linux_desktop_v3_launch", UbuntuSystemdLauncher.Launch -> "追加アプリの起動を受け付けられませんでした。"
                            else -> "追加アプリの回収を確認できませんでした。"
                        }, catalogFailed = queued.type == "linux_desktop_v3_inspect")
                    }
                }
            }
        }
        val state = JSONObject(NativeBridge.nativeUiSnapshot(current, false))
        val runtime = state.optJSONObject("runtime") ?: return
        NativeSessionHost.observePoolFault(current, runtime)
        snapshot = runtime
        if (retired) {
            if (NativeBridge.nativeDestroy(current) == NativeBridge.ACCEPTED) {
                NativeSessionHost.clearImeForRetiredRuntime(current)
                shownCatalog = null
                shelf = LauncherUi(linux = true, menuRefreshFailed = shelf.menuRefreshFailed,
                    firstFailure = shelf.firstFailure, message = message ?: "$hostLabel は未接続です")
                connection = null
                handle = 0
                occupiesApp = false
                snapshot = null
                credentials?.close()
                credentials = null
                profile = null
                selection = null
                systemdPolicy = null
                onLaunch = null
                capture = ""
                request = null
                connectRequest = null
                initialConnectSent = false
                inspectSent = false
                retired = false
                wasRunning = false
                stopping = false
                launchSent = false
                recoveryRetry.reset()
                pending = false
            }
            return
        }
        if (runtime.optString("state") == "Failed") {
            // A failed runtime waits for an explicit stop before draining its local window resources.
            if (!stopping) fail("追加アプリの表示処理が停止しました。終了を確認して起動枠を回収します。")
            retired = NativeBridge.nativeRequestStop(current) == NativeBridge.ACCEPTED
            return
        }
        val transport = runtime.getJSONObject("transport")
        val session = transport.optString("session")
        val status = LinuxDesktopV3Status.observe(current, session, runtime)
        val systemd = systemdPolicy?.let { UbuntuSystemdLauncher.report(runtime) }
        val running = if (systemdPolicy != null) systemd?.optString("phase") == "running" else status.ready
        observation?.let {
            if (it.read(current, runtime, failures)) {
                it.finish(failures)
                attempt = null
                observation = null
            }
        }
        if (running && !stopping) {
            if (!wasRunning) {
                message = null
                attempt?.let { failures.running(it); failures.record(it, null) }
            }
            if (browsing && !wasRunning) shelf = shelf.copy(busy = false, running = true, message = "起動しました")
            wasRunning = true
            pending = false
        }
        if (pending && SystemClock.elapsedRealtime() >= deadline) {
            request = null
            fail("追加アプリの起動を期限内に確認できませんでした。")
        }
        if (request != null || runtime.optString("state") == "Starting") return
        val phase = transport.optString("state")
        val reclamation = runtime.optJSONObject("reclamation")
        val owned = transport.optInt("owned_connections")
        val cleanup = transport.optBoolean("desktop_pending")
        if (systemdPolicy == null && cleanup && phase == "CleanupPending") {
            if (pending && !stopping) {
                val failure = LinuxDesktopV3Messages.reason(status.firstFailure)
                    ?: LinuxDesktopMessages.error(transport.optString("error"))
                if (failure != null) fail(failure)
            }
            stop()
            val now = SystemClock.elapsedRealtime()
            when {
                reclamation?.optBoolean("recovery_command_allowed") == true && recoveryRetry.admit(false, now) -> {
                    command("linux_desktop_v3_recover", JSONObject().put("session", session))
                }
                reclamation?.optBoolean("recovery_connect_allowed") == true && recoveryRetry.admit(true, now) -> connect()
                transport.optBoolean("desktop_reboot_needed") -> {
                    pending = false
                    message = "追加アプリの回収は Quest の再起動後に続きます。"
                }
            }
            return
        }
        if (launchSent && !running && (owned == 0 ||
            transport.optJSONObject("desktop_v3_transport")?.optBoolean("terminal_observed") == true)) {
            if (owned == 0 && transport.optString("state") in setOf("Failed", "Disconnected")) {
                attempt?.let(failures::unconfirmed)
                attempt = null
                observation = null
            }
            stop()
        }
        if (stopping || !browsing && selection == null && !launchSent) {
            if (stopping && owned == 1) {
                if (session.toLongOrNull() != null) command("disconnect", JSONObject().put("session", session))
                else connectRequest?.let { command("cancel_connect", JSONObject().put("connect_request", it)) }
            } else if (owned == 0 && (phase in setOf("Idle", "Disconnected", "Failed") ||
                (systemdPolicy != null && phase == "CleanupPending"))) {
                retired = NativeBridge.nativeRequestStop(current) == NativeBridge.ACCEPTED
            }
            return
        }
        if (launchSent) return
        val policy = systemdPolicy
        if (policy != null && phase == "DesktopReady") {
            if (systemd?.optString("phase") != "available") return
            val available = UbuntuSystemdLauncher.readCatalog(handle, session, systemd.optBoolean("chrome_available"))
            if (available == null) {
                fail("$hostLabel の SSH 接続は成功しましたが、アプリ一覧を取得できませんでした。", catalogFailed = true)
                return
            }
            val app = selection
            if (app == null && browsing) {
                shelf = LauncherUi(runtime = current, session = session, capture = capture, linux = true, systemd = true,
                    revision = UbuntuSystemdLauncher.Revision, entries = available, total = available.size,
                    connected = true, canStop = true, catalogComplete = true, message = "$hostLabel のアプリ一覧を取得しました")
                pending = false
            } else if (app != null && available.any { it.id == app && it.available }) {
                val id = nextRequest()
                if (send(UbuntuSystemdLauncher.Launch, UbuntuSystemdLauncher.launchArgs(session, app, policy), id)) {
                    launchSent = true
                    selection = null
                    request = Request(id, UbuntuSystemdLauncher.Launch)
                    onLaunch?.invoke(current, session, id)
                    onLaunch = null
                }
            } else fail("追加アプリの接続で対象アプリの起動条件を確認できませんでした。")
            return
        }
        when (phase) {
            "Idle", "Disconnected", "Failed" -> {
                if (initialConnectSent) fail(LinuxDesktopMessages.error(transport.optString("error"), hostLabel)
                    ?: "追加アプリの接続が終了しました。", code = transport.opt("error") as? String)
                else initialConnectSent = connect()
            }
            "ProbeReady" -> if (!inspectSent) {
                // ProbeReady persists while SSH discovery and the helper's inspection run.
                command("linux_desktop_v3_inspect", JSONObject().put("session", session))
                inspectSent = request != null
            }
            "DesktopReady" -> if (browsing && selection == null) {
                if (shownCatalog == null || pending) {
                    val value = readCatalog(current, session)
                    if (value == null) {
                        shelf = shelf.copy(connected = true, catalogComplete = false, menuRefreshFailed = true)
                        return
                    }
                    shownCatalog = value
                    pending = false
                    shelf = LauncherUi(runtime = current, session = session, capture = capture, linux = true, v3 = true,
                        revision = value.revision, entries = value.entries, total = value.entries.size, connected = true,
                        canStop = true, catalogComplete = value.installedAvailable, message = "$hostLabel のアプリ一覧を取得しました")
                }
            } else launch(current, session)
        }
    }

    private fun connect(): Boolean {
        val target = profile ?: return false
        val id = nextRequest()
        if (!send("connect", JSONObject().put("profile_id", LinuxConnectionProfile.ID), id)) return false
        credentials?.close()
        credentials = LinuxCredentialCapture(handle, id, target)
        connectRequest = id
        request = Request(id, "connect")
        return true
    }

    private fun command(type: String, args: JSONObject) {
        val id = nextRequest()
        if (send(type, args, id)) request = Request(id, type)
    }

    private fun readCatalog(runtime: Long, session: String): LinuxDesktopV3Catalog? {
        return runCatching {
            val envelope = LinuxStorageJson.parse(NativeBridge.nativeCatalogUi(runtime).toByteArray(), 528 * 1024) as Map<*, *>
            val catalog = envelope["catalog"] as Map<*, *>
            if (catalog["pending"] != false || catalog["session"] != session) return null
            val fixed = catalog["desktop_v3"] ?: return null
            LinuxDesktopV3Catalog.decode(runtime, session, capture, LinuxStorageJson.canonical(fixed),
                catalog["desktop_v3_installed"] as List<*>?, catalog["desktop_v3_editor_available"] == true)
        }.getOrElse { fail(catalogFailed = true); null }
    }

    private fun launch(runtime: Long, session: String) {
        val app = selection ?: return
        val value = readCatalog(runtime, session) ?: return
        if (!value.accepts(runtime, session, capture, value.revision, app)) {
            fail("追加アプリの接続で対象アプリの起動条件を確認できませんでした。")
            return
        }
        val id = nextRequest()
        if (send("linux_desktop_v3_launch", JSONObject().put("session", session).put("selection", value.selection(app)), id)) {
            observation = attempt?.let { LinuxAppObservation(session, id, it) }
            launchSent = true
            selection = null
            request = Request(id, "linux_desktop_v3_launch")
            onLaunch?.invoke(runtime, session, id)
            onLaunch = null
        }
    }

    private fun fail(reason: String = "追加アプリの起動または回収を確認できません。",
                     catalogFailed: Boolean = shelf.menuRefreshing || shelf.menuRefreshFailed, code: String? = null) {
        if (!stopping) message = reason
        if (pending && !wasRunning && !stopping && snapshot?.optJSONObject("transport")?.optBoolean("desktop_pending") != true)
            attempt?.let { failures.record(it, AppFailure(reason, "$hostLabel · 追加アプリの起動要求")) }
        if (browsing) shelf = shelf.copy(busy = false, connected = false, firstFailure = code ?: "NOT_READY", message = reason,
            menuRefreshing = false, menuRefreshFailed = catalogFailed)
        pending = false
        stop()
    }
}
