package io.github.tinmachine.eidolon

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

internal data class AppFaultNotice(val title: String, val reason: String, val details: String, val timeMs: Long)

internal fun faultBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
}

internal fun faultDeviceMetrics(device: DeviceMetricsSnapshot, now: Long): String = buildString {
    append("Quest 空きRAM ")
    append(device.availableRam?.let(::faultBytes) ?: "未取得")
    if (device.sampledMs > 0) append("（検知の${(now - device.sampledMs).coerceAtLeast(0) / 1000}秒前の測定）")
    append("\nEidolon CPU ")
    val cpu = device.processCpu
    if (cpu.status == ProcessCpuStatus.AVAILABLE && cpu.percent != null && cpu.sampledMonotonicMs != null) {
        append(String.format(Locale.ROOT, "%.1f%%", cpu.percent))
        append("（1コア=100%、検知の${(now - cpu.sampledMonotonicMs).coerceAtLeast(0) / 1000}秒前の測定）")
    } else append("未取得")
}

/** One cursor per workspace; different readers of the same runtime must not announce a fault twice. */
internal class PoolFaultObserver {
    private data class Seen(val session: String, val nonce: String, val count: Long)
    private val seen = LinkedHashMap<Long, Seen>()

    @Synchronized fun read(runtime: Long, app: JSONObject?): Pair<String, String>? {
        val count = app?.optLong("pool_rejections") ?: return null
        if (count <= 0) return null
        val previous = seen[runtime]
        val session = app.optString("session")
        val nonce = app.optString("nonce")
        if (previous != null && previous.session == session && previous.nonce == nonce && count <= previous.count) return null
        val row = app.optJSONObject("last_pool_rejection") ?: return null
        val client = row.optJSONObject("client") ?: return null
        val total = row.optJSONObject("compositor") ?: return null
        val ceiling = row.optLong("limit_value", -1)
        val requested = row.optLong("requested_bytes", -1)
        val growth = row.optLong("additional_bytes", -1)
        val pools = client.optLong("pools", -1)
        val bytes = client.optLong("bytes", -1)
        val all = total.optLong("bytes", -1)
        if (minOf(ceiling, requested, growth, pools, bytes, all) < 0) return null
        val limit = when (row.optString("limit")) {
            "client_pool_count" -> "接続ごとのプール数（上限 ${ceiling}個）"
            "client_bytes" -> "接続ごとの共有メモリ（上限 ${faultBytes(ceiling)}）"
            "compositor_bytes" -> "コンポジター全体の共有メモリ（上限 ${faultBytes(ceiling)}）"
            else -> return null
        }
        val op = when (row.optString("operation")) {
            "create" -> "作成"
            "resize" -> "拡張"
            else -> return null
        }
        seen[runtime] = Seen(session, nonce, count)
        if (seen.size > 64) seen.remove(seen.keys.first())
        return "${limit}を超えるため、Eidolon が描画用メモリの${op}を拒否し、要求元の Wayland 接続を終了しました。" to
            "拒否直前の接続　${pools}プール・${faultBytes(bytes)}\nコンポジター合計　${faultBytes(all)}\n要求サイズ　${faultBytes(requested)}（追加 ${faultBytes(growth)}）"
    }
}

@Composable
internal fun AppFaultPanel(notice: AppFaultNotice, dismiss: () -> Unit) {
    key(notice) {
        Column(Modifier.fillMaxSize().background(Color(0xFF171C27)).padding(20.dp)) {
            Text(notice.title, color = Color(0xFFFFCE82), style = MaterialTheme.typography.titleLarge)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(notice.reason, color = Color.White)
                Text("検知時刻 " + DateFormat.getTimeInstance().format(Date(notice.timeMs)), color = Color.LightGray)
                Text(notice.details, color = Color.White)
            }
            Button(onClick = dismiss) { Text("閉じる") }
        }
    }
}
