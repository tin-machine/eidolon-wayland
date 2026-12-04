package io.github.tinmachine.eidolon

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import com.meta.spatial.runtime.Scene
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Mesh
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.Visible
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren

internal enum class HandTapInk(val color: Int) {
    BACK_READY(0xff50dbe8.toInt()), BACK_HOVER(0xffffd166.toInt()), BACK_MUTED(0xff829fb3.toInt()),
    PALM_READY(0xffaf89ff.toInt()), PALM_HOVER(0xffff78b8.toInt()), PALM_MUTED(0xffa48cae.toInt()),
    SUCCESS(0xff65f395.toInt());

    val uri: Uri by lazy { Uri.parse("mesh://eidolon-hand-pad-${name.lowercase()}") }

    companion object {
        fun forPad(face: HandTapFace, stage: HandTapStage, selected: Boolean, flashing: Boolean): HandTapInk {
            val palm = face == HandTapFace.PALM
            return when {
                stage.muted -> if (palm) PALM_MUTED else BACK_MUTED
                selected && stage == HandTapStage.INSIDE -> if (palm) PALM_HOVER else BACK_HOVER
                flashing -> SUCCESS
                palm -> PALM_READY
                else -> BACK_READY
            }
        }
    }
}

/** A bounded set of non-interactive meshes in the same scene space as the sampled hands. */
internal class HandTapGuide(private val context: Context) : AutoCloseable {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var scene: Scene? = null
    private var objects: SceneObjectSystem? = null
    private var iconAtlas: HandTapIconAtlas? = null

    fun bind(scene: Scene, objects: SceneObjectSystem) {
        this.scene = scene
        this.objects = objects
    }

    fun unbind() {
        close()
        scene = null
        objects = null
    }

    data class App(val icon: HandTapIconSource, val state: LauncherRunState?)

    private class Marker(val entity: Entity, var ink: HandTapInk, var radius: Float) {
        var visible = true
        var face: HandTapFace? = null
        var confirmedUntil = 0L
        var icon: HandTapIcon? = null
        var indicator: Entity? = null
        var indicatorState: LauncherRunState? = null
    }
    private val markers = WristSide.entries.associateWith { arrayOfNulls<Marker>(HandTapRegion.entries.size) }

    private var allocated = false

    fun draw(
        side: WristSide, reading: HandTapReading, stage: HandTapStage, now: Long, selectedIndex: Int?,
        viewer: Pose?, appAt: (HandTapSlot) -> App?,
    ) {
        val hand = markers.getValue(side)
        val targets = reading.targets
        var drawn = 0
        if (targets != null) {
            val n = targets.normal
            // Rotate local +Y to the selected side, including a palm or back facing down.
            val rotation = if (n.y < -.99999f) Quaternion(0f, 1f, 0f, 0f)
                else Quaternion(1f + n.y, n.z, 0f, -n.x).normalize()
            val up = viewer?.let { rotation.inverse() * (it.q * Vector3(0f, 1f, 0f)) }
            val upright = if (up != null && up.x * up.x + up.z * up.z > .0001f) {
                rotation * aroundNormal(atan2(-up.x, -up.z))
            } else rotation
            for (pad in targets.pads) {
                val i = pad.index
                drawn = drawn or (1 shl i)
                val selected = selectedIndex == i
                val previous = hand[i]
                val until = when {
                    selected && stage == HandTapStage.CONFIRMED -> now + 600L
                    previous?.face == pad.slot.face && previous.visible -> previous.confirmedUntil
                    else -> 0L
                }
                val ink = HandTapInk.forPad(pad.slot.face, stage, selected, now < until)
                // Lift the ink 2 mm off the tracked skin so the hand surface does not clip the rim.
                val center = pad.skin + n * .002f
                val transform = Transform(Pose(Vector3(center.x, center.y, center.z), rotation))
                val marker = previous ?: Marker(Entity.create(listOf(
                    Mesh(ink.uri, MeshCollision.NoCollision), transform, Scale(Vector3(pad.radius)), Visible(true),
                )), ink, pad.radius).also {
                    hand[i] = it
                    allocated = true
                }
                if (previous != null) {
                    marker.entity.setComponent(transform)
                    if (ink != marker.ink) marker.entity.setComponent(Mesh(ink.uri, MeshCollision.NoCollision))
                    if (pad.radius != marker.radius) marker.entity.setComponent(Scale(Vector3(pad.radius)))
                    if (!marker.visible) marker.entity.setComponent(Visible(true))
                }
                marker.face = pad.slot.face
                marker.confirmedUntil = if (stage.muted) 0L else until
                marker.ink = ink
                marker.radius = pad.radius
                marker.visible = true

                drawApp(marker, appAt(pad.slot), pad, n, upright, viewer?.t, now)
            }
        }
        hand.forEachIndexed { i, marker ->
            if (marker != null && marker.visible && drawn and (1 shl i) == 0) {
                marker.entity.setComponent(Visible(false))
                marker.visible = false
                marker.confirmedUntil = 0L
                hideApp(marker)
            }
        }
    }

    private fun drawApp(
        marker: Marker, app: App?, pad: HandTapPad, normal: HandTapPoint, upright: Quaternion,
        eye: Vector3?, now: Long,
    ) {
        if (app == null) {
            hideApp(marker)
            return
        }
        val sdk = scene ?: return
        val system = objects ?: return
        val center = pad.skin + normal * .005f
        val position = Vector3(center.x, center.y, center.z)
        val iconPose = eye?.let {
            // Keep the label centered from the viewer's position and clear of the rendered hand.
            // The ring and hit test still use the tracked hand surface.
            val towardEye = HandTapPoint(it.x - center.x, it.y - center.y, it.z - center.z)
            val distance = towardEye.length()
            if (!distance.isFinite() || distance <= .018f) null
            else {
                val labelCenter = center + towardEye * (.018f / distance)
                ViewerPanelPlacement.facing(it, Vector3(labelCenter.x, labelCenter.y, labelCenter.z))
            }
        }
        if (iconPose == null) {
            marker.icon?.hide()
        } else {
            val atlas = iconAtlas ?: HandTapIconAtlas().also { iconAtlas = it }
            val icon = marker.icon ?: HandTapIcon(
                sdk, system, scope, context, atlas, HandTapIconCell(pad.slot.side, pad.slot.region),
            ).also { marker.icon = it }
            icon.draw(app.icon, iconPose, pad.radius)
        }

        val uri = when (app.state) {
            LauncherRunState.Starting -> WindowControlMeshes.HAND_TAP_STARTING
            LauncherRunState.Running -> WindowControlMeshes.HAND_TAP_RUNNING
            else -> null
        }
        if (uri == null) {
            hideIndicator(marker)
            return
        }
        val spin = if (app.state == LauncherRunState.Starting) {
            upright * aroundNormal((now % 1500L / 1500f) * (2f * PI.toFloat()))
        } else upright
        val transform = Transform(Pose(position, spin))
        val mesh = uri.toUri()
        val indicator = marker.indicator
        if (indicator == null) {
            marker.indicator = Entity.create(listOf(
                Mesh(mesh, MeshCollision.NoCollision), transform, Scale(Vector3(pad.radius)), Visible(true),
            ))
        } else {
            indicator.setComponent(transform)
            indicator.setComponent(Scale(Vector3(pad.radius)))
            if (marker.indicatorState != app.state) {
                indicator.setComponent(Mesh(mesh, MeshCollision.NoCollision))
                indicator.setComponent(Visible(true))
            }
        }
        marker.indicatorState = app.state
    }

    private fun hideIndicator(marker: Marker) {
        if (marker.indicatorState != null) marker.indicator?.setComponent(Visible(false))
        marker.indicatorState = null
    }

    private fun hideApp(marker: Marker) {
        marker.icon?.hide()
        hideIndicator(marker)
    }

    private fun aroundNormal(angle: Float): Quaternion = Quaternion(cos(angle / 2), 0f, sin(angle / 2), 0f)

    fun flushIcons() {
        iconAtlas?.flush()
    }

    override fun close() {
        if (!allocated) return
        scope.coroutineContext.cancelChildren()
        for (hand in markers.values) {
            hand.forEachIndexed { i, marker ->
                marker?.icon?.close()
                marker?.indicator?.destroy()
                marker?.entity?.destroy()
                hand[i] = null
            }
        }
        iconAtlas?.close()
        iconAtlas = null
        allocated = false
    }
}

private val HandTapStage.muted get() = when (this) {
    HandTapStage.TRACKING, HandTapStage.SYSTEM, HandTapStage.TILT, HandTapStage.FACING, HandTapStage.PAUSED, HandTapStage.AMBIGUOUS -> true
    else -> false
}
