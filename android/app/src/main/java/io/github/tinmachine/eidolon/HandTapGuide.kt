package io.github.tinmachine.eidolon

import android.net.Uri
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import com.meta.spatial.toolkit.Mesh
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.Visible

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
internal class HandTapGuide : AutoCloseable {
    private class Marker(val entity: Entity, var ink: HandTapInk, var radius: Float) {
        var visible = true
        var face: HandTapFace? = null
        var confirmedUntil = 0L
    }
    private val markers = WristSide.entries.associateWith { arrayOfNulls<Marker>(4) }

    private var allocated = false

    fun draw(
        side: WristSide, reading: HandTapReading, stage: HandTapStage, now: Long, selectedIndex: Int?,
    ) {
        val hand = markers.getValue(side)
        val targets = reading.targets
        var drawn = 0
        if (targets != null) {
            val n = targets.normal
            // Shortest rotation from mesh +Y to the upward-facing side of the hand.
            val rotation = Quaternion(1f + n.y, n.z, 0f, -n.x).normalize()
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
            }
        }
        hand.forEachIndexed { i, marker ->
            if (marker != null && marker.visible && drawn and (1 shl i) == 0) {
                marker.entity.setComponent(Visible(false))
                marker.visible = false
                marker.confirmedUntil = 0L
            }
        }
    }

    override fun close() {
        if (!allocated) return
        for (hand in markers.values) {
            hand.forEachIndexed { i, marker ->
                marker?.entity?.destroy()
                hand[i] = null
            }
        }
        allocated = false
    }
}

private val HandTapStage.muted get() = when (this) {
    HandTapStage.TRACKING, HandTapStage.SYSTEM, HandTapStage.TILT, HandTapStage.PAUSED, HandTapStage.AMBIGUOUS -> true
    else -> false
}
