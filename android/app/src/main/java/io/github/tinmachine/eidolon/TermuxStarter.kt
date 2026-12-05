package io.github.tinmachine.eidolon

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/** 固定helperのみ。音声状態は既知の値だけを受け付ける。 */
object TermuxStarter {
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"
    private enum class Command(val file: String) { Start("eidolon-start"), Audio("eidolon-audio") }
    private data class Request(val pending: PendingIntent, val command: Command, val complete: (String?) -> Unit)
    private val requests = ConcurrentHashMap<String,Request>()
    fun start(context: Context, token: String, complete: (String?) -> Unit): String? =
        run(context, token, Command.Start, complete)

    internal fun readAudio(context: Context, token: String, complete: (TermuxAudioState?) -> Unit): String? =
        run(context, token, Command.Audio) { complete(TermuxAudioState.fromOutput(it)) }

    private fun run(context: Context, token: String, command: Command, complete: (String?) -> Unit): String? {
        val app=context.applicationContext
        if(app.packageManager.getLaunchIntentForPackage("com.termux")==null) return "Termuxが見つかりません"
        if(app.checkSelfPermission(PERMISSION)!=PackageManager.PERMISSION_GRANTED) return "Termuxの実行権限を許可してください"
        val callback=Intent(app,TermuxStartReceiver::class.java).setAction("io.github.tinmachine.eidolon.TERMUX_RESULT")
            .setData(Uri.parse("eidolon-start:$token"))
        val pending=PendingIntent.getBroadcast(app,0,callback,PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT)
        requests[token]=Request(pending,command,complete)
        return try {
            app.startService(Intent("com.termux.RUN_COMMAND").setClassName("com.termux","com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH","/data/data/com.termux/files/usr/bin/${command.file}")
                .putExtra("com.termux.RUN_COMMAND_WORKDIR","/data/data/com.termux/files/home")
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND",true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT",pending)
                .apply {
                    if (command == Command.Audio) putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("status"))
                })
                ?: throw IllegalStateException("SERVICE_MISSING")
            null
        } catch(_:Exception) {
            cancel(token);"Termuxを開いてから再試行してください（起動制限または連携設定不足）"
        }
    }
    fun cancel(token: String) {requests.remove(token)?.pending?.cancel()}
    fun receive(intent: Intent) {
        val token=intent.data?.takeIf {it.scheme=="eidolon-start"}?.schemeSpecificPart ?: return
        val request=requests.remove(token) ?: return
        request.pending.cancel()
        val result=runCatching {intent.getBundleExtra("result")}.getOrNull()
        if (request.command == Command.Audio) {
            request.complete(result?.takeIf { it.getInt("err", 0) == -1 && it.getInt("exitCode", -1) == 0 }
                ?.getString("stdout"))
            return
        }
        val error=when {
            result==null || result.getInt("err",0)!=-1 -> "Termux連携を確認してください（allow-external-apps と固定helper）"
            result.getInt("exitCode",-1)!=0 -> "Termuxの起動helperが失敗しました。初回設定を確認してください"
            else -> null
        }
        request.complete(error)
    }
}

/** 非export。Termuxに渡す一回限りの明示PendingIntentだけで受信する。 */
class TermuxStartReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {TermuxStarter.receive(intent)}
}
