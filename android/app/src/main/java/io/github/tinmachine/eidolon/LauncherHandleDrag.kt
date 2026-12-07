package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3

internal enum class HandleFeedback(val caption: String) {
    IDLE("取っ手"), AIMED("照準が合いました"), HELD("ドラッグ中 · もう少し移動"),
    READY("ドラッグ中 · 離すと配置"), OUT_OF_RANGE("ドラッグ中 · 配置範囲外"),
}

/** A press must begin on the handle. Once held, only the original source and button can release it. */
internal class LauncherHandleDrag {
    data class Pointer(val source: Long, val aim: Pose, val buttons: Int)
    data class Frame(val feedback: HandleFeedback, val pose: Pose, val drop: Pose? = null, val releasedAt: HandleFeedback? = null)
    private class Hold(val source: Long, val button: Int, val start: Pose, val offset: Pose,
                       val projection: ViewerPanelPlacement.Drag, val placingShortcut: Boolean)
    private var hold: Hold? = null
    private var lastSource: Long? = null
    private var previousButtons = 0
    val owner get() = hold?.source

    fun reset() {
        hold = null
        lastSource = null
        previousButtons = 0
    }

    fun sample(home: Pose, eye: Vector3, pointer: Pointer?, aimed: Boolean, placingShortcut: Boolean): Frame {
        if (pointer == null) {
            reset()
            return Frame(HandleFeedback.IDLE, home)
        }
        if (lastSource != pointer.source) {
            hold = null
            lastSource = pointer.source
            previousButtons = pointer.buttons
        }
        val down = previousButtons == 0 && Integer.bitCount(pointer.buttons) == 1
        previousButtons = pointer.buttons
        if (hold == null && aimed && down) {
            val scale = if (placingShortcut) ViewerPanelPlacement.DepthScale.WINDOW else ViewerPanelPlacement.DepthScale.CONTROLS
            ViewerPanelPlacement.Drag.start(home.t, eye, scale)?.let {
                hold = Hold(pointer.source, pointer.buttons, home, pointer.aim.inverse() * home, it, placingShortcut)
            }
        }
        val active = hold ?: return Frame(if (aimed) HandleFeedback.AIMED else HandleFeedback.IDLE, home)
        val raw = (pointer.aim * active.offset).t
        val pose = active.projection.pose(raw, eye)
        val feedback = when {
            pose == null || pose.t.distanceTo(eye) !in .60f..4f -> HandleFeedback.OUT_OF_RANGE
            (if (active.placingShortcut) pose.t else raw).distanceTo(active.start.t) < .20f -> HandleFeedback.HELD
            else -> HandleFeedback.READY
        }
        if (pointer.buttons and active.button != 0) return Frame(feedback, pose ?: active.start)
        hold = null
        return Frame(HandleFeedback.IDLE, home, pose.takeIf { feedback == HandleFeedback.READY }, feedback)
    }
}
