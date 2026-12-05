package io.github.tinmachine.eidolon

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Only the versioned, numeric report from the fixed Termux helper can become UI text. */
internal object TermuxStartDiagnostic {
    private val report = Regex("""eidolon-termux-exit-v1 ([1-9][0-9]{0,12}) ([0-9]{1,2})\n?""")
    private val date = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss", Locale.JAPAN)

    fun describe(exitCode: Int?, stdout: String?, started: Long, lastSuccess: Long,
                 zone: ZoneId = ZoneId.systemDefault()): String {
        val step = when (exitCode) {
            10 -> "Termux の SSH サービスまたは設定ファイルが見つかりません。"
            11 -> "Termux の SSH サーバーの設定検査に失敗しました。"
            12 -> "Termux のサービス監視が起動待ちの時間内に準備できませんでした。"
            13 -> "Termux の SSH サービスの起動を確認できませんでした。"
            null -> "Termux から起動ヘルパーの終了コードを取得できませんでした。"
            else -> "Termux の起動ヘルパーが終了コード $exitCode で失敗しました。"
        }
        val failure = "${date.format(Instant.ofEpochMilli(started).atZone(zone))} の起動要求 · $step"
        val previous = previousExit(stdout, started, lastSuccess, zone)
        return if (previous != null) "$failure\n$previous" else failure
    }

    fun previousExit(stdout: String?, started: Long, lastSuccess: Long = 0L,
                     zone: ZoneId = ZoneId.systemDefault()): String? {
        val match = stdout?.takeIf { it.length <= 64 }?.let(report::matchEntire) ?: return null
        val timestamp = match.groupValues[1].toLongOrNull() ?: return null
        if (timestamp <= lastSuccess || timestamp > started) return null
        val previous = when (match.groupValues[2].toInt()) {
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "Quest の空きメモリ不足で Android が Termux を終了しました。"
            android.app.ApplicationExitInfo.REASON_CRASH, android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ->
                "Termux がクラッシュしました。"
            android.app.ApplicationExitInfo.REASON_ANR -> "Termux が応答せず終了しました。"
            else -> return null
        }
        return "Termux の前回終了（${date.format(Instant.ofEpochMilli(timestamp).atZone(zone))}）· $previous"
    }
}
