package io.github.tinmachine.eidolon

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LauncherFailuresTest {
    @Test fun onlyObservedLiveFailuresNotifyOncePerCopy() {
        val labels = mutableListOf<String?>()
        val launches = LauncherFailures { label, _ -> labels.add(label) }
        val first = launches.begin("key", "Editor 1")
        val second = launches.begin("key", "Editor 2")
        val fault = AppFailure("終了コード 7", "child_returncode=7")
        launches.record(first, fault)
        launches.record(first, fault)
        launches.record(second, null)
        launches.finish(second)
        launches.record(second, fault)
        assertEquals(listOf("Editor 1"), labels)
    }

    @Test fun poolRejectionsReportThePreFailureUsageOncePerSession() {
        val observer = PoolFaultObserver()
        val app = JSONObject("""{"session":"s","nonce":"n","pool_rejections":1,
            "last_pool_rejection":{"limit":"client_pool_count","limit_value":64,"operation":"create",
            "requested_bytes":733184,"additional_bytes":733184,"client":{"pools":64,"bytes":2097152},
            "compositor":{"pools":65,"bytes":3145728}}}""")
        val (reason, readings) = requireNotNull(observer.read(1, app))
        assertTrue(reason.contains("64個"))
        assertTrue(readings.contains("64プール・2.0 MiB"))
        assertTrue(readings.contains("716.0 KiB"))
        assertNull(observer.read(1, app))
        assertNotNull(observer.read(1, app.put("nonce", "next")))
        assertNull(observer.read(2, app.put("pool_rejections", 0)))
    }

    @Test fun runningCopiesRemainIndependentAcrossHostsAndAttempts() {
        val launches = LauncherFailures()
        val ubuntu = launches.begin("ubuntu:editor")
        val termux = launches.begin("termux:editor")
        launches.running(ubuntu)
        val second = launches.begin("ubuntu:editor")
        assertEquals(LauncherRunState.Running, launches.runState("ubuntu:editor"))
        assertEquals(LauncherRunState.Starting, launches.runState("termux:editor"))
        launches.unconfirmed(ubuntu)
        assertEquals(LauncherRunState.Starting, launches.runState("ubuntu:editor"))
        launches.finish(second)
        assertEquals(LauncherRunState.Unknown, launches.runState("ubuntu:editor"))
        val retry = launches.begin("ubuntu:editor")
        launches.finish(retry)
        assertNull(launches.runState("ubuntu:editor"))
        launches.finish(termux)
        launches.running(termux)
        assertNull(launches.runState("termux:editor"))
    }

    @Test fun aDesktopEntryIdSelectsOnlyTheExactUbuntuRegistration() {
        val selected = LauncherEntry("1", "PDF Studio 2024", "", true, null, "pdfstudio2024.desktop")
        val old = selected.copy(id = "2", desktopId = "old-pdfstudio2024.desktop")
        val entries = listOf(selected, old)
        assertEquals(listOf(selected), entries.filter {
            it.matchesShelfQuery("pdfstudio2024.desktop", true, "Ubuntu", "Ubuntu")
        })
        assertEquals(entries, entries.filter { it.matchesShelfQuery("pdf studio", true, "Ubuntu", "Ubuntu") })
        assertFalse(selected.matchesShelfQuery("PDFstudio2024.desktop", true, "Ubuntu", "Ubuntu"))
        assertTrue(selected.copy(label = "Open foo.desktop").matchesShelfQuery("foo.desktop", false, "Termux", "Termux"))
    }

    @Test fun retryFollowsHostRecoveryAndCurrentCatalog() {
        val entry = LauncherEntry("app", "App", "", true, null)
        val ready = LauncherUi(connected = true)
        assertNull(retryWaitReason(ready, entry, "Ubuntu", null))
        val recovery = ready.copy(connected = false, busy = true, recoveryWait = "回収中")
        assertEquals("回収中", retryWaitReason(recovery, null, "Ubuntu", null))
        assertEquals("満杯", retryWaitReason(ready, entry, "Ubuntu", "満杯"))
        assertNotNull(retryWaitReason(ready.copy(connected = false), entry, "Ubuntu", null))
        assertNotNull(retryWaitReason(ready.copy(menuRefreshing = true), entry, "Ubuntu", null))
        assertNotNull(retryWaitReason(ready.copy(menuRefreshFailed = true), entry, "Ubuntu", null))
        assertNotNull(retryWaitReason(ready, null, "Ubuntu", null))
        assertNotNull(retryWaitReason(ready, entry.copy(available = false), "Ubuntu", null))
        assertNull(retryWaitReason(ready.copy(companionCleanup = true), entry, "Ubuntu", null))
    }

    @Test fun storedTimeoutExplainsWhichWindowWasMissing() {
        val old = AppFailure("旧メッセージ", "Ubuntu · Linux Desktop v3\nfirst_failure=APP_LAUNCH_TIMEOUT")
        assertTrue(old.displayReason().contains("Wayland"))
        assertEquals("別の原因", AppFailure("別の原因", "").displayReason())
    }

    private val nonce = "0123456789abcdef"
    private fun state(request: String? = null, reason: String = "natural", code: Int = -11): JSONObject {
        val launch = JSONObject().put("mode", "gui").put("terminal_id", "1").put("accepted", true).put("request_id", request)
        val receipt = JSONObject().put("nonce", nonce).put("session", "7").put("terminal_id", "1").put("request_id", request)
            .put("reason", reason).put("child_returncode", code)
        val remote = JSONObject().put("terminal_launches", JSONArray().put(launch)).put("gui_receipts", JSONArray().put(receipt))
        val tx = JSONObject().put("session", "7").put("app_forward", JSONObject().put("nonce", nonce).put("remote", remote))
        return JSONObject().put("transport", tx)
    }
    @Test fun receiptBelongsToOneLaunchEvenWhenTheHostAlsoHasCleanupPending() {
        val snapshot = state()
        snapshot.getJSONObject("transport").put("state", "CleanupPending")
        assertNull(TermuxAppObservation("7", nonce, "4").read(snapshot))
        assertNull(TermuxAppObservation("8", nonce, null).read(snapshot))
        assertNull(TermuxAppObservation("7", "fedcba9876543210", null).read(snapshot))
        val watch = TermuxAppObservation("7", nonce, null)
        val crash = watch.read(snapshot) as AppObservation.Failed
        assertTrue(crash.reason.contains("SIGSEGV"))
        assertTrue(crash.log.contains("child_returncode=-11"))
        assertEquals(watch.event(snapshot), crash.event)
        assertEquals(AppObservation.Cancelled, watch.read(state(reason = "cancel", code = -15)))
        assertEquals(AppObservation.Completed, watch.read(state(code = 0)))
    }

    @Test fun closingOnlyTheSelectedTerminalDoesNotKeepItsCardRunning() {
        val snapshot = state("47")
        val transport = snapshot.getJSONObject("transport").put("state", "Ready")
        val remote = transport.getJSONObject("app_forward").getJSONObject("remote")
        remote.remove("gui_receipts")
        remote.getJSONArray("terminal_launches").getJSONObject(0).put("mode", "terminal")
        val own = JSONObject().put("life", "Mapped").put("app_id", "io.github.tinmachine.eidolon.foot.t-$nonce-1")
        val other = JSONObject().put("life", "Mapped").put("app_id", "io.github.tinmachine.eidolon.foot.t-$nonce-2")
        val app = JSONObject().put("session", "7").put("nonce", nonce).put("windows", JSONArray().put(own).put(other))
        snapshot.put("app", app)
        val watch = TermuxAppObservation("7", nonce, "47")
        assertEquals(AppObservation.Displayed, watch.read(snapshot))
        app.put("windows", JSONArray().put(other))
        transport.put("state", "Failed")
        assertNull(watch.read(snapshot))
        transport.put("state", "Ready")
        assertEquals(AppObservation.Completed, watch.read(snapshot))
    }

    @Test fun aHelperWindowDoesNotClearTheWarning() {
        val snapshot = state("47")
        val remote = snapshot.getJSONObject("transport").getJSONObject("app_forward").getJSONObject("remote")
        remote.remove("gui_receipts")
        val window = JSONObject().put("life", "Mapped").put("app_id", "io.github.tinmachine.eidolon.foot.t-$nonce-1")
        snapshot.put("app", JSONObject().put("session", "7").put("nonce", nonce).put("windows", JSONArray().put(window)))
        val watch = TermuxAppObservation("7", nonce, "47")
        assertNull(watch.read(snapshot))
        window.put("app_id", "io.github.tinmachine.eidolon.gui.g-$nonce-1")
        assertEquals(AppObservation.Displayed, watch.read(snapshot))
    }

    @Test fun ubuntuEarlyExitIsScopedAndDoesNotInventAnExitCode() {
        val history = LauncherFailures()
        val attempt = history.begin("one-app")
        val observation = LinuxAppObservation("7", "43", attempt)
        val report = JSONObject().put("session", "7").put("launch_request", "42")
            .put("terminal_observed", true).put("terminal_reason", "process_exited")
        val snapshot = JSONObject().put("transport", JSONObject().put("session", "7").put("desktop_v3_transport", report))
        assertFalse(observation.read(1, snapshot, history))
        assertNull(history.reason(attempt.key))
        report.put("launch_request", "43").put("terminal_reason", "stop")
        assertTrue(observation.read(1, snapshot, history))
        assertNull(history.reason(attempt.key))
        report.put("terminal_reason", "process_exited")
        assertTrue(observation.read(1, snapshot, history))
        assertTrue(history.reason(attempt.key)!!.log.contains("process_exited"))
    }

    @Test fun olderCopiesCannotOverwriteNewerLaunchesOrOtherCards() {
        val history = LauncherFailures()
        val reason = AppFailure("終了", "child_returncode=2")
        val first = history.begin("termux:first")
        val other = history.begin("termux:other")
        history.record(first, reason)
        val retry = history.begin(first.key)
        assertEquals(reason, history.reason(first.key))
        history.record(retry, null)
        history.finish(retry)
        history.record(first, reason)
        history.record(other, reason)
        assertNull(history.reason(first.key))
        assertEquals(reason, history.reason(other.key))
        assertEquals(reason, AppFailure.decode(reason.encode()))
    }
}
