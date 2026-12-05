package io.github.tinmachine.eidolon

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LauncherCapacityTest {
    @Test fun twentiethAppHoldsItsSlotUntilItsOwnerReleasesIt() {
        // Primary Dolphin, independent Termux and eighteen numbered apps, including KWrite.
        val apps = (2..19).toMutableSet()
        fun snapshot() = LauncherCapacity.observe(1, true, true, true, true) { slot ->
            if (slot in apps) LauncherCapacity.Workspace.APP else LauncherCapacity.Workspace.FREE
        }
        val closing = snapshot()
        assertEquals(20, closing.used)
        for (host in listOf(LauncherSource.TERMUX, LauncherSource.UBUNTU)) assertNotNull(closing.refusal(host))
        assertNull(closing.nextWorkspace)

        apps.remove(8) // Only after nativeDestroy has accepted that owner's handle.
        val released = snapshot()
        assertEquals(19, released.used)
        assertTrue(9 in apps)
        for (host in listOf(LauncherSource.TERMUX, LauncherSource.UBUNTU)) assertNull(released.refusal(host))
        assertEquals(8, released.nextWorkspace)
        apps.add(checkNotNull(released.nextWorkspace))
        assertEquals(closing, snapshot())
    }

    @Test fun reservedBrowsingWorkspaceDoesNotCountAsAnApp() {
        // Termux primary reserves workspace 2 for Ubuntu. Its browsing connection can launch in place.
        val capacity = LauncherCapacity.observe(0, false, false, false, true) { slot ->
            if (slot == 2) LauncherCapacity.Workspace.BROWSING else LauncherCapacity.Workspace.APP
        }
        assertEquals(19, capacity.used)
        assertNull(capacity.nextWorkspace)
        assertNull(capacity.refusal(LauncherSource.UBUNTU))
        assertNotNull(capacity.refusal(LauncherSource.TERMUX))
        val empty = LauncherCapacity.observe(0, false, false, false, false) { LauncherCapacity.Workspace.FREE }
        assertEquals(3, empty.nextWorkspace)
    }

    @Test fun termuxRetrySkipsEveryPreviouslyRejectedWorkspaceForThisLaunch() {
        fun capacity(skipped: Set<Int> = emptySet()) =
            LauncherCapacity.observe(1, true, true, true, true, skipped) { slot ->
                if (slot == 3) LauncherCapacity.Workspace.APP else LauncherCapacity.Workspace.FREE
            }
        assertEquals(2, capacity().nextWorkspace)
        assertEquals(4, capacity(setOf(2)).nextWorkspace)
        assertEquals(5, capacity(setOf(2, 4)).nextWorkspace)
        val exhausted = capacity(LauncherCapacity.workspaces.toSet() - 3)
        assertEquals(3, exhausted.used)
        assertNull(exhausted.nextWorkspace)
        assertNotNull(exhausted.refusal(LauncherSource.TERMUX))
        assertEquals(2, capacity().nextWorkspace)
    }

    @Test fun termuxRetryCannotExceedCapacityOrUseTheReservedUbuntuWorkspace() {
        val skipped = setOf(3)
        val full = LauncherCapacity.observe(1, false, false, false, true, skipped) { slot ->
            if (slot == 2) LauncherCapacity.Workspace.FREE else LauncherCapacity.Workspace.APP
        }
        assertEquals(20, full.used)
        assertNull(full.nextWorkspace)
        val released = LauncherCapacity.observe(1, false, false, false, true, skipped) { slot ->
            if (slot in 2..4) LauncherCapacity.Workspace.FREE else LauncherCapacity.Workspace.APP
        }
        assertEquals(18, released.used)
        assertEquals(4, released.nextWorkspace)
    }

    @Test fun freshCatalogAfterTimeoutCanLaunchWhileItsInspectionJournalExists() {
        val report = JSONObject().put("session", "7").put("start_attempted", false)
            .put("terminal_observed", false).put("cleanup_pending", false)
            .put("transport", JSONObject().put("phase", "catalog"))
        val tx = JSONObject().put("state", "DesktopReady").put("session", "7").put("owned_connections", 1)
            .put("desktop_pending", true).put("desktop_v3_transport", report)
        val runtime = JSONObject().put("transport", tx)
            .put("app", JSONObject().put("state", "stopped").put("error", "APP_LAUNCH_TIMEOUT"))
            .put("reclamation", JSONObject().put("remote_cleanup_pending", true))
        assertTrue(LauncherCapacity.browsingLinuxCatalog(runtime))
        assertEquals(0, LauncherCapacity.linuxApps(runtime, false))
        assertFalse(LauncherCapacity.recoveryPending(runtime))
        assertEquals(1, LauncherCapacity.linuxApps(runtime, true))
        report.put("start_attempted", true)
        assertTrue(LauncherCapacity.recoveryPending(runtime))
        report.put("start_attempted", false).put("session", "6")
        assertFalse(LauncherCapacity.browsingLinuxCatalog(runtime))
        assertEquals(1, LauncherCapacity.linuxApps(runtime, false))
    }

    @Test fun primaryReservationLastsThroughLocalAndRemoteCleanup() {
        val primary = JSONObject()
        val app = JSONObject()
        val transport = JSONObject()
        primary.put("transport", transport)
        assertEquals(0, LauncherCapacity.linuxApps(primary, false))
        assertEquals(1, LauncherCapacity.linuxApps(primary, true))
        primary.put("app", app)
        for (state in listOf("preparing", "starting_remote", "running", "stopping")) {
            app.put("state", state)
            assertEquals(1, LauncherCapacity.linuxApps(primary, false))
        }
        app.put("state", "stopped")
        transport.put("desktop_pending", true)
        assertEquals(1, LauncherCapacity.linuxApps(primary, false))
        transport.put("desktop_pending", false)
        primary.put("desktop_v3_finalizer_pending", true)
        assertEquals(1, LauncherCapacity.linuxApps(primary, false))
        primary.put("desktop_v3_finalizer_pending", false)
        val reclamation = JSONObject()
        primary.put("reclamation", reclamation)
        for (key in listOf("local_cleanup_pending", "remote_cleanup_pending")) {
            reclamation.put(key, true)
            assertEquals(1, LauncherCapacity.linuxApps(primary, false))
            assertTrue(LauncherCapacity.appOccupiesRuntime(primary))
            reclamation.put(key, false)
        }
        assertEquals(0, LauncherCapacity.linuxApps(primary, false))
        primary.remove("app")
        reclamation.put("remote_cleanup_pending", true) // Initial journal scan on a browsing connection.
        assertFalse(LauncherCapacity.appOccupiesRuntime(primary))
    }

    @Test fun dialogsDoNotConsumeOrReleaseAPendingTerminalReservation() {
        val windows = JSONArray("""[{"window":"1"},{"window":"2"}]""")
        assertEquals(1, LauncherCapacity.terminalApps(null, true, null))
        assertEquals(3, LauncherCapacity.terminalApps(windows, true, setOf("1", "2")))
        windows.put(JSONObject("""{"window":"3","parent":"1"}"""))
        assertEquals(3, LauncherCapacity.terminalApps(windows, true, setOf("1", "2")))
        windows.put(JSONObject("""{"window":"4"}"""))
        assertEquals(3, LauncherCapacity.terminalApps(windows, true, setOf("1", "2")))
    }

    @Test fun recoveryCountsActualRetirementAndIgnoresResourcesOfAnActiveApp() {
        val reclamation = JSONObject().put("local_cleanup_pending", true).put("remote_cleanup_pending", true)
        val transport = JSONObject().put("state", "DesktopReady")
        val app = JSONObject().put("state", "running")
        val runtime = JSONObject().put("app", app).put("transport", transport).put("reclamation", reclamation)
        assertFalse(LauncherCapacity.recoveryPending(runtime))
        app.put("state", "stopping")
        assertTrue(LauncherCapacity.recoveryPending(runtime))
        app.put("state", "stopped")
        assertTrue(LauncherCapacity.recoveryPending(runtime))
        reclamation.put("local_cleanup_pending", false).put("remote_cleanup_pending", false)
        assertFalse(LauncherCapacity.recoveryPending(runtime))
        runtime.remove("app")
        transport.put("state", "CleanupPending")
        assertTrue(LauncherCapacity.recoveryPending(runtime))
        transport.put("state", "Recovering")
        assertTrue(LauncherCapacity.recoveryPending(runtime))
        transport.put("state", "DesktopReady")
        assertFalse(LauncherCapacity.recoveryPending(runtime))
    }
}
