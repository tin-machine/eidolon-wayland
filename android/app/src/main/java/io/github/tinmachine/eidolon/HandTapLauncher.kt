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

internal data class HandTapHandStatus(
    val face: HandTapFace? = null, val pads: Int = 0, val tip: Boolean = false,
    val reserved: Boolean = false, val menu: Boolean = false,
    val facing: HandTapFacing? = null,
) {
    companion object {
        fun from(reading: HandTapReading, pose: HandTapPose?, facing: HandTapFacing? = null) = HandTapHandStatus(
            reading.targets?.face, reading.targets?.pads?.size ?: 0, pose?.tip != null,
            pose?.aim?.systemGesture == true, pose?.aim?.menuPressed == true, facing,
        )
    }
}

internal data class HandTapTracking(
    val left: HandTapHandStatus = HandTapHandStatus(), val right: HandTapHandStatus = HandTapHandStatus(),
    val busy: Boolean = false,
) {
    val available get() = left.face != null && right.tip || right.face != null && left.tip
}

internal data class HandTapProgress(
    val left: HandTapStage = HandTapStage.TRACKING,
    val right: HandTapStage = HandTapStage.TRACKING,
)

internal class HandTapLauncher(private val preferences: SharedPreferences) {
    private val scope = "hand_tap:"
    private val recognizer = HandTapRecognizer()
    val enabled = mutableStateOf(preferences.getBoolean("${scope}enabled", false))
    private val visibility = WristSide.entries.associateWith { HandTapVisibility() }
    val alwaysShow = mutableStateOf(preferences.getBoolean("${scope}always_show", false))
    val showAngle = mutableStateOf(
        preferences.getInt("${scope}show_angle", DEFAULT_HAND_TAP_ANGLE).coerceIn(handTapAngleRange),
    )
    val assignments = androidx.compose.runtime.mutableStateMapOf<HandTapSlot, HandTapAssignment>()
    val detected = mutableStateOf<HandTapSlot?>(null)
    val confirmed = mutableStateOf<HandTapSlot?>(null)
    val tracking = mutableStateOf(HandTapTracking())
    val previewing = mutableStateOf(false)
    val progress = mutableStateOf(HandTapProgress())
    private var lastProgressLog = 0L
    private var lastTrackingLog = 0L
    private var loggedTracking: HandTapTracking? = null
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

    fun setAlwaysShow(value: Boolean) {
        if (alwaysShow.value == value) return
        alwaysShow.value = value
        preferences.edit().putBoolean("${scope}always_show", value).apply()
        confirmed.value = null
        reset()
    }

    fun setShowAngle(value: Int) {
        val angle = value.coerceIn(handTapAngleRange)
        if (showAngle.value == angle) return
        showAngle.value = angle
        preferences.edit().putInt("${scope}show_angle", angle).apply()
        confirmed.value = null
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
        visibility.values.forEach(HandTapVisibility::reset)
        detected.value = null
        tracking.value = HandTapTracking()
        loggedTracking = null
        progress.value = HandTapProgress()
    }

    private fun observation(now: Long, status: HandTapTracking) {
        if (status != loggedTracking && previewing.value && BuildConfig.DEBUG && now - lastTrackingLog >= 750L) {
            android.util.Log.d("EidolonHandTap", status.toString())
            lastTrackingLog = now
            loggedTracking = status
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
        viewer: HandTapPoint?,
        now: Long,
        busy: Boolean,
        guide: (WristSide, HandTapReading, HandTapStage, Int?) -> Unit,
        launch: (HandTapSlot) -> Unit,
    ): Boolean {
        if (!needsTracking) return false
        val left = pair?.leftTap
        val right = pair?.rightTap
        val paused = busy || left?.aim?.pausesTap == true || right?.aim?.pausesTap == true
        fun show(slot: HandTapSlot) = previewing.value || slot in assignments
        fun facing(hand: HandTapPose?) = hand?.surface?.let { surface ->
            viewer?.let { HandTapFacing.measure(surface, it) }
        }
        val leftFacing = facing(left)
        val rightFacing = facing(right)
        fun read(side: WristSide, support: HandTapPose?, pointer: HandTapPose?, facing: HandTapFacing?): HandTapReading {
            if (alwaysShow.value) return HandTapReading.fromHands(side, support, pointer, show = ::show)
            if (!visibility.getValue(side).update(now, facing, showAngle.value)) {
                return HandTapReading(if (facing == null) HandTapStage.TRACKING else HandTapStage.FACING, null)
            }
            return HandTapReading.fromHands(side, support, pointer, checkNotNull(facing).face, ::show)
        }
        val readings = HandTapHands(
            read(WristSide.LEFT, left, right, leftFacing),
            read(WristSide.RIGHT, right, left, rightFacing),
        )
        if (previewing.value) observation(now, HandTapTracking(
            HandTapHandStatus.from(readings.left, left, leftFacing),
            HandTapHandStatus.from(readings.right, right, rightFacing), paused,
        ))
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
        val stages = HandTapProgress(showHand(WristSide.LEFT), showHand(WristSide.RIGHT))
        if (previewing.value) observeProgress(now, stages)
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
