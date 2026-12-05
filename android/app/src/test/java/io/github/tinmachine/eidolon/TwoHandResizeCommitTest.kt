package io.github.tinmachine.eidolon

import com.meta.spatial.core.Pose
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoHandResizeCommitTest {
    private val key = InputWindowKey(1, "2", "3", "4", "5")
    private val original = TwoHandWindowResize.Window(key, Pose(),
        TwoHandWindowResize.Size(1000, 800, WindowPhysicalSize(1f, .8f)))

    private fun logical() = JSONObject().put("width", 1200).put("height", 900)
    private fun resize() = JSONObject().put("request", JSONObject().put("request_id", "12").put("target",
        JSONObject().put("session", "2").put("window", "3").put("scene", "4").put("generation", "5")))
        .put("phase", "adjusted").put("configured_serial", 21).put("acknowledged_serial", 22)
        .put("committed_serial", 23).put("committed_size", logical())
        .put("request_commit", JSONObject().put("serial", 22).put("size", logical()))
    private fun window(resize: JSONObject) = JSONObject().put("life", "Mapped").put("resize", resize)
        .put("frame", "15").put("logical_size", logical())
    private fun frame(seq: String) = JSONObject().put("content_size", logical()).put("content_frame", seq)

    @Test fun adjustedSizeWaitsForTheMatchingFrameAndThenThePhysicalReceipt() {
        val commit = TwoHandResizeCommit(original, "12", 10, 900)
        val resize = resize()
        val window = window(resize)
        assertEquals(TwoHandResizeCommit.Step.Wait, commit.observe(20, key, window, frame("14")))
        val desired = commit.observe(30, key, window, frame("15")) as TwoHandResizeCommit.Step.SetGeometry
        assertTrue(desired.size.near(WindowPhysicalSize(1.2f, .9f)))
        commit.geometrySubmitted("13")
        val sizing = JSONObject().put("size_command", "13")
        window.put("sizing", sizing)
        assertEquals(TwoHandResizeCommit.Step.Wait, commit.observe(40, key, window, frame("15")))
        resize.put("committed_serial", 24)
        sizing.put("applied_physical_size_m", JSONObject().put("width_m", 1.2).put("height_m", .9))
        assertEquals(TwoHandResizeCommit.Step.Complete, commit.observe(50, key, window, frame("16")))
    }

    @Test fun timeoutWrongGenerationAndNewOwnerCannotCommit() {
        assertEquals(TwoHandResizeCommit.Step.Cancel, TwoHandResizeCommit(original, "12", 10, 60)
            .observe(60, key, window(resize()), frame("16")))
        assertEquals(TwoHandResizeCommit.Step.Cancel, TwoHandResizeCommit(original, "12", 10, 60)
            .observe(20, key.copy(generation = "6"), window(resize()), frame("16")))
        val commit = TwoHandResizeCommit(original, "12", 10, 90)
        val resize = resize()
        assertEquals(TwoHandResizeCommit.Step.Wait, commit.observe(20, key, window(resize), frame("14")))
        val receipt = resize.remove("request_commit")
        assertEquals(TwoHandResizeCommit.Step.Wait, commit.observe(25, key, window(resize), frame("15")))
        resize.put("request_commit", receipt)
        resize.getJSONObject("request").put("request_id", "14")
        assertEquals(TwoHandResizeCommit.Step.Cancel, commit.observe(30, key, window(resize), frame("15")))
    }

    @Test fun replacementNeedsTheReleasedOldOwnerAndKeepsTheOriginalConfigureReceipt() {
        val commit = TwoHandResizeCommit(original, "12", 10, 90)
        val next = key.copy(generation = "6")
        assertEquals(false, commit.followReplacement(next, false))
        assertEquals(false, commit.followReplacement(next.copy(window = "8"), true))
        assertEquals(true, commit.followReplacement(next, true))
        assertEquals(false, commit.followReplacement(next.copy(generation = "7"), true))
        val step = commit.observe(30, next, window(resize()), frame("16")) as TwoHandResizeCommit.Step.SetGeometry
        assertTrue(step.size.near(WindowPhysicalSize(1.2f, .9f)))
    }
}
