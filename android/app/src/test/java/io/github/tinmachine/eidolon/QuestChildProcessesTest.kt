package io.github.tinmachine.eidolon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuestChildProcessesTest {
    @Test
    fun readsEffectiveLimitFromActivityManager() {
        val lines = sequenceOf(
            "ACTIVITY MANAGER SETTINGS (dumpsys activity settings) activity_manager_constants:",
            "  max_cached_processes=1024",
            "  max_phantom_processes=512",
        )
        assertEquals(512, QuestChildProcesses.parseLimit(lines))
        assertNull(QuestChildProcesses.parseLimit(sequenceOf("Permission Denial: missing DUMP")))
    }

    @Test
    fun countsOnlyActiveChildProcesses() {
        val lines = sequenceOf(
            "ACTIVITY MANAGER RUNNING PROCESSES (dumpsys activity processes)",
            "  All known processes:",
            "  *APP* UID 1000 ProcessRecord{example}",
            "  All Active App Child Processes:",
            "    proc #0: PhantomProcessRecord {example}",
            "      user #0 uid=10158 pid=123",
            "    proc #1: PhantomProcessRecord {example}",
            "  All Zombie App Child Processes:",
            "    proc #0: PhantomProcessRecord {example}",
            "  mHomeProcess: ProcessRecord{example}",
        )
        assertEquals(2, QuestChildProcesses.parseActiveCount(lines))
    }

    @Test
    fun distinguishesEmptyFromUnavailable() {
        val header = "ACTIVITY MANAGER RUNNING PROCESSES (dumpsys activity processes)"
        assertEquals(0, QuestChildProcesses.parseActiveCount(sequenceOf(header, "  All known processes:")))
        assertNull(QuestChildProcesses.parseActiveCount(sequenceOf("Permission Denial: missing DUMP")))
        assertNull(QuestChildProcesses.parseActiveCount(sequenceOf(header, "*** SERVICE 'activity' DUMP TIMEOUT (2000ms) EXPIRED ***")))
    }
}
