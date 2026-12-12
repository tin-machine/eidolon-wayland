package io.github.tinmachine.eidolon

import android.content.SharedPreferences
import java.lang.reflect.Proxy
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
        middleFinger = HandTapJoint(HandTapPoint(0f, 0f, .082f), .008f),
    )

    private val away = HandTapPoint(-.12f, .045f, 0f)
    private val above = HandTapPoint(0f, .16f, 0f)
    private val middle = HandTapPoint(0f, .045f, 0f)
    private val untracked = HandTapReading.read(WristSide.RIGHT, null, null)

    private fun read(point: HandTapPoint?, surface: HandTapSurface = hand, side: WristSide = WristSide.LEFT) =
        HandTapReading.read(side, surface, point?.let { HandTapJoint(it, .006f) })

    private fun frame(point: HandTapPoint?, surface: HandTapSurface = hand, side: WristSide = WristSide.LEFT): HandTapHands {
        val reading = read(point, surface, side)
        return if (side.left) HandTapHands(reading, untracked) else HandTapHands(untracked, reading)
    }

    @Test fun ringsUseFaceColorsUntilTheSharedConfirmationFlash() {
        val beforeConfirmation = mutableSetOf<Int>()
        for (face in HandTapFace.entries) {
            val ready = HandTapInk.forPad(face, HandTapStage.AIM, selected = false, flashing = false)
            val hover = HandTapInk.forPad(face, HandTapStage.INSIDE, selected = true, flashing = false)
            val muted = HandTapInk.forPad(face, HandTapStage.PAUSED, selected = false, flashing = true)
            assertTrue(beforeConfirmation.add(ready.color))
            assertTrue(beforeConfirmation.add(hover.color))
            assertTrue(beforeConfirmation.add(muted.color))
            assertEquals(ready, HandTapInk.forPad(face, HandTapStage.INSIDE, selected = false, flashing = false))
            assertEquals(hover, HandTapInk.forPad(face, HandTapStage.INSIDE, selected = true, flashing = true))
            assertEquals(HandTapInk.SUCCESS, HandTapInk.forPad(face, HandTapStage.CONFIRMED, selected = true, flashing = true))
            assertEquals(HandTapInk.SUCCESS, HandTapInk.forPad(face, HandTapStage.AIM, selected = false, flashing = true))
        }
        assertFalse(HandTapInk.SUCCESS.color in beforeConfirmation)
    }

    @Test fun aSystemPoseCanBeThePassivePalmForTheOtherIndexOnEitherHand() {
        for (side in WristSide.entries) {
            val support = HandTapPose(hand, null, HandAimState(8))
            fun hands(point: HandTapPoint): HandTapHands {
                val pointer = HandTapPose(null, HandTapJoint(point, .006f), HandAimState(1))
                val active = HandTapReading.fromHands(side, support, pointer) { true }
                val status = HandTapHandStatus.from(active, support)
                assertEquals(HandTapFace.PALM, status.face)
                assertEquals(2, status.pads)
                assertTrue(status.reserved)
                return if (side.left) HandTapHands(active, untracked) else HandTapHands(untracked, active)
            }
            val recognizer = HandTapRecognizer()
            recognizer.update(0, hands(away))
            recognizer.update(25, hands(middle))
            assertEquals(center.copy(side = side), recognizer.update(50, hands(away))?.slot)
        }
    }

    @Test fun reservedInputOrMenuDuringACrossingKeepsTheGuideAndCancelsSelection() {
        for ((supportBits, pointerBits) in listOf(1 to 8, 1 to 16, 24 to 1, 10 to 1, 1 to 4)) {
            val recognizer = HandTapRecognizer()
            fun step(t: Long, point: HandTapPoint, s: Int, p: Int): HandTapPad? {
                val support = HandTapPose(hand, null, HandAimState(s))
                val pointer = HandTapPose(null, HandTapJoint(point, .006f), HandAimState(p))
                val reading = HandTapReading.fromHands(WristSide.LEFT, support, pointer) { true }
                assertEquals(2, reading.targets?.pads?.size)
                if (pointer.aim.reserved) assertEquals(HandTapStage.SYSTEM, reading.stage)
                return recognizer.update(t, HandTapHands(reading, untracked), support.aim.pausesTap || pointer.aim.pausesTap)
            }
            step(0, away, 1, 1)
            step(25, middle, 1, 1)
            assertEquals(center, recognizer.inside?.slot)
            assertNull(step(50, away, supportBits, pointerBits))
            assertNull(recognizer.inside)
            assertNull(step(75, away, 1, 1))
        }
    }

    @Test fun fingerAndCenterUseTheSameRingDiameter() {
        fun central(surface: HandTapSurface) = HandTapTargets.from(WristSide.RIGHT, surface).pads.first().radius * 2f
        assertEquals(.112f, central(hand), .00001f)
        assertEquals(.096f, central(hand.copy(middleBase = null)), .00001f)
        assertEquals(.072f, central(hand.copy(middleBase = middle * 0f)), .00001f)
        assertEquals(.132f, central(hand.copy(middleBase = above)), .00001f)
        val pads = HandTapTargets.from(WristSide.RIGHT, hand).pads
        assertEquals(listOf(0, 1), pads.map { it.index })
        assertEquals(pads.first().radius, pads.last().radius, .00001f)
        assertEquals(HandTapPoint(0f, .008f, .082f), pads.last().skin)
    }

    @Test fun ringSizeChangesTheTapBoundaryForBothRegions() {
        for (region in HandTapRegion.entries) {
            val slot = center.copy(region = region)
            val fullSize = HandTapTargets.from(WristSide.LEFT, hand).pads.single { it.slot == slot }
            val point = fullSize.skin + HandTapPoint(.045f, .03f, 0f)
            val tip = HandTapJoint(point, .006f)
            fun sized(percent: Int): Pair<HandTapReading, HandTapPad> {
                val reading = HandTapReading.read(WristSide.LEFT, hand, tip, ringSizePercent = percent)
                return reading to checkNotNull(reading.padMatching(fullSize))
            }

            val (smallReading, smallPad) = sized(60)
            val (largeReading, largePad) = sized(140)
            assertEquals(fullSize.radius * .6f, smallPad.radius, .00001f)
            assertEquals(fullSize.radius * 1.4f, largePad.radius, .00001f)
            assertFalse(smallReading.contains(smallPad))
            assertTrue(largeReading.contains(largePad))
        }
    }

    @Test fun allEightSlotsSelectWhenTheFingerPassesThroughWithoutWaitingOrTouching() {
        val keys = mutableSetOf<String>()
        for (side in WristSide.entries) for (face in HandTapFace.entries) for (region in HandTapRegion.entries) {
            val surface = hand.copy(palmNormal = if (face == HandTapFace.PALM) up else up * -1f)
            val z = if (region == HandTapRegion.CENTER) 0f else .082f
            val outside = HandTapPoint(0f, .16f, z)
            val inside = HandTapPoint(0f, .045f, z)
            val recognizer = HandTapRecognizer()
            assertNull(recognizer.update(0, frame(outside, surface, side)))
            assertNull(recognizer.update(25, frame(inside, surface, side)))
            val expected = HandTapSlot(side, face, region)
            assertEquals(expected, recognizer.inside?.slot)
            assertEquals(expected, recognizer.update(50, frame(outside, surface, side))?.slot)
            assertNull(recognizer.inside)
            assertNull(recognizer.update(75, frame(outside, surface, side)))
            assertTrue(keys.add(expected.key))
        }
        assertEquals(8, keys.size)
    }

    @Test fun sidewaysExitConfirmsExactlyOnceAndHoldingInsideHasNoDeadline() {
        val recognizer = HandTapRecognizer()
        recognizer.update(0, frame(away))
        for (t in 25L..1025L step 25L) assertNull(recognizer.update(t, frame(middle)))
        assertEquals(center, recognizer.update(1050, frame(away))?.slot)
        assertNull(recognizer.update(1075, frame(away)))
        recognizer.update(1100, frame(middle))
        assertEquals(center, recognizer.update(1125, frame(away))?.slot)
    }

    @Test fun lossPauseFaceChangeAndFrameGapsCannotMasqueradeAsAnExit() {
        fun interrupted(next: HandTapHands, gap: Long = 25, paused: Boolean = false) {
            val recognizer = HandTapRecognizer()
            recognizer.update(0, frame(away))
            recognizer.update(25, frame(middle))
            assertEquals(center, recognizer.inside?.slot)
            assertNull(recognizer.update(25 + gap, next, paused))
            assertNull(recognizer.inside)
            assertNull(recognizer.update(50 + gap, frame(away)))
        }
        interrupted(frame(null))
        interrupted(frame(away, hand.copy(palmNormal = HandTapPoint(1f, 0f, 0f))))
        interrupted(frame(away, hand.copy(palmNormal = up * -1f)))
        interrupted(frame(away), paused = true)
        interrupted(frame(away), gap = 151)
        val recognizer = HandTapRecognizer()
        recognizer.update(0, frame(middle))
        assertNull(recognizer.update(25, frame(away)))
        recognizer.update(50, frame(middle))
        recognizer.update(75, frame(null))
        recognizer.update(100, frame(middle))
        assertNull(recognizer.update(125, frame(away)))
    }

    @Test fun aFingerPadKeepsOwnershipInOverlapAndItsDisappearanceCancels() {
        val recognizer = HandTapRecognizer()
        val fingerCenter = HandTapPoint(0f, .045f, .082f)
        val overlap = HandTapPoint(0f, .045f, .05f)
        recognizer.update(0, frame(above))
        recognizer.update(25, frame(fingerCenter))
        assertEquals(1, recognizer.inside?.index)
        assertNull(recognizer.update(50, frame(overlap)))
        assertEquals(1, recognizer.inside?.index)
        val exit = recognizer.update(75, frame(middle))
        assertEquals(1, exit?.index)
        assertEquals(finger, exit?.slot)
        assertNull(recognizer.update(100, frame(away)))
        recognizer.update(125, frame(fingerCenter))
        val lost = hand.copy(middleFinger = null)
        assertNull(recognizer.update(150, frame(fingerCenter, lost)))
        assertNull(recognizer.inside)
        assertNull(recognizer.update(175, frame(away)))
    }

    @Test fun movingOnlyTheHandUnderAStationaryFingerDoesNotSelect() {
        val partial = hand.copy(wrist = null, middleBase = null, middleFinger = null)
        val moved = partial.copy(palm = hand.palm.copy(center = HandTapPoint(-.12f, 0f, 0f)))
        val recognizer = HandTapRecognizer()
        recognizer.update(0, frame(away, partial))
        recognizer.update(25, frame(away, moved))
        assertNull(recognizer.inside)
        assertNull(recognizer.update(50, frame(away, partial)))
        recognizer.update(75, frame(middle, partial))
        assertEquals(center, recognizer.inside?.slot)
        assertNull(recognizer.update(100, frame(middle, moved)))
    }

    @Test fun simultaneousEntriesOnBothHandsDoNotSelectEither() {
        val recognizer = HandTapRecognizer()
        fun both(p: HandTapPoint) = HandTapHands(read(p), read(p, side = WristSide.RIGHT))
        recognizer.update(0, both(away))
        assertNull(recognizer.update(25, both(middle)))
        assertTrue(recognizer.ambiguous)
        assertNull(recognizer.inside)
        assertNull(recognizer.update(50, both(away)))
    }

    @Test fun drawnRadiusAndDepthUseTheSameTrackedSkinOnATiltedSurface() {
        val normal = HandTapPoint(.6f, .8f, 0f)
        val surface = hand.copy(palmNormal = normal, palm = hand.palm.copy(radius = .025f))
        val pad = HandTapTargets.from(WristSide.RIGHT, surface).pads.first()
        assertEquals(.025f, (pad.skin - surface.palm.center).dot(normal), .00001f)
        fun at(edge: Float, depth: Float) = read(pad.skin + normal * (depth + .006f) + HandTapPoint(0f, 0f, -edge),
            surface, WristSide.RIGHT)
        assertTrue(at(pad.radius - .0001f, .089f).contains(pad))
        assertFalse(at(pad.radius + .0001f, .089f).contains(pad))
        assertEquals(HandTapStage.DEPTH, at(0f, .091f).stage)
        assertFalse(at(0f, -.023f).contains(pad))
    }

    @Test fun hiddenUnassignedPadsCannotInterceptAnOverlappingVisiblePad() {
        val recognizer = HandTapRecognizer()
        fun enabled(p: HandTapPoint) = HandTapHands(
            HandTapReading.read(WristSide.LEFT, hand, HandTapJoint(p, .006f)) { it == center }, untracked)
        val overlap = HandTapPoint(0f, .045f, .05f)
        val reading = enabled(overlap)
        assertEquals(listOf(0), reading.left.targets?.pads?.map { it.index })
        recognizer.update(0, enabled(above))
        recognizer.update(25, reading)
        assertEquals(center, recognizer.update(50, enabled(above))?.slot)
    }

    @Test fun missingJointsRemoveOnlyTheirOwnGuideAndMissingSurfaceRemovesAll() {
        val reading = read(null, hand.copy(middleFinger = null), WristSide.RIGHT)
        assertEquals(HandTapStage.TRACKING, reading.stage)
        assertEquals(listOf(0), reading.targets?.pads?.map { it.index })
        assertNull(untracked.targets)
        val curled = hand.copy(middleFinger = hand.palm)
        assertEquals(listOf(0), HandTapTargets.from(WristSide.RIGHT, curled).pads.map { it.index })
    }

    @Test fun angleUsesTheLineToTheViewerAtStraightDiagonalAndSidePositions() {
        val viewer = HandTapPoint(0f, 1.5f, 0f)
        val directions = listOf(
            HandTapPoint(0f, 0f, 1f),
            HandTapPoint(.6f, 0f, .8f),
            HandTapPoint(1f, 0f, 0f),
        )
        for (direction in directions) {
            val surface = hand.copy(palm = hand.palm.copy(center = viewer - direction), palmNormal = direction)
            for (face in HandTapFace.entries) {
                val normal = if (face == HandTapFace.PALM) direction else direction * -1f
                val facing = checkNotNull(HandTapFacing.measure(surface.copy(palmNormal = normal), viewer))
                assertEquals(face, facing.face)
                assertEquals(90.0, facing.degrees, .001)
            }
            assertEquals(0.0, checkNotNull(HandTapFacing.measure(surface.copy(palmNormal = up), viewer)).degrees, .001)
        }
    }

    @Test fun angularVisibilityHasHysteresisOnlyForTheSameTrackedFace() {
        val gate = HandTapVisibility()
        fun update(time: Long, angle: Double, face: HandTapFace = HandTapFace.PALM, threshold: Int = 70) =
            gate.update(time, HandTapFacing(face, angle), threshold)
        assertFalse(update(0, 70.0))
        assertTrue(update(25, 72.0))
        assertTrue(update(50, 67.0))
        assertFalse(update(75, 67.0, HandTapFace.BACK))
        assertTrue(update(100, 72.0, HandTapFace.BACK))
        assertFalse(update(125, 64.0, HandTapFace.BACK))
        assertTrue(update(150, 72.0))
        assertFalse(gate.update(175, null, 70))
        assertFalse(update(200, 67.0))
        assertTrue(update(225, 67.0, threshold = 60))
        assertFalse(update(400, 58.0, threshold = 60))
    }

    @Test fun faceTowardViewerCanPointDownAndHidingCancelsThePendingTap() {
        val listener = HandTapRecognizer()
        val down = up * -1f
        val surface = hand.copy(palmNormal = down)
        fun frame(point: HandTapPoint) = HandTapHands(
            HandTapReading.read(WristSide.LEFT, surface, HandTapJoint(point, .006f), HandTapFace.PALM),
            untracked,
        )
        val outside = above * -1f
        val inside = middle * -1f
        listener.update(0, frame(outside))
        listener.update(25, frame(inside))
        assertEquals(center, listener.inside?.slot)
        val hidden = HandTapReading(HandTapStage.FACING, null)
        assertNull(listener.update(50, HandTapHands(hidden, untracked)))
        assertNull(listener.inside)
        assertNull(listener.update(75, frame(inside)))
        assertNull(listener.update(100, frame(outside)))
        listener.update(125, frame(inside))
        assertEquals(center, listener.update(150, frame(outside))?.slot)
    }

    @Test fun iconMeshesSampleSeparateCellsForEachHandAndRegion() {
        for (side in WristSide.entries) for (region in HandTapRegion.entries) {
            val coordinates = HandTapIconCell(side, region).textureCoordinates()
            val expectedLeft = side.ordinal * .5f
            val expectedTop = region.ordinal * .5f
            for (vertex in coordinates.indices step 2) {
                val u = coordinates[vertex]
                val v = coordinates[vertex + 1]
                assertTrue(u > expectedLeft && u < expectedLeft + .5f)
                assertTrue(v > expectedTop && v < expectedTop + .5f)
            }
            assertTrue(coordinates[0] < coordinates[2])
            assertTrue(coordinates[1] < coordinates[5])
        }
    }

    @Test fun openingSettingsPreviewsByDefaultAndTapCannotLaunchUntilClosed() {
        val app = HandTapAssignment(LauncherSource.TERMUX, "termux-local", "terminal", false,
            "ターミナル", "builtin:terminal", "Termux")
        val preferences = handPreferences(mutableMapOf("hand_tap:${center.key}" to app.encode()))
        val launcher = HandTapLauncher(preferences, HandTapAssignments(preferences), debugLog = {})
        val launched = mutableListOf<HandTapSlot>()
        fun sample(now: Long, point: HandTapPoint) {
            val left = HandTapPose(hand, null, HandAimState(1))
            val right = HandTapPose(null, HandTapJoint(point, .006f), HandAimState(1))
            launcher.update(
                WristHandTracking.Pair(null, null, left, right),
                HandTapPoint(0f, .5f, 0f), now, busy = false,
                guide = { _, _, _, _ -> }, launch = { launched.add(it) },
            )
        }

        launcher.edit(true)
        assertTrue(launcher.previewing.value)
        assertEquals(100, launcher.ringSizePercent.value)
        sample(0, away)
        sample(25, middle)
        sample(50, away)
        assertEquals(center, launcher.confirmed.value)
        assertTrue(launched.isEmpty())
        sample(2_049, away)
        assertEquals(center, launcher.confirmed.value)
        sample(2_050, away)
        assertNull(launcher.confirmed.value)
        assertTrue(launched.isEmpty())

        launcher.edit(false)
        assertFalse(launcher.previewing.value)
        assertNull(launcher.confirmed.value)
        sample(2_075, away)
        sample(2_100, middle)
        sample(2_125, away)
        assertEquals(listOf(center), launched)
    }

    @Test fun removingARegistrationClearsItsSlotsOnBothHandsAndRejectsStaleDrops() {
        val old = LauncherSource("old-id", "Ubuntu Desktop", true)
        val replacement = LauncherSource("new-id", old.title, true)
        fun app(source: LauncherSource) = HandTapAssignment(source, source.profile, "same-app", false,
            "App", "", source.title)
        val backing = mutableMapOf<String, String>()
        val preferences = handPreferences(backing)
        val slots = HandTapAssignments(preferences)
        slots.updateConnections(setOf(old.profile, replacement.profile, LauncherSource.TERMUX.profile))
        val other = center.copy(side = WristSide.RIGHT, face = HandTapFace.BACK)
        val kept = mapOf(finger to app(replacement), other.copy(region = HandTapRegion.FINGERS) to app(LauncherSource.EIDOLON),
            center.copy(face = HandTapFace.BACK) to app(LauncherSource.TERMUX))
        for ((slot, value) in kept) assertTrue(slots.assign(slot, value))
        for (slot in listOf(center, other)) assertTrue(slots.assign(slot, app(old)))

        slots.updateConnections(null)
        assertEquals(5, slots.assignments.size)
        slots.updateConnections(setOf(replacement.profile, LauncherSource.TERMUX.profile))
        assertEquals(kept, slots.assignments)
        assertFalse(slots.assign(center, app(old)))
        val restored = HandTapAssignments(preferences)
        assertEquals(kept.keys, restored.assignments.keys)
        assertEquals(kept[finger]?.host, restored.assignments[finger]?.host)
    }

    @Test fun startupRemovesLegacyUbuntuSlotAfterSameNameHostWasRegistered() {
        val old = HandTapAssignment(LauncherSource.UBUNTU, "ubuntu:old-binding", "app", true, "App", "", "Ubuntu")
        val kept = HandTapAssignment(LauncherSource.TERMUX, "termux-local", "terminal", false, "Terminal", "", "Termux")
        val backing = mutableMapOf("hand_tap:${center.key}" to org.json.JSONObject(old.encode()).put("source", "UBUNTU").toString(),
            "hand_tap:${finger.key}" to org.json.JSONObject(kept.encode()).put("source", "TERMUX").toString())
        val before = backing.getValue("hand_tap:${finger.key}")
        val slots = HandTapAssignments(handPreferences(backing))
        assertEquals(2, slots.assignments.size)
        slots.updateConnections(setOf("new-ubuntu", LauncherSource.TERMUX.profile))
        assertEquals(mapOf("hand_tap:${finger.key}" to before), backing)
    }

    private fun handPreferences(strings: MutableMap<String, String>): SharedPreferences {
        val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "remove" -> { strings.remove(args[0]); proxy }
                "putString" -> { strings[args[0] as String] = args[1] as String; proxy }
                "apply" -> null
                else -> error("Unexpected edit: ${method.name}")
            }
        }
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getBoolean" -> if (args[0] == "hand_tap:enabled") true else args[1]
                "getInt" -> args[1]
                "getString" -> strings[args[0]] ?: args[1]
                "edit" -> editor
                else -> error("Unexpected preference call: ${method.name}")
            }
        } as SharedPreferences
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
