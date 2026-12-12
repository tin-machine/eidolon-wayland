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
    private val ref: AppRef = if (source == LauncherSource.EIDOLON) AppRef.BuiltIn(app) else AppRef.Hosted(host, app)
    val target = LauncherTarget(ref, source, hostLabel,
        LauncherEntry(app, label, icon, false, null, desktopId = app.takeIf { desktop }))
    fun matches(entry: LauncherEntry) = target.matches(entry)

    fun encode() = JSONObject().put("source", source.profile).put("host", host)
        .put("kind", if (ref is AppRef.BuiltIn) "builtin" else "hosted")
        .put("app", app).put("desktop", desktop).put("label", label)
        .put("icon", icon).put("hostLabel", hostLabel).toString()

    companion object {
        fun decode(text: String): HandTapAssignment? = runCatching {
            val data = JSONObject(text)
            val source = when (val id = data.getString("source")) {
                "TERMUX", LauncherSource.TERMUX.profile -> LauncherSource.TERMUX
                "UBUNTU", LauncherSource.UBUNTU.profile -> LauncherSource.UBUNTU
                LauncherSource.EIDOLON.profile -> LauncherSource.EIDOLON
                else -> LauncherSource(id, data.getString("hostLabel"), data.getBoolean("desktop"))
            }
            HandTapAssignment(source, data.getString("host"),
                data.getString("app"), data.getBoolean("desktop"), data.getString("label"),
                data.getString("icon"), data.getString("hostLabel"))
        }.getOrNull()?.takeIf { it.host.isNotBlank() && it.app.isNotBlank() }

        fun create(source: LauncherSource, entry: LauncherEntry): HandTapAssignment? {
            val binding = launcherSourceKey(source)
            if (source == LauncherSource.UBUNTU && NativeSessionHost.linuxConnectionUi.value.savedBinding.isBlank()) return null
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
)

internal data class HandTapProgress(
    val left: HandTapStage = HandTapStage.TRACKING,
    val right: HandTapStage = HandTapStage.TRACKING,
)

/** Main-thread model shared by the connection directory and all launcher scenes. */
internal class HandTapAssignments(private val preferences: SharedPreferences) {
    private val values = androidx.compose.runtime.mutableStateMapOf<HandTapSlot, HandTapAssignment>()
    val assignments: Map<HandTapSlot, HandTapAssignment> get() = values
    private var registered: Set<String>? = null

    private fun key(slot: HandTapSlot) = "hand_tap:" + slot.key

    init {
        for (side in WristSide.entries) for (face in HandTapFace.entries) for (region in HandTapRegion.entries) {
            val slot = HandTapSlot(side, face, region)
            preferences.getString(key(slot), null)?.let(HandTapAssignment::decode)?.let {
                values[slot] = it
            }
        }
    }

    private fun available(app: HandTapAssignment) =
        app.source == LauncherSource.EIDOLON || registered?.contains(app.source.profile) == true

    fun updateConnections(ids: Set<String>?) {
        registered = ids
        // An unreadable directory is not evidence that a host was deleted.
        if (ids == null) return
        val removed = values.filterValues { !available(it) }.keys
        if (removed.isEmpty()) return
        val editor = preferences.edit()
        for (slot in removed) {
            values.remove(slot)
            editor.remove(key(slot))
        }
        editor.apply()
    }

    fun assign(slot: HandTapSlot, app: HandTapAssignment?): Boolean {
        if (app != null && !available(app)) return false
        val editor = preferences.edit()
        if (app == null) {
            values.remove(slot)
            editor.remove(key(slot))
        } else {
            values[slot] = app
            editor.putString(key(slot), app.encode())
        }
        editor.apply()
        return true
    }
}

internal class HandTapLauncher(
    private val preferences: SharedPreferences,
    private val slots: HandTapAssignments,
    private val debugLog: (String) -> Unit = { android.util.Log.d("EidolonHandTap", it) },
) {
    private val scope = "hand_tap:"
    private val recognizer = HandTapRecognizer()
    val enabled = mutableStateOf(preferences.getBoolean("${scope}enabled", false))
    private val visibility = WristSide.entries.associateWith { HandTapVisibility() }
    val alwaysShow = mutableStateOf(preferences.getBoolean("${scope}always_show", false))
    val showAngle = mutableStateOf(
        preferences.getInt("${scope}show_angle", DEFAULT_HAND_TAP_ANGLE).coerceIn(handTapAngleRange),
    )
    val ringSizePercent = mutableStateOf(
        preferences.getInt("${scope}ring_size_percent", DEFAULT_HAND_TAP_RING_SIZE_PERCENT).coerceIn(handTapRingSizePercentRange),
    )
    val assignments get() = slots.assignments
    val detected = mutableStateOf<HandTapSlot?>(null)
    val confirmed = mutableStateOf<HandTapSlot?>(null)
    private var confirmationUntil = 0L
    val tracking = mutableStateOf(HandTapTracking())
    val previewing = mutableStateOf(false)
    val progress = mutableStateOf(HandTapProgress())
    private var lastProgressLog = 0L
    private var lastTrackingLog = 0L
    private var loggedTracking: HandTapTracking? = null
    var editing = false
        private set

    val needsTracking get() = if (editing) previewing.value else enabled.value

    fun edit(value: Boolean) {
        editing = value
        setPreview(value)
    }

    fun setPreview(value: Boolean) {
        previewing.value = editing && value
        reset()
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
        reset()
    }

    fun setShowAngle(value: Int) {
        val angle = value.coerceIn(handTapAngleRange)
        if (showAngle.value == angle) return
        showAngle.value = angle
        preferences.edit().putInt("${scope}show_angle", angle).apply()
        reset()
    }

    fun setRingSizePercent(value: Int) {
        val size = value.coerceIn(handTapRingSizePercentRange)
        if (ringSizePercent.value == size) return
        ringSizePercent.value = size
        preferences.edit().putInt("${scope}ring_size_percent", size).apply()
        reset()
    }

    fun assign(slot: HandTapSlot, value: HandTapAssignment?) {
        if (editing && slots.assign(slot, value)) reset()
    }

    fun reset() {
        recognizer.reset()
        visibility.values.forEach(HandTapVisibility::reset)
        detected.value = null
        confirmed.value = null
        confirmationUntil = 0L
        tracking.value = HandTapTracking()
        loggedTracking = null
        progress.value = HandTapProgress()
    }

    private fun observation(now: Long, status: HandTapTracking) {
        if (status != loggedTracking && previewing.value && BuildConfig.DEBUG && now - lastTrackingLog >= 750L) {
            debugLog(status.toString())
            lastTrackingLog = now
            loggedTracking = status
        }
        tracking.value = status
    }

    private fun observeProgress(now: Long, value: HandTapProgress) {
        val confirmed = value.left == HandTapStage.CONFIRMED || value.right == HandTapStage.CONFIRMED
        if (value != progress.value && previewing.value && BuildConfig.DEBUG &&
            (confirmed || now - lastProgressLog >= 400L)) {
            debugLog(value.toString())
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
        if (confirmed.value != null && now >= confirmationUntil) confirmed.value = null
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
            if (alwaysShow.value) {
                return HandTapReading.fromHands(side, support, pointer, ringSizePercent = ringSizePercent.value, show = ::show)
            }
            if (!visibility.getValue(side).update(now, facing, showAngle.value)) {
                return HandTapReading(if (facing == null) HandTapStage.TRACKING else HandTapStage.FACING, null)
            }
            return HandTapReading.fromHands(
                side, support, pointer, checkNotNull(facing).face, ringSizePercent.value, ::show,
            )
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
            if (editing) {
                confirmed.value = exited.slot
                confirmationUntil = now + 2_000L
            } else if (enabled.value) launch(exited.slot)
        }
        return selected != null
    }
}
