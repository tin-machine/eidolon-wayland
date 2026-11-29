package io.github.tinmachine.eidolon

import kotlin.math.abs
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
    operator fun minus(other: HandTapPoint) = HandTapPoint(x - other.x, y - other.y, z - other.z)
    operator fun times(factor: Float) = HandTapPoint(x * factor, y * factor, z * factor)
    fun dot(other: HandTapPoint) = x * other.x + y * other.y + z * other.z
    fun length() = sqrt(dot(this))
    fun planarLength(normal: HandTapPoint) = (this - normal * dot(normal)).length()
}

internal data class HandTapSurface(
    val palm: HandTapPoint,
    val palmNormal: HandTapPoint,
    val wrist: HandTapPoint?,
    val middleBase: HandTapPoint?,
    val fingers: List<HandTapPoint>,
)

internal data class HandTapPose(val surface: HandTapSurface?, val tip: HandTapPoint?, val pinching: Boolean)

internal data class HandTapSample(val slot: HandTapSlot, val depth: Float, val tipHeight: Float) {
    companion object {
        fun from(side: WristSide, surface: HandTapSurface, tip: HandTapPoint): HandTapSample? {
            val flatness = surface.palmNormal.y
            if (abs(flatness) < .78f) return null
            val face = if (flatness > 0f) HandTapFace.PALM else HandTapFace.BACK
            val normal = surface.palmNormal * if (face == HandTapFace.PALM) 1f else -1f
            val wrist = surface.wrist
            val middleBase = surface.middleBase
            val handLength = if (wrist != null && middleBase != null) (middleBase - wrist).length() else null
            if (handLength != null && handLength !in 0.035f..0.135f) return null
            val separation = middleBase?.let { (it - surface.palm).length() }
            // Only finger slots need the supporting hand's finger joints and hand scale.
            val palmOffset = tip - surface.palm
            val fingers = if (wrist != null && handLength != null && separation != null) {
                surface.fingers.filter {
                    (it - wrist).length() > handLength + .012f &&
                        (it - surface.palm).planarLength(normal) > separation + .009f
                }
            } else emptyList()
            val fingerOffset = fingers.minByOrNull { (tip - it).planarLength(normal) }?.let { tip - it }
            val fingerDepth = fingerOffset?.takeIf { it.planarLength(normal) <= .018f }?.dot(normal)
            val palmDepth = palmOffset.takeIf {
                it.planarLength(normal) <= (separation?.times(.8f) ?: .024f).coerceIn(.018f, .033f)
            }?.dot(normal)
            val region = when {
                palmDepth != null && fingerDepth == null -> HandTapRegion.CENTER
                fingerDepth != null && palmDepth == null -> HandTapRegion.FINGERS
                else -> return null
            }
            val depth = palmDepth ?: checkNotNull(fingerDepth)
            return HandTapSample(HandTapSlot(side, face, region), depth, tip.y)
                .takeIf { depth in -0.018f..0.105f }
        }
    }
}

/** Every accepted tap has a tracked, same-region approach, contact and release. */
internal class HandTapRecognizer {
    private var slot: HandTapSlot? = null
    private var since = 0L
    private var lastFrame: Long? = null
    private var armedHeight: Float? = null
    private var contact: Pair<Long, Float>? = null

    fun owns(hit: HandTapSample) = armedHeight != null && slot == hit.slot && hit.depth <= .055f

    fun reset() {
        slot = null
        lastFrame = null
        armedHeight = null
        contact = null
    }

    fun sample(now: Long, hit: HandTapSample?): HandTapSlot? {
        if (hit == null || lastFrame?.let { now - it !in 0L..150L } == true) reset()
        if (hit == null) return null
        lastFrame = now
        if (slot != hit.slot) {
            slot = hit.slot
            since = now
            armedHeight = null
            contact = null
        }
        val pressed = contact
        val initialHeight = armedHeight
        if (pressed != null) {
            val duration = now - pressed.first
            if (duration > 650L) reset()
            else if (hit.depth >= .038f) {
                reset()
                return hit.slot.takeIf { duration >= 35L && hit.tipHeight - pressed.second >= .012f }
            }
        } else if (initialHeight != null) {
            if (hit.depth >= .055f) armedHeight = hit.tipHeight
            // Moving only the supporting hand toward a stationary finger cannot make contact.
            else if (hit.depth <= .019f && initialHeight - hit.tipHeight >= .015f)
                contact = now to hit.tipHeight
        } else {
            if (hit.depth < .045f) since = now
            else if (now - since >= 180L) armedHeight = hit.tipHeight
        }
        return null
    }
}
