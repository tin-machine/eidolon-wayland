package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3

internal class ShortcutButtonMove {
    data class Pointer(val id: Long, val aim: Pose, val pressed: Boolean)
    data class Target(val id: Long, val pose: Pose)
    enum class Phase { GRABBED, MOVING, PLACED, CANCELLED }
    data class Update(val target: Long, val source: Long, val pose: Pose, val phase: Phase)
    private data class Hold(val source: Long, val target: Target, val offset: Pose, val drag: ViewerPanelPlacement.Drag)

    private val neutral = mutableSetOf<Long>()
    private var hold: Hold? = null
    val source get() = hold?.source
    val target get() = hold?.target?.id

    fun sample(eye: Vector3, pointers: List<Pointer>, hit: (Pose) -> Target?): Update? {
        // A tracked, released sample must precede each grab. Pressing off the card consumes that press.
        neutral.retainAll(pointers.map { it.id }.toSet())
        val pressed = pointers.filter { if (it.pressed) neutral.remove(it.id) else { neutral.add(it.id); false } }
        val held = hold
        if (held != null) {
            val pointer = pointers.firstOrNull { it.id == held.source } ?: return cancel()
            val raw = (pointer.aim * held.offset).t
            val pose = if (raw.distanceTo(held.target.pose.t) < .005f) held.target.pose else held.drag.pose(raw, eye)
            val accepted = pose?.takeIf { it.t.distanceTo(eye) in .60f..4f }
            if (pointer.pressed) return accepted?.let { Update(held.target.id, held.source, it, Phase.MOVING) }
            hold = null
            return Update(held.target.id, held.source, accepted ?: held.target.pose,
                if (accepted == null) Phase.CANCELLED else Phase.PLACED)
        }
        for (pointer in pressed) {
            val target = hit(pointer.aim) ?: continue
            val drag = ViewerPanelPlacement.Drag.start(target.pose.t, eye, ViewerPanelPlacement.DepthScale.WINDOW) ?: continue
            hold = Hold(pointer.id, target, pointer.aim.inverse() * target.pose, drag)
            return Update(target.id, pointer.id, target.pose, Phase.GRABBED)
        }
        return null
    }

    fun cancel(): Update? {
        neutral.clear()
        val held = hold ?: return null
        hold = null
        return Update(held.target.id, held.source, held.target.pose, Phase.CANCELLED)
    }
}
