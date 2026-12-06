package io.github.tinmachine.eidolon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import com.meta.spatial.core.Vector3
import org.json.JSONArray
import org.json.JSONObject

/** ADB requests to the running debug app. Only the named operation and its nonce are returned. */
class EidolonCtlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG || !isOrderedBroadcast || intent.component?.packageName != context.packageName ||
            intent.component?.className != javaClass.name) return
        val nonce = intent.getStringExtra("nonce")?.takeIf { it.matches(Regex("[0-9a-f]{32}")) } ?: return
        val response = JSONObject().put("schema", 1).put("nonce", nonce)
        val outcome = runCatching {
            when (intent.action) {
                "${context.packageName}.CTL_WINDOW_LIST" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    val windows = listWindows() ?: return@runCatching "runtime_unavailable"
                    response.put("windows", windows)
                    WindowGroupsCase.cliVisibilityObserved(windows)
                    "ok"
                }
                "${context.packageName}.CTL_WINDOW_RESIZE" -> {
                    if (!BuildHooks.imeProductProbeAllowed()) return@runCatching "busy"
                    response.put("resize", resize(intent))
                    "ok"
                }
                "${context.packageName}.CTL_WINDOW_SHOW" -> {
                    if (intent.extras?.keySet() != setOf("nonce", "window", "generation")) return
                    response.put("show", show(intent))
                    "ok"
                }
                "${context.packageName}.CTL_INPUT_PRESS_A" -> {
                    if (intent.extras?.keySet() != setOf("nonce", "window", "generation")) return
                    val key = target(intent) ?: return@runCatching "invalid"
                    response.put("input", input(nonce, key))
                    "ok"
                }
                "${context.packageName}.CTL_INPUT_CHORD_A_B" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    response.put("input", input(nonce, null))
                    "ok"
                }
                "${context.packageName}.CTL_INPUT_STATUS" -> {
                    if (intent.extras?.keySet() != setOf("nonce", "request")) return
                    val request = intent.getStringExtra("request")?.takeIf { it.matches(Regex("[0-9a-f]{32}")) }
                        ?: return@runCatching "invalid"
                    response.put("input", inputResults[request] ?: "stale")
                    "ok"
                }
                "${context.packageName}.CTL_LINUX_PUBLIC_KEY" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    val key = NativeSessionHost.linuxLauncherPublicKey.ifBlank { return@runCatching "not_ready" }
                    response.put("public_key", key)
                    "ok"
                }
                "${context.packageName}.CTL_LINUX_ENROLL" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    val input = java.io.File(context.noBackupFilesDir, "linux-enroll-debug.json")
                    val bytes = input.inputStream().use { it.readNBytes(8193) }
                    if (bytes.size > 8192) return@runCatching "invalid"
                    val data = JSONObject(bytes.decodeToString())
                    if (data.keys().asSequence().toSet() != setOf("name", "host", "port", "username", "host_key",
                            "waypipe_path", "waypipe_sha256", "host_key_confirmed") ||
                        !data.getBoolean("host_key_confirmed")) return@runCatching "invalid"
                    NativeSessionHost.saveLinuxLauncherConnection(
                        LinuxConnectionDraft(data.getString("name"), data.getString("host"), data.getString("port"),
                            data.getString("username"), data.getString("host_key")),
                        data.getString("waypipe_path"), data.getString("waypipe_sha256"), confirmed = true,
                    )
                    "ok"
                }
                "${context.packageName}.CTL_LINUX_HOSTS" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    val sources = NativeSessionHost.launcherSources().filter { it.linux }
                    response.put("hosts", JSONArray(sources.map { source ->
                        val shelf = NativeSessionHost.shelfState(source)
                        JSONObject().put("id", source.profile).put("name", hostName(source)).put("runtime", shelf.runtime)
                            .put("connected", shelf.connected).put("busy", shelf.busy).put("message", shelf.message)
                            .put("apps", JSONArray(shelf.entries.map { app ->
                                JSONObject().put("desktop", app.desktopId).put("label", app.label)
                                    .put("available", app.available)
                            }))
                    }))
                    "ok"
                }
                "${context.packageName}.CTL_LINUX_CONNECT", "${context.packageName}.CTL_LINUX_DISCONNECT",
                "${context.packageName}.CTL_LINUX_LAUNCH" -> {
                    val launch = intent.action?.endsWith("_LAUNCH") == true
                    val fields = if (launch) setOf("nonce", "host", "desktop") else setOf("nonce", "host")
                    if (intent.extras?.keySet() != fields) return
                    val source = NativeSessionHost.launcherSources()
                        .singleOrNull { it.linux && it.profile == intent.getStringExtra("host") } ?: return@runCatching "not_found"
                    if (launch) {
                        val shelf = NativeSessionHost.shelfState(source)
                        val app = shelf.entries.singleOrNull { it.desktopId == intent.getStringExtra("desktop") && it.available }
                            ?: return@runCatching "not_found"
                        if (NativeSessionHost.openLauncherApp(LauncherTarget.from(source, shelf, app)) != null)
                            return@runCatching "unavailable"
                    } else if (intent.action?.endsWith("_DISCONNECT") == true) {
                        NativeSessionHost.stopShelfHost(source)
                    } else NativeSessionHost.refreshShelfHost(source)
                    "ok"
                }
                "${context.packageName}.CTL_SETTINGS_OPEN" -> {
                    if (intent.extras?.keySet() != setOf("nonce", "route")) return
                    val shelf = NativeSessionHost.shelfState(LauncherSource.EIDOLON)
                    val entry = shelf.entries.singleOrNull { it.id == intent.getStringExtra("route") }
                        ?: return@runCatching "not_found"
                    if (NativeSessionHost.openLauncherApp(LauncherTarget.from(LauncherSource.EIDOLON, shelf, entry)) != null)
                        return@runCatching "unavailable"
                    "ok"
                }
                "${context.packageName}.CTL_SETTINGS_STATE" -> {
                    if (intent.extras?.keySet() != setOf("nonce")) return
                    response.put("route", NativeSessionHost.shownSettings.value?.id)
                        .put("hand_tap_shown", NativeSessionHost.handTapSettingsShown.value)
                    "ok"
                }
                else -> return
            }
        }.getOrDefault("invalid")
        response.put("status", outcome)
        resultCode = if (outcome == "ok") 0 else 1
        resultData = Base64.encodeToString(
            response.toString().toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
    }

    private fun resize(intent: Intent): String {
        val view = adapter ?: return "runtime_unavailable"
        val action = intent.getStringExtra("operation") ?: return "invalid"
        val expectsRay = action in setOf("press", "move")
        val keys = setOf("nonce", "operation", "window", "generation", "side")
        if (intent.extras?.keySet() != if (expectsRay) keys + "ray" else keys) return "invalid"
        val target = target(intent) ?: return "invalid"
        val side = when (intent.getStringExtra("side")) {
            "left" -> TwoHandWindowResize.Side.LEFT
            "right" -> TwoHandWindowResize.Side.RIGHT
            else -> return "invalid"
        }
        val ray = if (expectsRay) {
            val raw = intent.getStringExtra("ray")?.takeIf { it.length <= 256 } ?: return "invalid"
            val parts = raw.split(',', limit = 7).map { it.toFloatOrNull() ?: return "invalid" }
            if (parts.size != 6 || parts.any { !it.isFinite() || it !in -100f..100f }) return "invalid"
            TwoHandWindowResize.Ray(Vector3(parts[0], parts[1], parts[2]), Vector3(parts[3], parts[4], parts[5]))
        } else null
        return view.resizeGesture(target, TwoHandWindowResize.Source(side, TwoHandWindowResize.Input.DEBUG,
            if (side == TwoHandWindowResize.Side.LEFT) 1L else 2L), action, ray, localRay = true)
    }

    private fun target(intent: Intent): InputWindowKey? {
        val window = intent.getStringExtra("window")?.split(':', limit = 5) ?: return null
        val generation = intent.getStringExtra("generation") ?: return null
        if (window.size != 4 || (window + generation).any {
                !it.matches(Regex("[1-9][0-9]{0,18}")) || it.toLongOrNull() == null
            }) return null
        return InputWindowKey(window[0].toLong(), window[1], window[2], window[3], generation)
    }

    private fun show(intent: Intent): String {
        val key = target(intent) ?: return "invalid"
        val fixture = WindowGroupsCase.acceptsCliShow(key)
        if (!fixture && !BuildHooks.imeProductProbeAllowed()) return "busy"
        val rows = listWindows()?.objects() ?: return "runtime_unavailable"
        val window = rows.singleOrNull {
            it.optString("id") == intent.getStringExtra("window") && it.optString("generation") == key.generation
        } ?: return "stale"
        if (window.optBoolean("visible")) return "already_visible"
        return NativeSessionHost.showCollapsedWindow(key) { request ->
            if (fixture) WindowGroupsCase.cliShowQueued(key, request)
        }
    }

    private fun input(nonce: String, key: InputWindowKey?): String {
        inputResults[nonce]?.let { return it }
        val current = adapter ?: return "not_ready"
        if (!BuildHooks.imeProductProbeAllowed() || "pending" in inputResults.values) return "busy"
        if (inputResults.size == 8) inputResults.remove(inputResults.keys.first())
        inputResults[nonce] = "pending"
        runCatching {
            current.debugSummonInput(key) { result -> inputResults[nonce] = result }
        }.onFailure { inputResults[nonce] = "failure" }
        return inputResults.getValue(nonce)
    }

    private fun listWindows(): JSONArray? {
        val primary = NativeSessionHost.currentHandle().takeIf { it > 0 } ?: return null
        val runtimes = (listOf(primary) + NativeSessionHost.otherWorkspaceRuntimes()).distinct()
        val windows = JSONArray()
        for (runtime in runtimes) {
            val snapshot = JSONObject(NativeBridge.nativeUiSnapshot(runtime, false))
            if (snapshot.optInt("code", -1) != 0) {
                if (runtime == primary) return null
                continue
            }
            val state = snapshot.getJSONObject("runtime")
            val app = state.optJSONObject("app") ?: continue
            val scene = number(state, "scene") ?: continue
            val session = number(app, "session") ?: continue
            val panels = state.getJSONArray("panels").objects().filter {
                it.optString("action") == "create" && it.isNull("error")
            }
            val render = state.getJSONObject("render")
            val targets = render.getJSONArray("targets").objects()
            for (window in app.getJSONArray("windows").objects().filter { it.optString("life") == "Mapped" }) {
                val id = number(window, "window") ?: continue
                val key = panels.map { it.getJSONObject("target") }.singleOrNull {
                    number(it, "session") == session && number(it, "window") == id && number(it, "scene") == scene
                }
                val generation = key?.let { number(it, "generation") }
                val target = targets.singleOrNull {
                    it.optString("role") == "windows" && it.getJSONObject("key").let { rendered ->
                        number(rendered, "session") == session && number(rendered, "window") == id &&
                            number(rendered, "scene") == scene && number(rendered, "generation") == generation
                    }
                }
                val visible = generation != null && target != null && target.optLong("frames") > 0 &&
                    !target.optBoolean("presentation_paused") && !render.optBoolean("paused") &&
                    state.optBoolean("activity_visible") && state.optString("xr_state") == "FOCUSED" &&
                    adapter?.windowVisible(InputWindowKey(runtime, session, id, scene, generation)) == true
                val logical = window.optJSONObject("logical_size")
                windows.put(JSONObject().put("id", listOf(runtime, session, id, scene).joinToString(":"))
                    .put("generation", generation ?: JSONObject.NULL)
                    .put("visible", visible)
                    .put("width", logical?.optInt("width") ?: JSONObject.NULL)
                    .put("height", logical?.optInt("height") ?: JSONObject.NULL))
            }
        }
        return windows.takeIf { NativeSessionHost.currentHandle() == primary }
    }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
    private fun number(objectValue: JSONObject, key: String): String? =
        objectValue.optString(key).takeIf { (it.toLongOrNull() ?: 0) > 0 }

    companion object {
        internal var adapter: SpatialPanelAdapter? = null
        private val inputResults = linkedMapOf<String, String>()
    }
}
