package io.github.tinmachine.eidolon

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowGroupsCliVisibilityTest {
    @Test
    fun visibleTargetRequiresTwoIndependentListsAndIgnoresDuplicateRows() {
        val gate = CliVisibilityReadGate("window-1", "7")
        val visible = JSONObject().put("id", "window-1").put("generation", "7").put("visible", true)
        val hidden = JSONObject().put("id", "window-1").put("generation", "7").put("visible", false)
        val duplicateRows = JSONArray().put(visible).put(JSONObject(visible.toString()))

        assertFalse(gate.observe(duplicateRows))
        assertFalse(gate.observe(JSONArray().put(hidden)))
        assertTrue(gate.observe(JSONArray().put(visible)))
    }

    @Test
    fun listsForOtherIdentityDoNotCount() {
        val gate = CliVisibilityReadGate("window-1", "7")
        val wrongId = JSONObject().put("id", "window-2").put("generation", "7").put("visible", true)
        val wrongGeneration = JSONObject().put("id", "window-1").put("generation", "8").put("visible", true)

        assertFalse(gate.observe(JSONArray().put(wrongId)))
        assertFalse(gate.observe(JSONArray().put(wrongGeneration)))
    }
}
