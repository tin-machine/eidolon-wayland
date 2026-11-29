package io.github.tinmachine.eidolon

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import org.json.JSONObject

internal class HandTapAssignment(
    val source: LauncherSource,
    val host: String,
    val app: String,
    val desktop: Boolean,
    val label: String,
    val icon: String,
    val hostLabel: String,
) {
    fun matches(entry: LauncherEntry) = app == (if (desktop) entry.desktopId else entry.id)

    fun encode() = JSONObject().put("source", source.name).put("host", host)
        .put("app", app).put("desktop", desktop).put("label", label)
        .put("icon", icon).put("hostLabel", hostLabel).toString()

    companion object {
        fun decode(text: String): HandTapAssignment? = runCatching {
            val data = JSONObject(text)
            HandTapAssignment(LauncherSource.valueOf(data.getString("source")), data.getString("host"),
                data.getString("app"), data.getBoolean("desktop"), data.getString("label"),
                data.getString("icon"), data.getString("hostLabel"))
        }.getOrNull()?.takeIf { it.host.isNotBlank() && it.app.isNotBlank() }

        fun create(source: LauncherSource, entry: LauncherEntry): HandTapAssignment? {
            val binding = launcherSourceKey(source)
            if (source.linux && NativeSessionHost.linuxConnectionUi.value.savedBinding.isBlank()) return null
            return HandTapAssignment(source, binding, entry.desktopId ?: entry.id, entry.desktopId != null,
                entry.label, entry.icon, hostName(source))
        }
    }
}

internal class HandTapLauncher(private val preferences: SharedPreferences) {
    private val scope = "hand_tap:"
    private val recognizer = HandTapRecognizer()
    val enabled = mutableStateOf(preferences.getBoolean("${scope}enabled", false))
    val assignments = androidx.compose.runtime.mutableStateMapOf<HandTapSlot, HandTapAssignment>()
    val detected = mutableStateOf<HandTapSlot?>(null)
    val confirmed = mutableStateOf<HandTapSlot?>(null)
    val tracking = mutableStateOf(false)
    var editing = false
        private set

    val needsTracking get() = editing || enabled.value

    init {
        for (side in WristSide.entries) for (face in HandTapFace.entries) for (region in HandTapRegion.entries) {
            val slot = HandTapSlot(side, face, region)
            preferences.getString(scope + slot.key, null)?.let(HandTapAssignment::decode)?.let {
                assignments[slot] = it
            }
        }
    }

    fun edit(value: Boolean) {
        editing = value
        reset()
        confirmed.value = null
    }

    fun enable(value: Boolean) {
        enabled.value = value
        preferences.edit().putBoolean("${scope}enabled", value).apply()
        reset()
    }

    fun assign(slot: HandTapSlot, value: HandTapAssignment?) {
        if (!editing) return
        val editor = preferences.edit()
        if (value == null) {
            assignments.remove(slot)
            editor.remove(scope + slot.key)
        } else {
            assignments[slot] = value
            editor.putString(scope + slot.key, value.encode())
        }
        editor.apply()
        reset()
        confirmed.value = null
    }

    fun reset() {
        recognizer.reset()
        detected.value = null
        tracking.value = false
    }

    fun update(
        pair: WristHandTracking.Pair?,
        now: Long,
        busy: Boolean,
        launch: (HandTapSlot) -> Unit,
    ): Boolean {
        val left = pair?.left
        val right = pair?.right
        val leftJoints = left?.contact
        val rightJoints = right?.contact
        if (!needsTracking || busy || leftJoints == null || rightJoints == null ||
            left.pinching || right.pinching) {
            reset()
            return false
        }
        tracking.value = true
        val onLeft = HandTapSample.from(WristSide.LEFT, leftJoints, rightJoints.tip)
        val onRight = HandTapSample.from(WristSide.RIGHT, rightJoints, leftJoints.tip)
        val hit = if (onLeft == null || onRight == null) onLeft ?: onRight else null
        detected.value = hit?.slot
        val tap = recognizer.sample(now, hit)
        if (tap != null) {
            if (editing) confirmed.value = tap
            else if (enabled.value) launch(tap)
        }
        return tap != null || hit?.let(recognizer::owns) == true
    }
}

internal fun HandTapAssignment.launchRefusal(state: LauncherUi, entry: LauncherEntry?): String? = when {
    host != launcherSourceKey(source) -> "割り当てた接続先が現在の接続設定と異なります"
    !state.connected || state.menuRefreshFailed -> "接続してアプリ一覧を更新してください"
    state.busy -> "接続先で別の操作を実行中です"
    entry == null -> "割り当てたアプリが一覧にありません"
    !entry.available -> entry.error?.let(LauncherMessages::error) ?: "このアプリは起動できません"
    else -> NativeSessionHost.launcherCapacity.value.refusal(source)
}
