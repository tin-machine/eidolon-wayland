package io.github.tinmachine.eidolon

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialSDKExperimentalAPI
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.ButtonBits
import com.meta.spatial.runtime.ControllerPose
import com.meta.spatial.runtime.HitInfo
import com.meta.spatial.runtime.InputListener
import com.meta.spatial.runtime.Scene
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.toolkit.*

/**
 * A single squeeze moves the panel. The second captures the same plane as the foot resize gesture.
 */
internal class NativeTerminalGrip(
    private val panel: Entity,
    private val width: Int,
    private val height: Int,
    private val eye: () -> Vector3?,
    private val scene: () -> Scene?,
    private val enabled: () -> Boolean,
    private val commit: (Int, Int) -> Unit,
) : InputListener {
    private val ui = Handler(Looper.getMainLooper())
    private val resize = TwoHandWindowResize()
    private val size =
        TwoHandWindowResize.Size(width, height, WindowPhysicalSize(width / 800f, height / 800f))
    private val held = mutableMapOf<TwoHandWindowResize.Source, Pose>()
    private val controllers = mutableMapOf<TwoHandWindowResize.Source, Pair<Entity, Int>>()
    private val neutral = mutableSetOf<TwoHandWindowResize.Side>()
    private var drag: ViewerPanelPlacement.Drag? = null
    private var offset: Pose? = null
    private var disposed = false

    private fun ray(pose: Pose) =
        TwoHandWindowResize.Ray(pose.t, pose * Vector3(0f, 0f, 1f) - pose.t)

    private fun press(source: TwoHandWindowResize.Source, aim: Pose): Boolean {
        if (disposed || !enabled() || source in held || held.size >= 2) return false
        val pose = getAbsoluteTransform(panel)
        if (held.isEmpty()) {
            val viewer = eye() ?: return false
            drag =
                ViewerPanelPlacement.Drag.start(
                    pose.t,
                    viewer,
                    ViewerPanelPlacement.DepthScale.WINDOW,
                ) ?: return false
            offset = aim.inverse() * pose
        } else {
            val (first, firstAim) = held.entries.single()
            if (first.side == source.side || first.input != source.input) return false
            val window =
                TwoHandWindowResize.Window(
                    InputWindowKey(panel.id, "pty", "terminal", "quest", panel.id.toString()),
                    pose,
                    size,
                    TwoHandWindowResize.Limit(4096, 4096),
                )
            resize.press(first, ray(firstAim), window, true)
            if (resize.press(source, ray(aim), window, true) == null) {
                resize.trackingLost(first)
                return false
            }
        }
        held[source] = aim
        return true
    }

    private fun move(source: TwoHandWindowResize.Source, aim: Pose) {
        if (source !in held) return
        held[source] = aim
        if (held.size == 1) {
            val offset = offset ?: return
            val viewer = eye() ?: return
            drag?.pose((aim * offset).t, viewer)?.let { setAbsoluteTransform(panel, it) }
        } else
            when (val change = resize.move(source, ray(aim))) {
                is TwoHandWindowResize.Change.Preview ->
                    panel.setComponent(
                        Scale(
                            Vector3(
                                change.size.width.coerceAtLeast(480).toFloat() / width,
                                change.size.height.coerceAtLeast(320).toFloat() / height,
                                1f,
                            )
                        )
                    )
                is TwoHandWindowResize.Change.Cancel -> cancel()
                else -> Unit
            }
    }

    private fun release(source: TwoHandWindowResize.Source) {
        if (source !in held) return
        val change = resize.release(source)
        cancel()
        if (change is TwoHandWindowResize.Change.Commit)
            commit(change.size.width, change.size.height)
    }

    override fun onInput(
        receiver: SceneObject,
        hitInfo: HitInfo,
        sourceOfInput: Entity,
        changed: Int,
        state: Int,
        downTime: Long,
    ): Boolean {
        val button = changed and state and PanelGrip.SQUEEZE
        if (
            disposed ||
                !enabled() ||
                hitInfo.entity?.id != panel.id ||
                Integer.bitCount(button) != 1
        )
            return false
        val side =
            if (button == ButtonBits.ButtonSqueezeL) TwoHandWindowResize.Side.LEFT
            else TwoHandWindowResize.Side.RIGHT
        ui.post {
            if (!disposed && enabled()) {
                val source =
                    TwoHandWindowResize.Source(
                        side,
                        TwoHandWindowResize.Input.CONTROLLER,
                        sourceOfInput.id,
                    )
                val aim = controllerAim(source, sourceOfInput, button)
                if (aim != null && press(source, aim)) {
                    controllers[source] = sourceOfInput to button
                    if (controllers.size == 1) ui.post(frame)
                }
            }
        }
        return true
    }

    @OptIn(SpatialSDKExperimentalAPI::class)
    private fun controllerAim(s: TwoHandWindowResize.Source, e: Entity, button: Int): Pose? {
        val c = runCatching { e.getComponent<Controller>() }.getOrNull() ?: return null
        if (!c.isActive || c.type != ControllerType.CONTROLLER || c.buttonState and button == 0)
            return null
        val tracked =
            scene()
                ?.getControllerPoseAtTime(
                    s.side == TwoHandWindowResize.Side.LEFT,
                    SystemClock.elapsedRealtimeNanos(),
                ) ?: return null
        if (tracked.flags and ControllerPose.TrackedBits != ControllerPose.TrackedBits) return null
        return getAbsoluteTransform(e)
    }

    private val frame =
        object : Runnable {
            override fun run() {
                if (disposed || !enabled()) {
                    cancel()
                    return
                }
                for ((s, pair) in controllers.toMap()) {
                    val (e, button) = pair
                    val c = runCatching { e.getComponent<Controller>() }.getOrNull()
                    if (c?.isActive != true) {
                        cancel()
                        return
                    }
                    if (c.buttonState and button == 0) {
                        release(s)
                        return
                    }
                    val aim =
                        controllerAim(s, e, button)
                            ?: run {
                                cancel()
                                return
                            }
                    move(s, aim)
                }
                if (controllers.isNotEmpty()) ui.postDelayed(this, 16)
            }
        }

    fun hands(sdk: Scene, pair: WristHandTracking.Pair) {
        if (disposed || !enabled()) return
        for ((side, hand) in
            listOf(
                TwoHandWindowResize.Side.LEFT to pair.left,
                TwoHandWindowResize.Side.RIGHT to pair.right,
            )) {
            val source =
                TwoHandWindowResize.Source(side, TwoHandWindowResize.Input.HAND, side.ordinal + 1L)
            val aim = hand?.aim
            if (aim == null) {
                neutral.remove(side)
                if (source in held) cancel()
            } else if (!hand.gripping) {
                release(source)
                neutral.add(side)
            } else if (source in held) move(source, aim)
            else if (
                neutral.remove(side) &&
                    !hand.pinching &&
                    sdk.lineSegmentIntersect(aim.t, aim * Vector3(0f, 0f, 8f))?.entity?.id ==
                        panel.id
            )
                press(source, aim)
        }
    }

    fun cancelHands() {
        neutral.clear()
        if (held.keys.any { it.input == TwoHandWindowResize.Input.HAND }) cancel()
    }

    fun cancel() {
        ui.removeCallbacks(frame)
        val scaled = held.size == 2
        held.keys.firstOrNull()?.let(resize::trackingLost)
        held.clear()
        controllers.clear()
        neutral.clear()
        drag = null
        offset = null
        if (scaled) panel.setComponent(Scale(Vector3(1f)))
    }

    fun dispose() {
        cancel()
        disposed = true
    }
}
