package io.github.tinmachine.eidolon

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Worker-owned session. Browsing only opens an authenticated catalogue channel. */
internal class TermuxShelfSession(
    val slot: Int,
    private val nextId: () -> String,
    private val publish: (LauncherUi) -> Unit,
    private val dispatch: (() -> Unit) -> Unit,
) {
    @Volatile var handle = 0L
        private set
    var borrowed = false
        private set
    @Volatile var snapshot: JSONObject? = null
        private set
    private var view = LauncherUi()
    private var wantMenu = false
    private var connectSent: String? = null
    private var request: String? = null
    private var launchRequest: String? = null
    private var attempt: LauncherFailures.Attempt? = null
    private var observation: TermuxAppObservation? = null
    private val failures get() = NativeSessionHost.appFailures
    private fun endObservation(disconnected: Boolean = false) {
        attempt?.let { if (disconnected) failures.unconfirmed(it) else failures.finish(it) }
        attempt = null
        observation = null
    }
    private var deadline = 0L
    var stopping = false
        private set
    private var retiring = false
    private var helper: String? = null
    private var helperAttempted = false
    private var reconnectAfter = 0L
    private var helperFailure: String? = null
    private var path = ""
    private var spatialCheckedAt = 0L
    private var spatialAckedBatch = ""

    private fun update(value: LauncherUi) {
        if (view != value) { view = value; publish(value) }
    }
    private data class QueuedApp(val id: String, val revision: String, val background: FootBackground?, val tryAnotherWorkspace: () -> Unit)

    private var queuedApp: QueuedApp? = null
    private var retryAfterRetirement: (() -> Unit)? = null
    private var comparison: TermuxAppObservation? = null
    var comparisonWindows: Set<String>? = null
        private set
    private var comparisonDeadline = 0L
    private var initialTerminal = false
    private var initialBackground: FootBackground? = null

    // An additional footclient has its own receipt. Keep observing the first app on this runtime.
    fun openComparison(expected: LauncherUi, id: String, background: FootBackground?): Boolean {
        if (!accepts(expected, id) || !presentedApp || !initialTerminal || id != "terminal" ||
            background == null && initialBackground == null || comparison != null) return false
        val app = snapshot?.optJSONObject("app") ?: return false
        val windows = app.optJSONArray("windows") ?: return false
        if (app.optString("state") != "running" || windows.length() != 1) return false
        val target = JSONObject().put("kind", "registered").put("revision", expected.revision).put("id", id)
        background?.let { target.put("foot_background", it.wire) }
        val request = send("launch_terminal", JSONObject().put("session", expected.session).put("target", target))
        if (request == null) {
            update(view.copy(message = "比較用ターミナルを起動できませんでした"))
        } else {
            comparison = TermuxAppObservation(expected.session, app.getString("nonce"), request)
            comparisonWindows = setOf(windows.getJSONObject(0).getString("window"))
            comparisonDeadline = SystemClock.elapsedRealtime() + 45_000
            update(view.copy(message = "比較用ターミナルを起動中", busy = true))
        }
        return true
    }

    private fun observeComparison(state: JSONObject, session: String) {
        val pending = comparison ?: return
        val message = when (val result = pending.read(state)) {
            AppObservation.Displayed -> "比較用ターミナルを開きました"
            is AppObservation.Failed -> result.reason
            AppObservation.Completed, AppObservation.Cancelled -> "比較用ターミナルは終了しました"
            null -> if (session == pending.session && SystemClock.elapsedRealtime() < comparisonDeadline &&
                state.optJSONObject("transport")?.optString("state") == "Ready") return
                else "比較用ターミナルの起動を確認できませんでした"
        }
        comparison = null
        comparisonWindows = null
        update(view.copy(message = message, busy = false))
    }

    private var presentedApp = false
    private var stoppingApp = false
    val occupiesApp get() = handle != 0L && (slot > 0 || stoppingApp || presentedApp || launchRequest != null ||
        LauncherCapacity.appOccupiesRuntime(snapshot) || LauncherCapacity.recoveryPending(snapshot))
    val recovering get() = handle != 0L && !borrowed && (stoppingApp || LauncherCapacity.recoveryPending(snapshot))
    val canOpenForIme get() = !stopping && !retiring && !recovering && helper == null &&
        !wantMenu && request == null && launchRequest == null
    fun accepts(expected: LauncherUi, id: String) = !stopping && !retiring &&
        expected.runtime == handle && expected.session == view.session &&
        expected.revision == view.revision && view.connected && !view.busy && !view.menuRefreshFailed && view.entries.any { it.id == id && it.available }
    fun openApp(
        primary: Long, expected: LauncherUi, id: String, scene: Long, xr: String, visible: Boolean, background: FootBackground? = null,
        tryAnotherWorkspace: () -> Unit,
    ) {
        if (handle != 0L) return
        open(primary, false, expected.path, scene, xr, visible)
        if (handle != 0L) {
            queuedApp = QueuedApp(id, expected.revision, background, tryAnotherWorkspace)
            val entry = expected.entries.first { it.id == id }
            attempt = failures.begin(launcherAppKey(LauncherSource.TERMUX, expected, entry), entry.label)
        }
    }

    fun unavailable(reason: String) = update(LauncherUi(message = reason, firstFailure = "TERMUX_UNAVAILABLE"))
    private fun fail(reason: String, log: String = "Termux · 起動要求の完了を確認できませんでした", code: String = "TERMUX_UNAVAILABLE") {
        attempt?.takeIf { !presentedApp }?.let { failures.record(it, AppFailure(reason, log)) }
        endObservation()
        queuedApp = null
        if (slot > 0) stop()
        wantMenu = false
        request = null
        launchRequest = null
        update(view.copy(busy = false, menuRefreshFailed = true, message = reason, firstFailure = code))
    }
    fun open(primary: Long, usePrimary: Boolean, settingsPath: String, scene: Long, xr: String, visible: Boolean) {
        if (stopping || helper != null) return
        if (handle == 0L) {
            val newHandle = if (usePrimary) primary else NativeBridge.nativeCreateTermux(primary, slot)
            if (newHandle <= 0L) { unavailable("Termux のペアリング設定を確認してください"); return }
            borrowed = usePrimary
            handle = newHandle
            if (!borrowed) {
                if (scene > 0) sceneCommand("scene_ready", "scene", scene.toString())
                sceneCommand("set_xr_state", "state", xr, scene)
                sceneCommand("set_activity_state", "visible", visible, scene)
            }
        }
        if (request != null || wantMenu || launchRequest != null) return
        if (!view.connected) connectSent = null
        path = settingsPath
        wantMenu = true
        helperAttempted = false
        reconnectAfter = 0L
        helperFailure = null
        deadline = SystemClock.elapsedRealtime() + 25000
        update(view.copy(runtime = handle, busy = true, firstFailure = null, menuRefreshFailed = false, message = "Termux に接続中"))
    }
    private fun send(type: String, fields: JSONObject = JSONObject()): String? {
        val id = nextId()
        val cmd = fields.put("type", type).put("schema", 1).put("request_id", id)
        return id.takeIf { NativeBridge.nativeCommand(handle, cmd.toString()) == NativeBridge.ACCEPTED }
    }
    fun sceneCommand(type: String, key: String, value: Any, scene: Long = 0) {
        if (handle <= 0 || borrowed || retiring) return
        val args = JSONObject().put(key, value)
        if (scene > 0) args.put("expected_scene", scene.toString())
        send(type, args)
    }
    fun launch(expected: LauncherUi, id: String, background: FootBackground? = null) {
        val state = snapshot ?: return
        if (state.optJSONObject("transport")?.optString("state") != "Ready" ||
            expected.runtime != handle || expected.session != view.session || expected.revision != view.revision ||
            view.entries.none { it.id == id && it.available } || view.busy || !view.connected || view.menuRefreshFailed) return
        val app = state.optJSONObject("app")
        val running = app?.optString("state") == "running"
        val entry = expected.entries.first { it.id == id }
        val args = JSONObject().put("session", view.session)
        val target = JSONObject().put("revision", view.revision).put("id", id)
        background?.let { target.put("foot_background", it.wire) }
        if (!running) { initialTerminal = id == "terminal"; initialBackground = background }
        val type = if (running) {
            args.put("target", target.put("kind", "registered"))
            "launch_terminal"
        } else {
            entry.waypipeCompression?.let { target.put("waypipe_compression", it) }
            args.put("nonce", UUID.randomUUID().toString().replace("-", "").take(16)).put("mode", "foot")
                .put("selection", target.put("path", path).put("builtin", view.builtin))
                .put(GuiSessionPolicy.WireField, NativeSessionHost.guiSessionPolicy.seconds)
            "start_app"
        }
        if (attempt == null) attempt = failures.begin(launcherAppKey(LauncherSource.TERMUX, expected, entry), entry.label)
        launchRequest = send(type, args)
        if (launchRequest == null) { fail("Termux で起動を受け付けられませんでした"); return }
        val nonce = if (running) app.getString("nonce") else args.getString("nonce")
        observation = TermuxAppObservation(view.session, nonce, launchRequest.takeIf { running })
        deadline = SystemClock.elapsedRealtime() + 45000
        update(view.copy(message = "起動中", busy = true))
    }
    fun stop() {
        if (handle == 0L) return
        queuedApp = null
        retryAfterRetirement = null
        helper?.let(TermuxStarter::cancel)
        helper = null
        endObservation()
        stoppingApp = occupiesApp
        stopping = true
        wantMenu = false
        request = null
        launchRequest = null
    }
    fun commandComplete(id: String, code: String) {
        if (code != "ACCEPTED" && id in listOf(request, launchRequest, connectSent)) {
            if (id == connectSent) connectSent = null
            fail("Termux が要求を受け付けられませんでした（$code）")
        }
    }
    fun tick(context: Context, credentials: CredentialStore?, primarySnapshot: JSONObject? = null) {
        val owner = handle
        if (owner == 0L) return
        if (!borrowed) {
            val events = JSONObject(NativeBridge.nativePoll(owner, 64)).optJSONArray("events")
            if (events != null) for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                val id = event.optString("request_id")
                if (event.optString("type") == "command_complete") {
                    val code = event.getString("code")
                    NativeSessionHost.completeWindowPose(owner, id, code)
                    NativeSessionHost.completeImeCommand(owner, id, code)
                }
                when (event.optString("type")) {
                    "credential_required" -> if (id == connectSent && event.optString("profile_id") == "termux-local")
                        credentials?.provide(owner, event.getString("session").toLong(), id.toLong())
                    "command_complete" -> commandComplete(id, event.optString("code"))
                }
            }
        }
        val state = primarySnapshot ?: JSONObject(NativeBridge.nativeUiSnapshot(owner, false)).optJSONObject("runtime") ?: return
        NativeSessionHost.observePoolFault(owner, state)
        snapshot = state
        if (retiring) {
            if (NativeBridge.nativeDestroy(owner) == NativeBridge.ACCEPTED) {
                val retry = retryAfterRetirement
                clear()
                NativeSessionHost.clearImeForRetiredRuntime(owner)
                retry?.invoke()
            }
            return
        }
        val tx = state.getJSONObject("transport")
        val phase = tx.optString("state")
        val session = tx.optString("session")
        val running = state.optJSONObject("app")?.optString("state")
        if (!stopping) observeComparison(state, session)
        val active = attempt
        if (!stopping && active != null) {
            if (active.event == null) observation?.event(state)?.let { failures.bind(active, it) }
            when (val result = observation?.read(state)) {
                AppObservation.Displayed -> if (!presentedApp) {
                    launchRequest = null
                    presentedApp = true
                    failures.running(active)
                    failures.record(active, null)
                    val owner = tx.optJSONObject("app_forward")?.optJSONObject("remote")
                    val leaseMessage = if (owner?.opt("gui_lease_supported") == false)
                        "起動しました · この Termux では従来の無応答時間を使用します"
                    else "起動しました"
                    update(view.copy(busy = false, message = leaseMessage))
                }
                AppObservation.Completed, AppObservation.Cancelled, is AppObservation.Failed -> {
                    if (result == AppObservation.Completed) failures.record(active, null)
                    if (result is AppObservation.Failed) failures.record(active, AppFailure(result.reason, result.log, result.event))
                    endObservation()
                    launchRequest = null
                    presentedApp = false
                    update(view.copy(busy = false, message = "アプリが終了しました"))
                    if (slot > 0) stop()
                }
                null -> Unit
            }
        }
        if (presentedApp && (running in setOf(null, "stopped") || phase in setOf("Failed", "Disconnected"))) {
            presentedApp = false
            endObservation(disconnected = phase in setOf("Failed", "Disconnected"))
            if (slot > 0) stop()
        }
        if (stopping) {
            if (borrowed) { clear(); return }
            if (tx.optInt("owned_connections") == 0 && phase in setOf("Idle", "Failed", "Disconnected", "CleanupPending")) {
                retiring = NativeBridge.nativeRequestStop(owner) == NativeBridge.ACCEPTED
            } else if (phase !in setOf("Disconnecting", "Recovering")) {
                if (session.toLongOrNull() != null) send("disconnect", JSONObject().put("session", session))
                else connectSent?.let { send("cancel_connect", JSONObject().put("connect_request", it)) }
            }
            return
        }
        if (state.optString("state") == "Starting") return
        if ((wantMenu || request != null || launchRequest != null) && SystemClock.elapsedRealtime() >= deadline) {
            helper?.let(TermuxStarter::cancel); helper = null
            fail("Termux の応答がありません。接続とアプリの状態を確認してください")
        }
        val pending = phase == "CleanupPending"
        if (!tx.optBoolean("termux_shelf_readable")) {
            if (view.connected) update(view.copy(connected = false, session = "", canStop = false, message = "Termux は未接続です"))
            val reconnectPending = pending && tx.optInt("owned_connections") == 0 && !tx.optBoolean("desktop_pending")
            if (wantMenu && helper == null && (reconnectPending || phase in setOf("Idle", "Disconnected", "Failed"))) {
                if (connectSent == null) {
                    if (SystemClock.elapsedRealtime() < reconnectAfter) return
                    connectSent = send("connect", JSONObject().put("profile_id", "termux-local"))
                    if (connectSent == null) fail("Termux の SSH 接続を開始できません")
                } else if (phase == "Failed" && tx.optInt("owned_connections") == 0) {
                    if (tx.optString("error") == "SSH_CONNECTION_REFUSED" && !helperAttempted) {
                        helperAttempted = true
                        val token = UUID.randomUUID().toString()
                        helper = token
                        val failure = TermuxStarter.start(context, token) { error -> dispatch {
                            if (helper == token && owner == handle) {
                                helper = null; connectSent = null
                                // The supervisor may start sshd just after its helper returned.
                                // Verify the actual SSH connection once before reporting either result.
                                helperFailure = error
                                reconnectAfter = SystemClock.elapsedRealtime() + 1000
                            }
                        } }
                        if (failure != null) { helper = null; fail(failure) }
                    } else {
                        connectSent = null
                        val code = tx.optString("error")
                        val reason = LinuxDesktopMessages.error(code, "Termux") ?: "Termux の SSH 接続に失敗しました"
                        fail(listOfNotNull(helperFailure.takeIf { code == "SSH_CONNECTION_REFUSED" }, reason)
                            .joinToString("\n"), code = code)
                    }
                }
            }
            return
        }
        connectSent = null
        if (slot == 0) consumeSpatial(owner, session)
        val catalogMessage = if (pending) "Termux の一覧を取得しました。前回の終了記録を確認中です。新しいアプリは別の空き枠で開きます" else "Termux のアプリ一覧を取得しました"
        if (view.connected && view.catalogComplete && !view.busy && !view.menuRefreshFailed && view.message != catalogMessage && launchRequest == null && !presentedApp)
            update(view.copy(message = catalogMessage))
        if (wantMenu) {
            wantMenu = false
            val operation = JSONObject().put("kind", "shelf").put("path", path).put("diagnostics", slot == 0)
            val args = JSONObject().put("session", session).put("operation", operation)
            if (slot == 0) operation.put("known_icons", org.json.JSONArray(LauncherIconCache.knownTermuxIcons(context)))
            request = send("catalog", args)
            if (request == null) fail("Termux の一覧取得を開始できません")
        }
        if (request != null) {
            val reply = JSONObject(NativeBridge.nativeCatalogUi(owner)).optJSONObject("catalog")?.optJSONObject("termux_shelf")
            if (reply?.optString("request") == request) {
                request = null
                val data = reply?.optJSONObject("data")
                if (data == null) { fail("Termux のアプリ一覧を取得できません（${reply?.optString("error")}）"); return }
                val rows = data.getJSONArray("entries")
                val entries = List(rows.length()) {
                    val row = rows.getJSONObject(it)
                    LauncherEntry(row.getString("id"), row.getString("label"), row.getString("icon"), row.getBoolean("available"),
                        row.optString("error").takeUnless { row.isNull("error") }, row.opt("desktop_id") as? String,
                        waypipeCompression = (row.opt("waypipe_compression") as? String)?.takeIf { it in setOf("none", "lz4", "zstd") },
                        iconHash = row.opt("icon_hash") as? String, iconPng = row.opt("icon_png") as? String)
                }
                update(LauncherUi(runtime = owner, session = session, path = path, connected = true, canStop = true,
                    entries = entries, total = entries.size, revision = data.getString("revision"), builtin = data.getBoolean("builtin"),
                    catalogComplete = true, message = catalogMessage))
                if (slot == 0) data.optJSONArray("crashes")?.let { crashes ->
                    for (i in 0 until crashes.length()) {
                        val row = crashes.optJSONObject(i) ?: continue
                        val entry = entries.singleOrNull { it.id == row.optString("id") && it.desktopId == null } ?: continue
                        failures.importCrash(launcherAppKey(LauncherSource.TERMUX, view, entry), row)
                    }
                }
            }
        }
        queuedApp?.takeIf { view.connected && !view.busy && !wantMenu && request == null }?.let { (id, revision, background, retry) ->
            queuedApp = null
            if (pending) {
                // Keep the old journal. Retry only after this runtime releases its capacity.
                stop()
                retryAfterRetirement = retry
            } else if (revision != view.revision || !accepts(view, id)) fail("Termux の一覧が変わりました。更新してください")
            else launch(view, id, background)
        }
        if (launchRequest != null) {
            val app = state.optJSONObject("app")
            if (app != null && app.opt("nonce") == observation?.nonce && !app.isNull("error"))
                fail(if (app.optString("error") == "FOOT_PRESET_UNSUPPORTED") LauncherMessages.error("FOOT_PRESET_UNSUPPORTED") else "Termux がアプリの起動を完了できませんでした", "Termux · app.error")
        }
    }
    /**
     * 空間CLI（#201）: catalog_uiの依頼バッチをSpatialObjectsへ渡し、
     * 受け取ったIDをspatial_ackで返す。Rust側はack後にspoolを消す。
     * 追加枠（slot>0）のruntimeも同じspoolを取得しうるため、消費はslot 0だけ。
     */
    private fun consumeSpatial(owner: Long, session: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - spatialCheckedAt < 2000) return
        spatialCheckedAt = now
        val batch = JSONObject(NativeBridge.nativeCatalogUi(owner))
            .optJSONObject("catalog")?.optJSONObject("termux_spatial") ?: return
        val batchId = batch.optLong("batch", -1L)
        if (batchId <= 0L) return
        val key = "$session:$batchId"
        if (key == spatialAckedBatch) return
        val requests = batch.optJSONArray("requests") ?: return
        val ackIds = SpatialObjects.offerBatch(requests)
        if (ackIds.isEmpty()) {
            // ackできるIDがないバッチは再offerしても変わらない。
            spatialAckedBatch = key
            return
        }
        val args = JSONObject().put("session", session).put("batch", batchId)
            .put("ids", JSONArray(ackIds))
        if (send("spatial_ack", args) != null) spatialAckedBatch = key
    }

    fun diagnostics(): JSONObject = JSONObject().apply {
        val state = snapshot ?: return@apply
        val tx = state.optJSONObject("transport")
        val lease = tx?.optJSONObject("app_forward")?.optJSONObject("remote")
        put("transport", tx?.optString("state"))
        put("gui_grace_seconds", lease?.optInt("gui_grace_seconds")?.takeIf { it > 0 })
        put("pending_launches", tx?.optJSONArray("pending_cleanup")?.length() ?: 0)
        put("catalog_readable", tx?.optBoolean("termux_shelf_readable") == true)
        put("catalog_entries", view.entries.size)
        put("scene", state.optLong("scene"))
        put("xr", state.optString("xr_state"))
        put("app_windows", state.optJSONObject("app")?.optJSONArray("windows")?.length() ?: 0)
        val render = state.optJSONObject("render")
        put("render_mode", render?.optString("mode"))
        val targets = render?.optJSONArray("targets")
        put("terminal_backdrops", org.json.JSONArray().apply {
            for (i in 0 until (targets?.length() ?: 0)) {
                val row = targets!!.getJSONObject(i)
                val key = row.getJSONObject("key")
                if (row.optString("role") == "windows") put(JSONObject()
                    .put("window", key.getString("window")).put("generation", key.getString("generation"))
                    .put("content_frame", row.opt("content_frame")).put("preset", row.opt("foot_background"))
                    .put("preserve_client_alpha", row.optBoolean("preserve_client_alpha")))
            }
        })
        put("panels", state.optJSONArray("panels")?.length() ?: 0)
        put("sdk_bindings", state.optInt("app_sdk_bindings"))
    }

    private fun clear() {
        endObservation()
        retryAfterRetirement = null
        comparison = null; comparisonWindows = null; initialTerminal = false; initialBackground = null
        queuedApp = null; presentedApp = false; launchRequest = null; wantMenu = false; request = null
        handle = 0; stoppingApp = false; borrowed = false; snapshot = null; retiring = false; stopping = false
        connectSent = null; spatialCheckedAt = 0L; spatialAckedBatch = ""
        update(LauncherUi(message = "Termux は未接続です"))
    }
}
