package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class InputStatusTest {
    private val ready=InputConditions(true,true,true,"Ready",false,1,true,true,"2")
    @Test fun termuxWindowOnASecondConnectionShowsItsOwnFocusAndReadiness() {
        val primary = JSONObject("""{"state":"Ready","activity_visible":true,"xr_state":"FOCUSED","transport":{"state":"Idle"},"app":null}""")
        val termux = JSONObject(primary.toString()).put("app", JSONObject("""{"windows":[{"window":"1"}]}"""))
        termux.getJSONObject("transport").put("state", "Ready").put("profile_id", "termux-local")
        val device = InputConditions(keyboards = 1)
        fun badge(runtime: JSONObject, targetReady: Boolean, focus: String?): WindowMode {
            val c = device.forRuntime(runtime, targetReady, focus)
            return WindowMode.from(c.targetReady, c.visible, c.editing, null, InputStatus.from(c).reason, c.focusedWindow != null)
        }
        assertEquals(WindowMode.PAUSED, badge(primary, false, null))
        assertEquals(WindowMode.SELECT, badge(termux, true, null))
        assertEquals(WindowMode.RAW, badge(termux, true, "1"))
        assertEquals(WindowMode.PREPARING, badge(termux, false, null))
    }
    @Test fun overlappingReasonsFollowReadinessBeforeModeAndDevice() {
        assertEquals("READY",InputStatus.from(ready).reason)
        assertEquals("BACKGROUND",InputStatus.from(ready.copy(xrFocused=false,editing=true,keyboards=0)).reason)
        assertEquals("DISCONNECTED",InputStatus.from(ready.copy(transport="Failed",editing=true)).reason)
        assertEquals("EDITING",InputStatus.from(ready.copy(editing=true,keyboards=0)).reason)
        assertEquals(InputStatus.Action.FINISH_EDITING,InputStatus.from(ready.copy(editing=true)).action)
    }
    @Test fun removedKeyboardOrTargetCannotAppearReadyAndUnknownIsNotDisconnected() {
        assertEquals("NO_KEYBOARD",InputStatus.from(ready.copy(keyboards=0)).reason)
        assertEquals("DEVICE_UNKNOWN",InputStatus.from(ready.copy(keyboards=null)).reason)
        assertEquals("TARGET_NOT_READY",InputStatus.from(ready.copy(targetReady=false)).reason)
        assertEquals(InputStatus.Action.FOCUS,InputStatus.from(ready.copy(focusedWindow=null)).action)
        assertEquals(InputStatus.Action.OPEN,InputStatus.from(ready.copy(hasWindows=false,focusedWindow=null)).action)
        assertTrue(InputStatus.from(ready).message.contains("窓 2"))
    }
    @Test fun linuxDesktopNeedsAnInspectedConnectionAndTheExistingMappedTargetGate() {
        val linux=ready.copy(transport="DesktopReady",linuxDesktop=true)
        assertEquals("READY",InputStatus.from(linux).reason)
        assertEquals("APP_INSPECTION_REQUIRED",InputStatus.from(linux.copy(transport="ProbeReady")).reason)
        assertEquals("CLEANUP_PENDING",InputStatus.from(linux.copy(transport="CleanupPending")).reason)
        assertEquals("TARGET_NOT_READY",InputStatus.from(linux.copy(targetReady=false)).reason)
        assertEquals("BACKGROUND",InputStatus.from(linux.copy(visible=false)).reason)
        assertTrue(InputStatus.from(linux.copy(hasWindows=false)).message.contains("GTKデモ"))
    }
}
