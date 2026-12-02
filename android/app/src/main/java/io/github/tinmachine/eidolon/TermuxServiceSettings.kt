package io.github.tinmachine.eidolon

import android.app.Activity
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private const val TERMUX = "com.termux"
private const val SERVICE = "com.termux.app.TermuxService"
private const val DAY_MS = 24 * 60 * 60 * 1000L

internal data class ServiceTransition(val started: Boolean, val time: Long)

internal fun latestTermuxServiceTransition(
    previous: ServiceTransition?, type: Int, pkg: String?, component: String?, time: Long,
): ServiceTransition? {
    if (type == UsageEvents.Event.DEVICE_STARTUP || type == UsageEvents.Event.DEVICE_SHUTDOWN) return null
    if (pkg != TERMUX || component != SERVICE) return previous
    return when (type) {
        UsageEvents.Event.FOREGROUND_SERVICE_START -> ServiceTransition(true, time)
        UsageEvents.Event.FOREGROUND_SERVICE_STOP -> ServiceTransition(false, time)
        else -> previous
    }
}

private sealed interface ServiceHistory {
    object Loading : ServiceHistory
    object Missing : ServiceHistory
    object AccessRequired : ServiceHistory
    object Unavailable : ServiceHistory
    data class Observed(val latest: ServiceTransition?) : ServiceHistory
}

private fun readServiceHistory(context: Context): ServiceHistory {
    if (context.packageManager.getLaunchIntentForPackage(TERMUX) == null) return ServiceHistory.Missing
    val ops = context.getSystemService(AppOpsManager::class.java) ?: return ServiceHistory.Unavailable
    val usage = context.getSystemService(UsageStatsManager::class.java) ?: return ServiceHistory.Unavailable
    return try {
        val access = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        if (access != AppOpsManager.MODE_ALLOWED) return ServiceHistory.AccessRequired
        val now = System.currentTimeMillis()
        val begin = now - minOf(DAY_MS, SystemClock.elapsedRealtime())
        val events = usage.queryEvents(begin, now) ?: return ServiceHistory.Unavailable
        val event = UsageEvents.Event()
        var latest: ServiceTransition? = null
        while (events.getNextEvent(event)) {
            latest = latestTermuxServiceTransition(latest, event.eventType, event.packageName, event.className, event.timeStamp)
        }
        ServiceHistory.Observed(latest)
    } catch (_: SecurityException) {
        ServiceHistory.AccessRequired
    } catch (_: IllegalStateException) {
        ServiceHistory.Unavailable
    }
}

private fun openUsageAccess(activity: Activity): Boolean {
    val settings = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
    for (intent in listOf(Intent(settings).setData(Uri.fromParts("package", activity.packageName, null)), settings)) {
        try {
            activity.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // システムによっては一覧への入口のみを提供する。
        } catch (_: SecurityException) {
            // 個別画面が制限されている端末では一覧も試す。
        }
    }
    return false
}

@Composable
internal fun TermuxServiceSettings(activity: Activity, resumeCount: Int, openTermux: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    var settingsFailed by remember(resumeCount) { mutableStateOf(false) }
    var history by remember(resumeCount, refresh) { mutableStateOf<ServiceHistory>(ServiceHistory.Loading) }
    LaunchedEffect(resumeCount, refresh) {
        history = withContext(Dispatchers.IO) { readServiceHistory(activity.applicationContext) }
    }
    val message = when (val state = history) {
        ServiceHistory.Loading -> "状態を確認中…"
        ServiceHistory.Missing -> "Termux が見つかりません"
        ServiceHistory.AccessRequired -> "開始・停止の記録を見るには、Android の「使用状況へのアクセス」で Eidolon を許可してください。"
        ServiceHistory.Unavailable -> "Android の使用状況を取得できませんでした"
        is ServiceHistory.Observed -> state.latest?.let {
            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(it.time))
            "Android の最終記録　" + (if (it.started) "開始" else "停止") + "（$time）"
        } ?: "過去24時間の開始・停止記録がなく、現在の状態は不明です。"
    }
    Text("Termux のフォアグラウンドサービス", color = Color.White)
    Text(message, color = Color.White)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = openTermux, enabled = history != ServiceHistory.Missing) { Text("Termux を開いてサービスを開始") }
        Button(onClick = { refresh++ }) { Text("記録を更新") }
    }
    if (history == ServiceHistory.AccessRequired) {
        Button(onClick = { settingsFailed = !openUsageAccess(activity) }) { Text("使用状況へのアクセスを設定") }
        if (settingsFailed) Text("Android の使用状況設定を開けませんでした", color = Color.White)
    }
}
