package io.github.tinmachine.eidolon

import androidx.compose.ui.geometry.Size
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuestHudPresentationTest {
    @Test fun audioRibbonHeightChangesVerticallyAroundAFixedEllipse() {
        val size = Size(132f, 44f)
        val maxHeight = 18f
        var previous = 0f
        for (step in 0..AudioRibbonHistory.MAX_STEP) {
            val upper = audioRibbonEdge(size, maxHeight, step, lower = false)
            val lower = audioRibbonEdge(size, maxHeight, step, lower = true)
            for (edge in listOf(upper, lower)) {
                assertEquals(0f, edge.left, 0f)
                assertEquals(size.width, edge.right, 0f)
                assertEquals(size.height - maxHeight, edge.height, .001f)
            }
            assertEquals(size.height / 2f, (upper.center.y + lower.center.y) / 2f, .001f)
            val height = lower.top - upper.top
            assertTrue(height > previous)
            if (step == 0) assertEquals(1.62f, height, .001f)
            previous = height
        }
        assertEquals(maxHeight, previous, .001f)
    }

    @Test fun audioSectorsUseExactlyTwentyWidthsAndPeakOfTwoObservations() {
        val band = AudioRibbonHistory()
        val steps = (-60..0).map { db ->
            band.record(SoundLevel(db, true).strength, 0)
            band.record(SoundLevel(db, true).strength, 100)
            band.stepAtAge(-1)
        }
        assertEquals((0..19).toList(), steps.distinct())
        assertTrue(steps.zipWithNext().all { (a, b) -> a <= b })
        assertTrue(steps[-15 + 60] - steps[-41 + 60] >= 10)

        for (pair in listOf(listOf(.1f, 1f), listOf(1f, .1f))) {
            band.record(pair[0], 200)
            band.record(pair[1], 300)
            assertEquals(19, band.stepAtAge(-1))
            band.record(0f, 400)
            assertEquals(19, band.stepAtAge(0))
            band.record(0f, 500)
        }
    }

    @Test fun audioTapeRetainsOldestRemainderAsNewSectorEmergesAndFreezesOnPause() {
        val band = AudioRibbonHistory()
        band.record(1f, 0)
        assertEquals(.25f, band.fraction(50, true), 0f)
        assertEquals(.5f, band.fraction(5000, false), 0f)
        band.record(0f, 5000)
        assertEquals(.75f, band.fraction(5050, true), 0f)
        assertEquals(1f, band.fraction(9000, false), 0f)
        // 59 further pairs bring the loud first sector around to the recording head again.
        for (i in 0 until 118) band.record(.1f, 9100L + 100 * i)
        band.record(0f, 21000)
        assertEquals(19, band.stepAtAge(59))
        assertEquals(0, band.stepAtAge(-1))
        assertEquals(.5f, band.fraction(90000, false), 0f)
        band.record(0f, 90100)
        band.record(.4f, 90200)
        assertEquals(0, band.stepAtAge(0))
        assertTrue((0 until AudioRibbonHistory.SLOTS).none { band.stepAtAge(it) == 19 })
    }

    @Test fun liveTemperaturesIgnoreCachedSensorsAndUseNamedBattery() {
        val dump = """
            Cached temperatures:
                Temperature{mValue=99, mType=0, mName=cpu, mStatus=0}
            Current temperatures from HAL:
                Temperature{mValue=61.2, mType=0, mName=cpu-a, mStatus=0}
                Temperature{mValue=63.7, mType=0, mName=cpu-b, mStatus=0}
                Temperature{mValue=NaN, mType=1, mName=invalid, mStatus=0}
                Temperature{mValue=55.5, mType=1, mName=gpu-a, mStatus=0}
                Temperature{mValue=39.2, mType=2, mName=battery, mStatus=0}
                Temperature{mValue=51, mType=2, mName=other, mStatus=0}
        """.trimIndent()
        assertEquals(QuestTemperatures(63.7, 55.5, 39.2), QuestTemperatures.parse(dump.lineSequence()))
        assertEquals(QuestTemperatures(), QuestTemperatures.parse((dump + "\n*** SERVICE DUMP TIMEOUT").lineSequence()))
    }

    @Test fun soundLevelControlsWidthAndHoldsRotationAcrossShortGaps() {
        val gate = SoundGate()
        assertFalse(gate.sample(-90, 0).moving)
        assertEquals(.5f, gate.sample(-30, 100).strength, .001f)
        assertTrue(gate.sample(-60, 599).moving)
        assertFalse(gate.sample(-60, 600).moving)
        assertTrue(gate.sample(-18, 700).moving)
        assertEquals(1f, gate.sample(0, 800).strength, .001f)
        assertEquals(168f, MediaVolume(8, 15).sweep, .001f)
    }

    @Test fun alertStartsOnceUntilFreshSamplesConfirmRecovery() {
        val tracker = HudAlertTracker()
        val rule = HudRule(HudComparison.BELOW, 60.0, motionMs = 1000)
        fun at(fps: Double?, time: Long, now: Long = time) =
            tracker.sample(HudValue("", fps, time), rule, now)
        assertFalse(at(60.0, 1000).active)
        assertEquals(HudAlert(true, 2000), at(58.0, 2000))
        assertEquals(HudAlert(true, 2000), at(58.0, 2000, 2900))
        assertEquals(HudAlert(true, 2000), at(55.0, 3000))
        assertFalse(at(null, 3200).active)
        assertEquals(HudAlert(true, 2000), at(91.0, 4000))
        assertEquals(HudAlert(true, 2000), at(91.0, 4000, 7000))
        assertEquals(HudAlert(true, 2000), at(90.0, 5000))
        assertFalse(at(90.0, 6000).active)
        assertEquals(HudAlert(true, 7000), at(59.0, 7000))
    }

    @Test fun presetsUseExplicitBoundariesAndStaticBar() {
        val rings = HudTheme.builtin(HudPreset.RINGS)
        fun triggered(metric: HudMetric, value: Double): Boolean =
            rings.rules.getValue(metric).let { it.comparison.matches(value, it.threshold) }
        fun checkLoadRule(metric: HudMetric, belowMotion: Double, belowYellow: Double, yellow: Double) {
            val rule = rings.rules.getValue(metric)
            assertFalse(rule.shouldRotate(null))
            assertFalse(rule.shouldRotate(belowMotion))
            assertTrue(rule.shouldRotate(2.0))
            assertFalse(triggered(metric, 2.0))
            assertTrue(rule.shouldRotate(belowYellow))
            assertFalse(triggered(metric, belowYellow))
            assertTrue(rule.shouldRotate(yellow))
            assertTrue(triggered(metric, yellow))
            assertEquals(0xffffd75a.toInt(), rule.color)
        }
        checkLoadRule(HudMetric.REUSED_FRAMES, 1.0, 4.0, 5.0)
        checkLoadRule(HudMetric.CPU, 1.99, 2.49, 2.5)
        assertFalse(triggered(HudMetric.RAM, .5))
        assertTrue(triggered(HudMetric.RAM, .49))
        assertFalse(triggered(HudMetric.APP_SLOTS, 15.0))
        assertTrue(triggered(HudMetric.APP_SLOTS, 16.0))
        assertFalse(triggered(HudMetric.BATTERY, 21.0))
        assertTrue(triggered(HudMetric.BATTERY, 20.0))
        assertTrue(triggered(HudMetric.BATTERY, 19.0))
        assertEquals(0xffff6969.toInt(), rings.rules.getValue(HudMetric.BATTERY).color)
        assertEquals(0, rings.rules.getValue(HudMetric.BATTERY).motionMs)
        assertEquals(HudRingStack(strokeDp = 8f, ribbon = true), rings.ringStack)
        assertEquals(rings.ringStack, HudTheme.builtin(HudPreset.ALERTS).ringStack)
        assertEquals(listOf(.85f, -1.81f, 1.4f), rings.offset)
        assertTrue(HudTheme.builtin(HudPreset.BAR).rules.values.all { it.motionMs == 0 })
    }

    @Test fun warningPhasesAdvanceIndependentlyAndResumeAcrossPauses() {
        val cpu = HudRingPhase()
        val ram = HudRingPhase()
        cpu.start(1_000)
        ram.start(3_000)
        cpu.stop(4_000)
        assertEquals(90f, cpu.angleAt(20_000), .001f)
        assertEquals(150f, ram.angleAt(20_000), .001f)
        cpu.start(20_000)
        cpu.start(21_000)
        assertEquals(180f, cpu.angleAt(23_000), .001f)
        assertEquals(0f, cpu.angleAt(29_000), .001f)
        assertEquals(30f, cpu.angleAt(30_000), .001f)
    }

    @Test fun gaugesUseTheFullRibbonForAvailableCapacity() {
        assertEquals(315f, remainingHudArc(100.0, 100.0), 0f)
        assertEquals(63f, remainingHudArc(20.0, 100.0), .001f)
        assertEquals(0f, remainingHudArc(0.0, 100.0), 0f)
        assertEquals(302.6953f, QuestChildProcessUsage(20, 512).remainingArc, .001f)
        assertEquals(157.5f, QuestChildProcessUsage(256, 512).remainingArc, 0f)
        assertEquals(0f, QuestChildProcessUsage(512, 512).remainingArc, 0f)
        assertEquals(0f, QuestChildProcessUsage(513, 512).remainingArc, 0f)
        assertEquals(0f, QuestChildProcessUsage(0, 0).remainingArc, 0f)
    }

    @Test fun importedHudUsesItsOwnPlacementOrderRulesAndAppearance() {
        val custom = HudTheme.fromNative(JSONObject("""
            {"layout":"alerts","anchor":"head","ring_cap":"round","offset_m":[0.4,-0.5,1.4],
            "face_viewer":false,"normal_color":"#102030","scale":0.9,
            "metrics":["battery","fps"],"rules":{"fps":{
                "comparison":"below","threshold":72.0,"motion_ms":750,"color":"#FFAA00"}}}
        """.trimIndent()))!!
        assertEquals(HudLayout.ALERTS, custom.layout)
        assertEquals(listOf(.4f, -.5f, 1.4f), custom.offset)
        assertEquals(.9f, custom.scale)
        assertTrue(custom.followHead)
        assertFalse(custom.faceViewer)
        assertTrue(custom.roundedEnds)
        assertNull(custom.ringStack)
        assertEquals(0xff102030.toInt(), custom.normalColor)
        assertEquals(listOf(HudMetric.BATTERY, HudMetric.FPS), custom.metrics)
        assertEquals(mapOf(HudMetric.FPS to HudRule(HudComparison.BELOW, 72.0, 0xffffaa00.toInt(), 750)), custom.rules)
    }
    @Test fun importedHudCanSelectStackedRingsAndTuneTheirDimensions() {
        val config = JSONObject("""{"layout":"rings","anchor":"space","ring_cap":"flat",
            "ring_layout":"stacked","stack_width_dp":124,"stack_height_dp":42,"stack_stroke_dp":6}
        """.trimIndent())
        assertEquals(HudRingStack(124f, 42f, 6f), HudTheme.fromNative(config)?.ringStack)
        assertEquals(HudComparison.BELOW, HudTheme.fromNative(config)?.rules?.get(HudMetric.BATTERY)?.comparison)
        for (key in listOf("stack_width_dp", "stack_height_dp", "stack_stroke_dp")) config.remove(key)
        assertEquals(HudRingStack(), HudTheme.fromNative(config)?.ringStack)
        assertNull(HudTheme.fromNative(config.put("ring_layout", "inline"))?.ringStack)
    }

}
