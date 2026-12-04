package io.github.tinmachine.eidolon

import kotlin.math.abs
import kotlin.math.asin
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

internal data class HandTapFacing(val face: HandTapFace, val degrees: Double) {
    companion object {
        fun measure(surface: HandTapSurface, viewer: HandTapPoint): HandTapFacing? {
            val towardViewer = viewer - surface.palm.center
            val length = towardViewer.length()
            if (!length.isFinite() || length < .001f) return null
            val facing = surface.palmNormal.dot(towardViewer) / length
            if (!facing.isFinite()) return null
            val face = if (facing >= 0f) HandTapFace.PALM else HandTapFace.BACK
            return HandTapFacing(face, Math.toDegrees(asin(abs(facing).coerceAtMost(1f).toDouble())))
        }
    }
}

internal const val DEFAULT_HAND_TAP_ANGLE = 70
internal val handTapAngleRange = 1..89
internal const val DEFAULT_HAND_TAP_RING_SIZE_PERCENT = 100
internal val handTapRingSizePercentRange = 60..140

/** A five-degree gap keeps a tracked ring visible through small movements near the threshold. */
internal class HandTapVisibility {
    private var face: HandTapFace? = null
    private var lastSample = 0L

    fun update(now: Long, facing: HandTapFacing?, threshold: Int): Boolean {
        val sameFace = facing?.face == face && now - lastSample in 0L..150L
        val hideBelow = (threshold - 5).coerceAtLeast(1)
        val visible = facing != null && if (sameFace) facing.degrees >= hideBelow else facing.degrees > threshold
        face = if (visible) facing.face else null
        lastSample = now
        return visible
    }

    fun reset() { face = null }
}

internal data class HandTapJoint(val center: HandTapPoint, val radius: Float) {
    fun skinRadius(fallback: Float) = radius.takeIf { it in 0.003f..0.033f } ?: fallback
}

internal data class HandTapSurface(
    val palm: HandTapJoint,
    val palmNormal: HandTapPoint,
    val wrist: HandTapPoint?,
    val middleBase: HandTapPoint?,
    val middleFinger: HandTapJoint?,
)

/** Bit layout shared with native/spatial-anchor/src/xr/hands.rs, slot 8 of each hand. */
@JvmInline
internal value class HandAimState(val bits: Int) {
    val valid get() = bits and 1 != 0
    val indexPinch get() = bits and 2 != 0
    val middlePinch get() = bits and 4 != 0
    val systemGesture get() = bits and 8 != 0
    val menuPressed get() = bits and 16 != 0
    val reserved get() = systemGesture || menuPressed
    val pausesTap get() = indexPinch || middlePinch || menuPressed
}

internal data class HandTapPose(val surface: HandTapSurface?, val tip: HandTapJoint?, val aim: HandAimState)

internal enum class HandTapStage(val label: String) {
    TRACKING("手の姿勢か反対側の指先が未追跡"),
    PAUSED("別の操作中"),
    SYSTEM("反対の手はQuestのシステム操作中"),
    TILT("手のひらか手の甲を上に向ける"),
    FACING("手のひらか手の甲を顔に向ける"),
    AIM("指先を指側か中央に合わせる"),
    DEPTH("指先を手の上に近づける"),
    AMBIGUOUS("片方の手を操作面にする"),
    START_OUTSIDE("一度指先を輪の外へ"),
    INSIDE("指先を輪の外へ出すと選択"),
    CONFIRMED("タップを確認"),
}

internal data class HandTapPad(
    val index: Int, val slot: HandTapSlot, val skin: HandTapPoint, val radius: Float,
) {
    fun contains(tip: HandTapJoint, normal: HandTapPoint): Boolean {
        val delta = tip.center - skin
        val gap = delta.dot(normal) - tip.skinRadius(.006f)
        return gap in -0.022f..0.090f && delta.planarLength(normal) <= radius
    }
}

internal data class HandTapTargets(val face: HandTapFace, val normal: HandTapPoint, val pads: List<HandTapPad>) {
    companion object {
        fun from(
            side: WristSide, surface: HandTapSurface,
            face: HandTapFace = if (surface.palmNormal.y >= 0f) HandTapFace.PALM else HandTapFace.BACK,
            ringSizePercent: Int = DEFAULT_HAND_TAP_RING_SIZE_PERCENT,
            show: (HandTapSlot) -> Boolean = { true },
        ): HandTapTargets {
            val normal = if (face == HandTapFace.PALM) surface.palmNormal else surface.palmNormal * -1f
            val palm = surface.palm.center
            val separation = surface.middleBase?.let { (it - palm).length() }
            val pads = mutableListOf<HandTapPad>()
            fun add(index: Int, region: HandTapRegion, joint: HandTapJoint, radius: Float) {
                val skinRadius = joint.skinRadius(if (region == HandTapRegion.CENTER) .012f else .008f)
                val slot = HandTapSlot(side, face, region)
                if (show(slot)) pads += HandTapPad(index, slot, joint.center + normal * skinRadius, radius)
            }
            val handRadius = (separation?.times(1.6f) ?: .048f).coerceIn(.036f, .066f)
            val radius = handRadius * (ringSizePercent.coerceIn(handTapRingSizePercentRange) / 100f)
            add(0, HandTapRegion.CENTER, surface.palm, radius)
            val wrist = surface.wrist
            val handLength = if (wrist != null && surface.middleBase != null) (surface.middleBase - wrist).length() else null
            val middle = surface.middleFinger
            if (wrist != null && middle != null && handLength != null &&
                handLength in 0.035f..0.135f && separation != null &&
                (middle.center - wrist).length() > handLength + .012f &&
                (middle.center - palm).planarLength(normal) > separation + .009f
            ) {
                add(1, HandTapRegion.FINGERS, middle, radius)
            }
            return HandTapTargets(face, normal, pads)
        }
    }
}

internal class HandTapReading(
    val stage: HandTapStage, val targets: HandTapTargets?, val tip: HandTapJoint? = null,
) {
    fun padMatching(pad: HandTapPad) = targets?.pads?.firstOrNull { it.index == pad.index && it.slot == pad.slot }

    fun contains(pad: HandTapPad) = tip != null && targets != null && pad.contains(tip, targets.normal)

    /** Check both observed poses so moving only the pad over a stationary finger cannot select it. */
    fun crossed(before: HandTapReading, pad: HandTapPad, entering: Boolean): Boolean {
        val oldPad = before.padMatching(pad) ?: return false
        val oldTip = before.tip ?: return false
        val newTip = tip ?: return false
        if (before.contains(oldPad) == entering || contains(pad) != entering) return false
        return pad.contains(oldTip, checkNotNull(targets).normal) != entering ||
            oldPad.contains(newTip, checkNotNull(before.targets).normal) == entering
    }

    fun enteredSince(before: HandTapReading): HandTapPad? {
        if (tip == null || targets == null) return null
        return targets.pads.filter { crossed(before, it, entering = true) }
            .minByOrNull { (tip.center - it.skin).planarLength(targets.normal) }
    }

    companion object {
        fun fromHands(
            side: WristSide, support: HandTapPose?, pointer: HandTapPose?,
            face: HandTapFace? = null, ringSizePercent: Int = DEFAULT_HAND_TAP_RING_SIZE_PERCENT,
            show: (HandTapSlot) -> Boolean,
        ): HandTapReading {
            // Only the opposite hand supplies input. A system pose can still supply surface geometry.
            val tip = pointer?.tip?.takeUnless { pointer.aim.reserved }
            val reading = read(side, support?.surface, tip, face, ringSizePercent, show)
            return if (pointer?.aim?.reserved == true) HandTapReading(HandTapStage.SYSTEM, reading.targets)
            else reading
        }

        fun read(
            side: WristSide, surface: HandTapSurface?, tip: HandTapJoint?,
            face: HandTapFace? = null, ringSizePercent: Int = DEFAULT_HAND_TAP_RING_SIZE_PERCENT,
            show: (HandTapSlot) -> Boolean = { true },
        ): HandTapReading {
            val targets = surface?.let { surface ->
                if (face == null) HandTapTargets.from(side, surface, ringSizePercent = ringSizePercent, show = show)
                else HandTapTargets.from(side, surface, face, ringSizePercent, show)
            }
            if (targets == null || tip == null) return HandTapReading(HandTapStage.TRACKING, targets)
            if (face == null && targets.normal.y < .70f) return HandTapReading(HandTapStage.TILT, targets)
            val stage = when {
                targets.pads.any { it.contains(tip, targets.normal) } -> HandTapStage.START_OUTSIDE
                targets.pads.any { (tip.center - it.skin).planarLength(targets.normal) <= it.radius } -> HandTapStage.DEPTH
                else -> HandTapStage.AIM
            }
            return HandTapReading(stage, targets, tip)
        }
    }
}

internal data class HandTapHands(val left: HandTapReading, val right: HandTapReading) {
    operator fun get(side: WristSide) = if (side.left) left else right
}

internal class HandTapRecognizer {
    var inside: HandTapPad? = null
        private set
    var ambiguous = false
        private set
    private var previous: HandTapHands? = null
    private var lastFrame = 0L

    fun reset() {
        inside = null
        previous = null
        ambiguous = false
    }

    /** Only a tracked outside → inside → outside crossing emits, once, on exit. */
    fun update(now: Long, hands: HandTapHands, paused: Boolean = false): HandTapPad? {
        if (now - lastFrame !in 0L..150L || paused) reset()
        if (paused) return null
        val before = previous
        previous = hands
        lastFrame = now
        ambiguous = false
        if (before == null) return null

        val owner = inside
        if (owner != null) {
            val side = owner.slot.side
            val current = hands[side]
            val pad = current.padMatching(owner)
            if (pad != null && current.contains(pad)) return null
            inside = null
            return pad?.takeIf { current.crossed(before[side], it, entering = false) }
        }

        val left = hands.left.enteredSince(before.left)
        val right = hands.right.enteredSince(before.right)
        ambiguous = left != null && right != null
        if (!ambiguous) inside = left ?: right
        return null
    }
}
