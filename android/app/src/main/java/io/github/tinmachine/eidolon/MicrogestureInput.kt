package io.github.tinmachine.eidolon

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.meta.spatial.runtime.MicrogestureBits
import com.meta.spatial.toolkit.MicrogesturesSystem
import com.meta.spatial.toolkit.MicrogestureListenerHandle

internal class MicrogestureInput(
    val store: SpatialInputStore,
    private val focused: () -> Boolean,
    private val hands: () -> WristHandTracking.Pair,
    private val inputBusy: () -> Boolean,
    private val shortcutSettingsOpen: () -> Boolean,
    private val panels: SpatialPanelAdapter,
    private val toggleHud: () -> Unit,
    private val openLauncher: () -> Unit,
) {
    enum class Capture { TEST, REGISTER }
    data class Observation(val gesture: MicroGesture, val at: Long, val result: String)

    var available by mutableStateOf(false)
        private set
    var capture by mutableStateOf<Capture?>(null)
        private set
    var last by mutableStateOf<Observation?>(null)
        private set
    var testResult by mutableStateOf("")
        private set
    private var test: MicrogestureTrial? = null
    private val handler = Handler(Looper.getMainLooper())
    private var system: MicrogesturesSystem? = null
    private var listener: MicrogestureListenerHandle? = null
    private var generation = 0L
    private var activeBits = 0
    private var pending: Batch? = null
    private data class Event(
        val gesture: MicroGesture,
        val detectedAt: Long,
        val resolution: ResolvedSpatialInput,
        val target: NativeSessionHost.InputTarget?,
    )
    private data class Batch(val config: SpatialInputBindings, val input: NativeSessionHost.ShortcutFocus?,
                             val events: MutableList<Event> = mutableListOf())

    fun bind(next: MicrogesturesSystem?, supported: Boolean) {
        close()
        system = next
        available = supported && next != null
        if (!available) return
        val owner = generation
        listener = next?.addListener { bit, active ->
            if (Looper.myLooper() == Looper.getMainLooper()) changed(owner, bit, active)
            else handler.post { changed(owner, bit, active) }
        }
    }

    fun setCapture(mode: Capture?, expected: MicroGesture? = null) {
        pending = null
        capture = mode
        test = if (mode == Capture.TEST) MicrogestureTrial(expected) else null
        last = null
        testResult = ""
    }

    fun finishTest() {
        testResult = test?.summary().orEmpty()
        test = null
        capture = null
    }

    fun invalidate() {
        pending = null
        capture = null
        test = null
    }

    fun close() {
        generation++
        listener?.let { system?.removeListener(it) }
        listener = null
        system = null
        available = false
        activeBits = 0
        invalidate()
    }

    private fun changed(owner: Long, bit: Int, active: Boolean) {
        if (generation != owner) return
        val gesture = bits[bit] ?: return
        val repeated = activeBits and bit != 0
        activeBits = if (active) activeBits or bit else activeBits and bit.inv()
        if (!active || repeated || !focused()) return
        val config = store.bindings
        if (capture == null && (!config.enabled || shortcutSettingsOpen())) return
        val at = SystemClock.elapsedRealtime()
        val sample = hands()
        val hand = if (gesture.left) sample.left else sample.right
        val blocked = hand == null || hand.pinching || hand.gripping || inputBusy()
        if (capture != null) {
            val resolution = config.resolve(gesture, config.activeProfile(NativeSessionHost.shortcutFocus()?.app))
            test?.record(gesture, blocked, resolution.action != null)
            last = Observation(gesture, at, if (blocked) "追跡またはほかの入力で抑制" else resolution.label)
            return
        }
        if (blocked) return
        val batch = pending ?: Batch(config, NativeSessionHost.shortcutFocus()).also { new ->
            pending = new
            handler.post { dispatch(new) }
        }
        val resolution = config.resolve(gesture, config.activeProfile(batch.input?.app))
        val target = if (resolution.action == SpatialInputAction.SUMMON) {
            hand?.aim?.let(panels::shortcutTarget)
        } else null
        batch.events += Event(gesture, at, resolution, target)
    }

    private fun dispatch(batch: Batch) {
        if (batch !== pending) return
        pending = null
        if (batch.config !== store.bindings || capture != null || shortcutSettingsOpen() || !focused() || inputBusy()) return
        val changesFocus = batch.events.any { it.resolution.action in focusActions }
        for (event in batch.events) {
            val action = event.resolution.action ?: continue
            if (SystemClock.elapsedRealtime() - event.detectedAt > 150) continue
            val result = perform(action, batch.input, event.target, allowFootScroll = !changesFocus)
            last = Observation(event.gesture, event.detectedAt, result)
        }
    }

    fun prepareKey(chord: ShortcutChord): ShortcutKeyDispatch? {
        val config = store.bindings
        if (config.keyboardChords.isEmpty() || !chord.available || chord.label !in config.keyboardChords || !keyboardAllowed()) return null
        val focus = NativeSessionHost.shortcutFocus()
        val action = config.keyAction(config.activeProfile(focus?.app), chord) ?: return null
        val scroll = action == SpatialInputAction.SCROLL_BACK || action == SpatialInputAction.SCROLL_FORWARD
        if (scroll && focus?.app != SpatialInputBindings.FOOT) return null
        return ShortcutKeyDispatch(waitForModifiers = scroll && chord.modifiers.isNotEmpty()) {
            if (config === store.bindings && keyboardAllowed() && (!scroll || NativeSessionHost.shortcutFocus() == focus)) {
                perform(action, focus, null)
            }
        }
    }

    private fun keyboardAllowed() = focused() && capture == null && !inputBusy() &&
        NativeSessionHost.shownSettings.value == null && !NativeSessionHost.handTapSettingsShown.value &&
        NativeSessionHost.summonInputIntent() != null

    private fun perform(action: SpatialInputAction, focus: NativeSessionHost.ShortcutFocus?,
                        target: NativeSessionHost.InputTarget?, allowFootScroll: Boolean = true): String = when (action) {
        SpatialInputAction.HUD -> { toggleHud(); "設定を変更" }
        SpatialInputAction.LAUNCHER -> { openLauncher(); "表示要求" }
        SpatialInputAction.SUMMON, SpatialInputAction.RETURN -> panels.shortcutSummon(target,
            returning = action == SpatialInputAction.RETURN)
        SpatialInputAction.PREVIOUS, SpatialInputAction.NEXT ->
            if (panels.shortcutFocusWindow(focus, action == SpatialInputAction.NEXT)) "入力先の切替要求" else "対象なし／操作中"
        SpatialInputAction.WORK, SpatialInputAction.MONITOR -> {
            NativeSessionHost.changeWorkingSet(if (action == SpatialInputAction.WORK) WorkingSet.Work else WorkingSet.Monitor)
            "切替要求"
        }
        SpatialInputAction.SCROLL_BACK, SpatialInputAction.SCROLL_FORWARD ->
            if (allowFootScroll && NativeSessionHost.footScrollShortcut(focus, action == SpatialInputAction.SCROLL_BACK))
                "キー送信要求" else "入力先が変わったか、編集中"
    }

    private companion object {
        val focusActions = setOf(SpatialInputAction.PREVIOUS, SpatialInputAction.NEXT, SpatialInputAction.WORK,
            SpatialInputAction.MONITOR, SpatialInputAction.LAUNCHER)
        val bits = mapOf(
            MicrogestureBits.LeftMicrogestureTapThumb to MicroGesture.LEFT_TAP,
            MicrogestureBits.LeftMicrogestureSwipeLeft to MicroGesture.LEFT_LEFT,
            MicrogestureBits.LeftMicrogestureSwipeRight to MicroGesture.LEFT_RIGHT,
            MicrogestureBits.LeftMicrogestureSwipeBack to MicroGesture.LEFT_BACK,
            MicrogestureBits.LeftMicrogestureSwipeForward to MicroGesture.LEFT_FORWARD,
            MicrogestureBits.RightMicrogestureTapThumb to MicroGesture.RIGHT_TAP,
            MicrogestureBits.RightMicrogestureSwipeLeft to MicroGesture.RIGHT_LEFT,
            MicrogestureBits.RightMicrogestureSwipeRight to MicroGesture.RIGHT_RIGHT,
            MicrogestureBits.RightMicrogestureSwipeBack to MicroGesture.RIGHT_BACK,
            MicrogestureBits.RightMicrogestureSwipeForward to MicroGesture.RIGHT_FORWARD,
        )
    }
}

private class MicrogestureTrial(private val expected: MicroGesture?) {
    private val started = SystemClock.elapsedRealtime()
    private var recognised = 0
    private var matching = 0
    private var suppressed = 0
    private var assigned = 0

    fun record(gesture: MicroGesture, blocked: Boolean, wouldRun: Boolean) {
        recognised++
        if (gesture == expected) matching++
        if (blocked) suppressed++
        if (wouldRun && !blocked) assigned++
    }

    fun summary(): String {
        val seconds = (SystemClock.elapsedRealtime() - started) / 1000
        val outcomes = if (expected == null) "割り当てあり $assigned 件"
        else when {
            recognised == 0 -> "未検出"
            matching == 0 -> "別の手または方向"
            recognised > 1 -> "複数回検出（指定の動き $matching 件）"
            else -> "指定の動きを検出"
        }
        return "${seconds}秒間 · 検出 $recognised 件 · $outcomes · 抑制 $suppressed 件 · 実行 0 件"
    }
}
