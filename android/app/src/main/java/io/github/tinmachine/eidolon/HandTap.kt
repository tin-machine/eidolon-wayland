package io.github.tinmachine.eidolon

import kotlin.math.sqrt

internal enum class HandTapFace(val label: String) {
    PALM("手のひら側"), BACK("手の甲側")
}

internal enum class HandTapRegion(val label: String) {
    FINGERS("指側"), CENTER("中央")
}

internal data class HandTapSlot(val side: WristSide, val face: HandTapFace, val region: HandTapRegion) {
    val key get() = "${side.name}_${face.name}_${region.name}"
    val label get() = "${side.title}手・${face.label}・${region.label}"
}

internal data class HandTapPoint(val x: Float, val y: Float, val z: Float) {
    operator fun plus(other: HandTapPoint) = HandTapPoint(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: HandTapPoint) = HandTapPoint(x - other.x, y - other.y, z - other.z)
    operator fun times(factor: Float) = HandTapPoint(x * factor, y * factor, z * factor)
    fun dot(other: HandTapPoint) = x * other.x + y * other.y + z * other.z
    fun length() = sqrt(dot(this))
    fun planarLength(normal: HandTapPoint) = (this - normal * dot(normal)).length()
}

internal data class HandTapJoint(val center: HandTapPoint, val radius: Float) {
    fun skinRadius(fallback: Float) = radius.takeIf { it in 0.003f..0.033f } ?: fallback
}

internal data class HandTapSurface(
    val palm: HandTapJoint,
    val palmNormal: HandTapPoint,
    val wrist: HandTapPoint?,
    val middleBase: HandTapPoint?,
    val fingers: List<HandTapJoint?>,
)

internal data class HandTapPose(val surface: HandTapSurface?, val tip: HandTapJoint?, val pinching: Boolean)

internal enum class HandTapStage(val label: String) {
    TRACKING("手の姿勢か反対側の指先が未追跡"),
    PAUSED("別の操作中"),
    TILT("手のひらか手の甲を上に向ける"),
    AIM("指先を指側か中央に合わせる"),
    DEPTH("指先を手の上に近づける"),
    AMBIGUOUS("片方の手を操作面にする"),
    APPROACH("指先を少し離して一瞬止める"),
    ARMED("指先で触れる"),
    CONTACT("指先を離す"),
    CONFIRMED("タップを確認"),
}

internal data class HandTapPad(
    val index: Int, val slot: HandTapSlot, val skin: HandTapPoint, val radius: Float,
)

internal data class HandTapTargets(val normal: HandTapPoint, val pads: List<HandTapPad>) {
    companion object {
        fun from(side: WristSide, surface: HandTapSurface): HandTapTargets {
            val palmUp = surface.palmNormal.y >= 0f
            val face = if (palmUp) HandTapFace.PALM else HandTapFace.BACK
            val normal = if (palmUp) surface.palmNormal else surface.palmNormal * -1f
            val palm = surface.palm.center
            val separation = surface.middleBase?.let { (it - palm).length() }
            val pads = mutableListOf<HandTapPad>()
            fun add(index: Int, region: HandTapRegion, joint: HandTapJoint, radius: Float) {
                val skinRadius = joint.skinRadius(if (region == HandTapRegion.CENTER) .012f else .008f)
                pads += HandTapPad(index, HandTapSlot(side, face, region), joint.center + normal * skinRadius, radius)
            }
            add(0, HandTapRegion.CENTER, surface.palm, (separation?.times(.8f) ?: .024f).coerceIn(.018f, .033f))
            val wrist = surface.wrist
            val handLength = if (wrist != null && surface.middleBase != null) (surface.middleBase - wrist).length() else null
            if (wrist != null && handLength != null && handLength in 0.035f..0.135f && separation != null) {
                surface.fingers.forEachIndexed { i, joint ->
                    if (joint != null && (joint.center - wrist).length() > handLength + .012f &&
                        (joint.center - palm).planarLength(normal) > separation + .009f) {
                        add(i + 1, HandTapRegion.FINGERS, joint, .018f)
                    }
                }
            }
            return HandTapTargets(normal, pads)
        }
    }
}

internal data class HandTapReading(
    val stage: HandTapStage, val targets: HandTapTargets? = null, val sample: HandTapSample? = null,
    val padIndex: Int? = null,
)

internal data class HandTapSample(
    val slot: HandTapSlot, val depth: Float, val tip: HandTapPoint, val normal: HandTapPoint,
) {
    companion object {
        fun read(side: WristSide, surface: HandTapSurface?, tip: HandTapJoint?): HandTapReading {
            val targets = surface?.let { HandTapTargets.from(side, it) }
            if (targets == null || tip == null) return HandTapReading(HandTapStage.TRACKING, targets)
            val normal = targets.normal
            if (normal.y < .70f) return HandTapReading(HandTapStage.TILT, targets)
            var winner: HandTapPad? = null
            var nearest = Float.POSITIVE_INFINITY
            for (pad in targets.pads) {
                val distance = (tip.center - pad.skin).planarLength(normal)
                if (distance > pad.radius) continue
                if (winner != null && winner.slot.region != pad.slot.region)
                    return HandTapReading(HandTapStage.AIM, targets)
                if (distance < nearest) {
                    nearest = distance
                    winner = pad
                }
            }
            val pad = winner ?: return HandTapReading(HandTapStage.AIM, targets)
            val gap = (tip.center - pad.skin).dot(normal) - tip.skinRadius(.006f)
            if (gap !in -0.022f..0.090f) return HandTapReading(HandTapStage.DEPTH, targets)
            return HandTapReading(HandTapStage.APPROACH, targets, HandTapSample(pad.slot, gap, tip.center, normal), pad.index)
        }
    }
}

/** Every accepted tap has a tracked, same-region approach, contact and release. */
internal class HandTapRecognizer {
    private var slot: HandTapSlot? = null
    private var since = 0L
    private var lastFrame: Long? = null
    private var armedTip: HandTapPoint? = null
    private var contact: Pair<Long, HandTapPoint>? = null

    val stage get() = when {
        contact != null -> HandTapStage.CONTACT
        armedTip != null -> HandTapStage.ARMED
        else -> HandTapStage.APPROACH
    }

    fun owns(hit: HandTapSample) = armedTip != null && slot == hit.slot && hit.depth <= .037f

    fun reset() {
        slot = null
        lastFrame = null
        armedTip = null
        contact = null
    }

    fun sample(now: Long, hit: HandTapSample?): HandTapSlot? {
        if (hit == null || lastFrame?.let { now - it !in 0L..150L } == true) reset()
        if (hit == null) return null
        lastFrame = now
        if (slot != hit.slot) {
            slot = hit.slot
            since = now
            armedTip = null
            contact = null
        }
        val pressed = contact
        val initialTip = armedTip
        if (pressed != null) {
            val duration = now - pressed.first
            if (duration > 650L) reset()
            else if (hit.depth >= .022f) {
                reset()
                return hit.slot.takeIf { duration >= 35L && (hit.tip - pressed.second).dot(hit.normal) >= .011f }
            }
        } else if (initialTip != null) {
            if (hit.depth >= .037f) armedTip = hit.tip
            // Moving only the supporting hand toward a stationary finger cannot make contact.
            else if (hit.depth <= .007f && (initialTip - hit.tip).dot(hit.normal) >= .013f)
                contact = now to hit.tip
        } else {
            if (hit.depth < .028f) since = now
            else if (now - since >= 180L) armedTip = hit.tip
        }
        return null
    }
}
