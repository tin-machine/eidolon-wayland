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

internal data class HandTapTracking(
    val leftPalm: Boolean = false, val leftTip: Boolean = false,
    val rightPalm: Boolean = false, val rightTip: Boolean = false,
    val busy: Boolean = false,
) {
    val available get() = leftPalm && rightTip || rightPalm && leftTip
}

internal data class HandTapProgress(
    val left: HandTapStage = HandTapStage.TRACKING,
    val right: HandTapStage = HandTapStage.TRACKING,
)

internal class HandTapLauncher(private val preferences: SharedPreferences) {
    private val scope = "hand_tap:"
    private val recognizer = HandTapRecognizer()
    val enabled = mutableStateOf(preferences.getBoolean("${scope}enabled", false))
    val assignments = androidx.compose.runtime.mutableStateMapOf<HandTapSlot, HandTapAssignment>()
    val detected = mutableStateOf<HandTapSlot?>(null)
    val confirmed = mutableStateOf<HandTapSlot?>(null)
    val tracking = mutableStateOf(HandTapTracking())
    val previewing = mutableStateOf(false)
    val progress = mutableStateOf(HandTapProgress())
    private var lastProgressLog = 0L
    private var lastTrackingLog = 0L
    var editing = false
        private set

    val needsTracking get() = if (editing) previewing.value else enabled.value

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
        setPreview(false)
    }

    fun setPreview(value: Boolean) {
        previewing.value = editing && value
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
        tracking.value = HandTapTracking()
        progress.value = HandTapProgress()
    }

    private fun observation(now: Long, status: HandTapTracking) {
        if (status != tracking.value && previewing.value && BuildConfig.DEBUG && now - lastTrackingLog >= 750L) {
            android.util.Log.d("EidolonHandTap", status.toString())
            lastTrackingLog = now
        }
        tracking.value = status
    }

    private fun observeProgress(now: Long, value: HandTapProgress) {
        val confirmed = value.left == HandTapStage.CONFIRMED || value.right == HandTapStage.CONFIRMED
        if (value != progress.value && previewing.value && BuildConfig.DEBUG &&
            (confirmed || now - lastProgressLog >= 400L)) {
            android.util.Log.d("EidolonHandTap", value.toString())
            lastProgressLog = now
        }
        progress.value = value
    }

    fun update(
        pair: WristHandTracking.Pair?,
        now: Long,
        busy: Boolean,
        guide: (WristSide, HandTapReading, HandTapStage, Int?) -> Unit,
        launch: (HandTapSlot) -> Unit,
    ): Boolean {
        if (!needsTracking) return false
        val left = pair?.leftTap
        val right = pair?.rightTap
        val paused = busy || left?.pinching == true || right?.pinching == true
        val status = HandTapTracking(
            left?.surface != null, left?.tip != null, right?.surface != null, right?.tip != null, paused,
        )
        observation(now, status)
        fun show(slot: HandTapSlot) = previewing.value || slot in assignments
        val readings = HandTapHands(
            HandTapReading.read(WristSide.LEFT, left?.surface, right?.tip, ::show),
            HandTapReading.read(WristSide.RIGHT, right?.surface, left?.tip, ::show),
        )
        val exited = recognizer.update(now, readings, paused)
        val selected = exited ?: recognizer.inside
        detected.value = selected?.slot
        fun showHand(side: WristSide): HandTapStage {
            val pad = selected?.takeIf { it.slot.side == side }
            val reading = readings[side]
            val stage = when {
                paused -> HandTapStage.PAUSED
                recognizer.ambiguous -> HandTapStage.AMBIGUOUS
                pad == null -> reading.stage
                exited != null -> HandTapStage.CONFIRMED
                else -> HandTapStage.INSIDE
            }
            guide(side, reading, stage, pad?.index)
            return stage
        }
        observeProgress(now, HandTapProgress(showHand(WristSide.LEFT), showHand(WristSide.RIGHT)))
        if (exited != null) {
            if (editing) confirmed.value = exited.slot
            else if (enabled.value) launch(exited.slot)
        }
        return selected != null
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
