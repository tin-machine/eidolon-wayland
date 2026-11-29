package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandTapTest {
    private val center = HandTapSlot(WristSide.LEFT, HandTapFace.PALM, HandTapRegion.CENTER)
    private val finger = center.copy(region = HandTapRegion.FINGERS)
    private val up = HandTapPoint(0f, 1f, 0f)
    private val hand = HandTapSurface(
        palm = HandTapJoint(HandTapPoint(0f, 0f, 0f), .012f), palmNormal = up,
        wrist = HandTapPoint(0f, 0f, -.04f), middleBase = HandTapPoint(0f, 0f, .035f),
        fingers = listOf(HandTapPoint(-.018f, 0f, .07f), HandTapPoint(0f, 0f, .082f),
            HandTapPoint(.018f, 0f, .07f)).map { HandTapJoint(it, .008f) },
    )

    @Test fun bothHandsHaveFourDistinctSlotsWithASeparatePalmAndFingerRegion() {
        val keys = mutableSetOf<String>()
        for (side in WristSide.entries) for (face in HandTapFace.entries) for (region in HandTapRegion.entries) {
            val z = if (region == HandTapRegion.CENTER) 0f else .082f
            val normal = if (face == HandTapFace.PALM) up else up * -1f
            val sample = at(side, hand.copy(palmNormal = normal), HandTapPoint(0f, .013f, z))
            val expected = HandTapSlot(side, face, region)
            assertEquals(expected, sample?.slot)
            assertTrue(keys.add(expected.key))
        }
        assertEquals(8, keys.size)
        assertNull(at(center.side, hand.copy(palmNormal = HandTapPoint(1f, 0f, 0f)),
            HandTapPoint(0f, .01f, 0f)))
        assertNull(at(center.side, hand, HandTapPoint(0f, .01f, .045f)))
        assertNull(at(center.side, hand, HandTapPoint(0f, -.05f, 0f)))
    }

    @Test fun aTrackedPalmWorksEvenWithMissingFingerAndWristJoints() {
        val partial = hand.copy(wrist = null, middleBase = null, fingers = emptyList())
        assertEquals(center, at(center.side, partial, HandTapPoint(0f, .013f, 0f))?.slot)
        assertNull(at(center.side, partial, HandTapPoint(0f, .013f, .082f)))
        val remainingFinger = hand.copy(fingers = listOf(hand.fingers[1]))
        assertEquals(finger, at(center.side, remainingFinger, HandTapPoint(0f, .013f, .082f))?.slot)
    }

    private fun at(side: WristSide, surface: HandTapSurface, tip: HandTapPoint) =
        HandTapSample.read(side, surface, HandTapJoint(tip, .006f)).sample

    @Test fun thickPalmsAreComparedAtTheSkinOnBothHands() {
        for (side in WristSide.entries) {
            val surface = hand.copy(palm = hand.palm.copy(radius = .025f))
            val tip = HandTapJoint(HandTapPoint(0f, .035f, 0f), .008f)
            val reading = HandTapSample.read(side, surface, tip)
            assertEquals(side, reading.sample?.slot?.side)
            assertEquals(.002f, checkNotNull(reading.sample).depth, .00001f)
        }
    }

    @Test fun tappingATiltedSurfaceMeasuresMotionAlongItsNormal() {
        val recognizer = HandTapRecognizer()
        val normal = HandTapPoint(.70f, .7141428f, 0f)
        val tangent = HandTapPoint(-normal.y, normal.x, 0f)
        fun sample(gap: Float, tangentOffset: Float) = HandTapSample(
            center.copy(side = WristSide.RIGHT), gap,
            normal * gap - tangent * tangentOffset, normal,
        )
        for (t in listOf(0L, 70L, 140L, 210L)) {
            assertNull(recognizer.sample(t, sample(.040f, 0f)))
        }
        // A diagonal approach and retreat can each have almost zero change in world Y.
        assertNull(recognizer.sample(245L, sample(.004f, -.037f)))
        assertEquals(HandTapStage.CONTACT, recognizer.stage)
        assertEquals(WristSide.RIGHT, recognizer.sample(310L, sample(.030f, -.010f))?.side)
    }

    @Test fun recognitionExplainsWhereTheCandidateWasRejected() {
        val tap = HandTapJoint(HandTapPoint(0f, .045f, 0f), .006f)
        assertEquals(HandTapStage.TRACKING, HandTapSample.read(center.side, hand, null).stage)
        assertEquals(HandTapStage.TILT, HandTapSample.read(center.side,
            hand.copy(palmNormal = HandTapPoint(1f, 0f, 0f)), tap).stage)
        assertEquals(HandTapStage.AIM, HandTapSample.read(center.side, hand,
            tap.copy(center = HandTapPoint(.1f, .045f, 0f))).stage)
        assertEquals(HandTapStage.DEPTH, HandTapSample.read(center.side, hand,
            tap.copy(center = HandTapPoint(0f, .2f, 0f))).stage)
    }

    @Test fun everyVisiblePadHasTheSameCenterRadiusAndFaceAsTheTouchDetector() {
        for (side in WristSide.entries) for (face in HandTapFace.entries) {
            val normal = HandTapPoint(.6f, .8f, 0f)
            val surface = hand.copy(palmNormal = if (face == HandTapFace.PALM) normal else normal * -1f)
            val targets = checkNotNull(HandTapSample.read(side, surface, null).targets)
            assertEquals(listOf(0, 1, 2, 3), targets.pads.map { it.index })
            for (pad in targets.pads) {
                val joint = if (pad.index == 0) hand.palm else checkNotNull(hand.fingers[pad.index - 1])
                assertEquals(joint.radius, (pad.skin - joint.center).dot(normal), .00001f)
                val tip = HandTapJoint(pad.skin + normal * .006f, .006f)
                val hit = HandTapSample.read(side, surface, tip)
                assertEquals(HandTapSlot(side, face, pad.slot.region), hit.sample?.slot)
                assertEquals(pad.index, hit.padIndex)
                assertEquals(0f, checkNotNull(hit.sample).depth, .00001f)
            }
            val pad = targets.pads.first()
            fun atOffset(offset: Float) = HandTapSample.read(side, surface, HandTapJoint(
                pad.skin + normal * .006f + HandTapPoint(0f, 0f, -offset), .006f))
            assertEquals(pad.index, atOffset(pad.radius - .0001f).padIndex)
            assertNull(atOffset(pad.radius + .0001f).padIndex)
        }
    }

    @Test fun missingJointsRemoveOnlyTheirOwnGuideAndMissingSurfaceRemovesAll() {
        val surface = hand.copy(fingers = listOf(null, hand.fingers[1], null))
        val reading = HandTapSample.read(WristSide.RIGHT, surface, null)
        assertEquals(HandTapStage.TRACKING, reading.stage)
        assertEquals(listOf(0, 2), reading.targets?.pads?.map { it.index })
        assertNull(HandTapSample.read(WristSide.RIGHT, null, hand.palm).targets)
        val curled = hand.copy(fingers = listOf(hand.palm, null, null))
        assertEquals(listOf(0), HandTapTargets.from(WristSide.RIGHT, curled).pads.map { it.index })
    }

    private fun hit(slot: HandTapSlot, depth: Float, tipHeight: Float = depth) =
        HandTapSample(slot, depth - .018f, HandTapPoint(0f, tipHeight, 0f), up)

    private fun arm(recognizer: HandTapRecognizer) {
        for (time in listOf(0L, 70L, 140L, 210L)) {
            assertNull(recognizer.sample(time, hit(center, .07f)))
        }
    }

    @Test fun onlyReleaseAfterTrackedContactEmitsAndHoldingCannotRepeat() {
        val recognizer = HandTapRecognizer()
        arm(recognizer)
        assertTrue(recognizer.owns(hit(center, .036f)))
        assertFalse(recognizer.owns(hit(finger, .036f)))
        assertNull(recognizer.sample(245L, hit(center, .013f)))
        assertNull(recognizer.sample(300L, hit(center, .012f)))
        assertNull(recognizer.sample(355L, hit(center, .021f)))
        assertEquals(center, recognizer.sample(405L, hit(center, .047f)))
        assertNull(recognizer.sample(455L, hit(center, .013f)))
        assertNull(recognizer.sample(505L, hit(center, .048f)))
    }

    @Test fun trackingLossGapOrMovingToAnotherSlotDoesNotCountAsRelease() {
        val recognizer = HandTapRecognizer()
        val cancellation = listOf(null, hit(finger, .04f), hit(center.copy(face = HandTapFace.BACK), .04f))
        for (sample in cancellation) {
            recognizer.reset()
            arm(recognizer)
            assertNull(recognizer.sample(250L, hit(center, .01f)))
            assertNull(recognizer.sample(315L, sample))
            assertNull(recognizer.sample(370L, hit(center, .041f)))
        }
        recognizer.reset()
        arm(recognizer)
        assertNull(recognizer.sample(255L, hit(center, .01f)))
        assertNull(recognizer.sample(435L, hit(center, .045f)))
    }

    @Test fun handTurnTouchWithoutApproachAndLongHoldNeverLaunch() {
        val recognizer = HandTapRecognizer()
        for (time in listOf(0L, 75L, 150L, 225L)) {
            assertNull(recognizer.sample(time, hit(center.copy(face = HandTapFace.BACK), .01f)))
        }
        assertNull(recognizer.sample(300L, hit(center, .047f)))
        recognizer.reset()
        arm(recognizer)
        for (time in 250L..950L step 70) assertNull(recognizer.sample(time, hit(center, .01f)))
        assertNull(recognizer.sample(1000L, hit(center, .06f)))
    }

    @Test fun movingTheSupportingHandAloneCannotTriggerATap() {
        val recognizer = HandTapRecognizer()
        arm(recognizer)
        assertNull(recognizer.sample(260L, hit(center, .012f, tipHeight = .07f)))
        assertNull(recognizer.sample(325L, hit(center, .015f, tipHeight = .07f)))
        assertNull(recognizer.sample(390L, hit(center, .05f, tipHeight = .07f)))
    }

    @Test fun assignmentRetainsStableDesktopIdentityAndHost() {
        val saved = HandTapAssignment(LauncherSource.UBUNTU, "ubuntu:host-a", "org.example.App.desktop",
            true, "An app", "example", "Ubuntu desktop")
        val restored = checkNotNull(HandTapAssignment.decode(saved.encode()))
        assertEquals(saved.host, restored.host)
        assertEquals(saved.source, restored.source)
        assertEquals(saved.label, restored.label)
        assertTrue(restored.matches(LauncherEntry("new-generation", "Renamed", "example", true, null,
            "org.example.App.desktop")))
        assertFalse(restored.matches(LauncherEntry("same-name", "An app", "example", true, null,
            "other.desktop")))
        assertNull(HandTapAssignment.decode("invalid"))
    }
}
