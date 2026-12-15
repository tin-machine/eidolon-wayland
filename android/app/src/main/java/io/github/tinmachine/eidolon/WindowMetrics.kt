package io.github.tinmachine.eidolon

import java.util.Locale
import org.json.JSONObject

internal object WindowMetrics {
    fun label(app: JSONObject, window: JSONObject): String {
        val rows = app.optJSONArray("window_workloads")
        val row = (0 until (rows?.length() ?: 0)).firstNotNullOfOrNull { i ->
            rows?.optJSONObject(i)?.takeIf { it.optString("window") == window.optString("window") }
        }
        val sample = row?.takeUnless { it.optBoolean("stale", true) }
        val scope = when (row?.optString("scope")) {
            "tmux_session" -> "tmux セッション合計"
            "shell_tree" -> "シェルツリー合計"
            else -> "プロセス計測なし"
        }
        fun number(data: JSONObject?, key: String) = data?.opt(key) as? Number
        fun mib(bytes: Number?) = bytes?.let { String.format(Locale.ROOT, "%.1f MiB", it.toDouble() / 1048576) } ?: "—"
        val cpu = number(sample, "cores")?.let { String.format(Locale.ROOT, "%.2f コア", it.toDouble()) } ?: "—"
        val shm = window.optJSONObject("client_shm")
        val processes = number(sample, "processes")
        val count = if (row?.optString("scope") == "shell_tree")
            "子 " + (processes?.let { (it.toInt() - 1).coerceAtLeast(0) } ?: "—")
        else "プロセス " + (processes ?: "—")
        return listOf(scope, "CPU  $cpu", "RSS  " + mib(number(sample, "rss")) + "   " + count,
            "Wayland 接続共有", "SHM  " + mib(number(shm, "bytes")) + "   " + (number(shm, "pools") ?: "—") + " pools").joinToString("\n")
    }
}
