package io.github.tinmachine.eidolon

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WindowMetricsTest {
    @Test fun sharedMemoryUsesTheWindowClientAndStaleSamplesAreHidden() {
        val window = JSONObject().put("window", "3").put("client_shm", JSONObject().put("bytes", 0).put("pools", 0))
        val sample = JSONObject().put("window", "3").put("scope", "shell_tree").put("cores", 1.5)
            .put("processes", 4).put("rss", 1048576).put("stale", false)
        val app = JSONObject().put("window_workloads", JSONArray().put(sample))
        fun label() = WindowMetrics.label(app, window)
        assertTrue(label().contains("1.50 コア"))
        assertTrue(label().contains("1.0 MiB   子 3"))
        sample.put("stale", true)
        assertTrue(label().contains("CPU  —"))
        assertTrue(label().contains("SHM  0.0 MiB   0 pools"))
        sample.put("stale", false).put("window", "4")
        assertTrue(label().contains("プロセス計測なし"))
        assertFalse(label().contains("1.50"))
    }
}
