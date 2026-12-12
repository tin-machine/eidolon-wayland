package io.github.tinmachine.eidolon

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.SharedPreferences
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/** Only a fixed numeric history record is accepted. Raw command output is never displayed or stored. */
object TermuxStarter {
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private enum class Command(val file: String) { Start("eidolon-start"), History("eidolon-exit-history"), Audio("eidolon-audio") }
    private data class Request(val pending: PendingIntent, val started: Long, val command: Command, val complete: (String?) -> Unit)
    internal fun history(context: Context): SharedPreferences =
        context.getSharedPreferences("termux_start_history", Context.MODE_PRIVATE)
    internal const val LastFailure = "last_failure"
    private val requests = ConcurrentHashMap<String,Request>()
    fun start(context: Context, token: String, complete: (String?) -> Unit): String? =
        run(context, token, Command.Start, complete = complete)

    internal fun readAudio(context: Context, token: String, complete: (TermuxAudioState?) -> Unit): String? =
        run(context, token, Command.Audio) { complete(TermuxAudioState.fromOutput(it)) }
    internal fun startAudioMeter(context: Context, token: String, port: Int): String? =
        run(context, token, Command.Audio, arrayOf("meter", port.toString(), token)) { }
    internal fun readPreviousExit(context: Context, token: String, complete: (String) -> Unit): String? =
        run(context, token, Command.History) { complete(it ?: "Android の終了理由を取得できませんでした。") }

    private fun run(context: Context, token: String, command: Command, arguments: Array<String> = arrayOf("status"),
                    complete: (String?) -> Unit): String? {
        val app=context.applicationContext
        if(app.packageManager.getLaunchIntentForPackage("com.termux")==null) return "Termuxが見つかりません"
        if(app.checkSelfPermission(PERMISSION)!=PackageManager.PERMISSION_GRANTED) return "Termuxの実行権限を許可してください"
        val callback=Intent(app,TermuxStartReceiver::class.java).setAction("io.github.tinmachine.eidolon.TERMUX_RESULT")
            .setData(Uri.parse("eidolon-start:$token"))
        val pending=PendingIntent.getBroadcast(app,0,callback,PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
        requests[token]=Request(pending,System.currentTimeMillis(),command,complete)
        return try {
            app.startService(Intent("com.termux.RUN_COMMAND").setClassName("com.termux","com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH","/data/data/com.termux/files/usr/bin/${command.file}")
                .putExtra("com.termux.RUN_COMMAND_WORKDIR","/data/data/com.termux/files/home")
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND",true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT",pending)
                .apply {
                    if (command == Command.Audio) putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arguments)
                })
                ?: throw IllegalStateException("SERVICE_MISSING")
            null
        } catch(_:Exception) {
            cancel(token);"Termuxを開いてから再試行してください（起動制限または連携設定不足）"
        }
    }
    fun cancel(token: String) {requests.remove(token)?.pending?.cancel()}
    fun receive(context: Context, intent: Intent) {
        val token=intent.data?.takeIf {it.scheme=="eidolon-start"}?.schemeSpecificPart ?: return
        val request=requests.remove(token) ?: return
        request.pending.cancel()
        val result=runCatching {intent.getBundleExtra("result")}.getOrNull()
        if (request.command == Command.Audio) {
            request.complete(result?.takeIf { it.getInt("err", 0) == -1 && it.getInt("exitCode", -1) == 0 }
                ?.getString("stdout"))
            return
        }
        val preferences = history(context)
        val lastSuccess = preferences.getLong("last_success", 0L)
        val code = if (result?.containsKey("exitCode") == true) result.getInt("exitCode", -1) else null
        if (request.command == Command.History) {
            val message = if (result == null || result.getInt("err", 0) != -1 || code != 0) {
                "終了履歴を読み取れませんでした。Termux の終了履歴ヘルパーを確認してください。"
            } else {
                TermuxStartDiagnostic.previousExit(result.getString("stdout"), System.currentTimeMillis())
                    ?: "Android の記録から前回の終了理由を特定できませんでした。"
            }
            request.complete(message)
            return
        }
        val error=when {
            result==null || result.getInt("err",0)!=-1 -> "Termux連携を確認してください（allow-external-apps と固定helper）"
            code != 0 -> TermuxStartDiagnostic.describe(code, result.getString("stdout"), request.started, lastSuccess)
            else -> null
        }
        if (error == null && request.started > lastSuccess) {
            preferences.edit().putLong("last_success", request.started).apply()
        } else if (error != null && request.started >= preferences.getLong("last_failure_time", 0L)) {
            preferences.edit().putLong("last_failure_time", request.started).putString(LastFailure, error).apply()
        }
        request.complete(error)
    }
}

/** 非export。Termuxに渡す一回限りの明示PendingIntentだけで受信する。 */
class TermuxStartReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {TermuxStarter.receive(context, intent)}
}
