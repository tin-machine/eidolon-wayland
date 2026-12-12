package io.github.tinmachine.eidolon

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Only public metadata crosses the JSON boundary. Secrets are supplied separately. */
internal class LinuxEnrollment(val draft: LinuxConnectionDraft) {
    private fun call(action: String, secret: ByteArray = byteArrayOf(), fields: JSONObject.() -> Unit = {}): JSONObject {
        val request = JSONObject().put("action", action).put("host", draft.host)
            .put("port", draft.port.toInt()).put("username", draft.username).apply(fields)
        val reply = JSONObject(NativeBridge.nativeLinuxEnrollment(request.toString(), secret))
        val code = reply.getString("code")
        if (code != "OK" && code != "WAYPIPE") throw Failure(code)
        return reply
    }

    fun reconcile(files: File, storage: String, records: List<ConnectionRemoval.PendingSystemd>, identity: CredentialStore) {
        identity.withPrivateKey { key ->
            runCatching { call("reconcile", key) {
                put("pin", draft.hostKey)
                put("files", files.path)
                put("storage", storage)
                put("records", org.json.JSONArray(records.map { JSONObject().put("slot", it.slot).put("app", it.app) }))
            } }
        }.getOrThrow()
    }

    fun discover(): String = ConnectionProfile.canonicalKey(call("discover").getString("host_key"))

    /** Stable staging slot lets a user register the public key on another machine and return later. */
    fun candidateId(previous: String?): String {
        val fields = listOf("eidolon-linux-key-v1", draft.hostKey, draft.username, previous ?: "initial")
        return LinuxStorageIdentity.sha256(fields.joinToString("\n").encodeToByteArray()).take(32)
    }

    fun install(publicKey: String, password: ByteArray) {
        call("install", password) { put("pin", draft.hostKey).put("public_key", publicKey) }
    }

    fun verify(context: Context, id: String, path: String): UbuntuSystemdPin? {
        val reply = store(context, id).withPrivateKey { key ->
            runCatching { call("verify", key) { put("pin", draft.hostKey).put("path", path) } }
        }.getOrThrow()
        if (reply.getString("code") == "WAYPIPE") return null
        return UbuntuSystemdPin(reply.getString("path"), reply.getString("sha256"))
    }

    class Failure(val reason: String) : Exception(reason)

    companion object {
        fun store(context: Context, id: String): CredentialStore {
            require(LinuxStorageIdentity.hex(id, 32))
            return CredentialStore(context, "eidolon.identity.linux.$id", File(context.noBackupFilesDir, "linux-keys/$id"))
        }

        @Synchronized fun prepare(context: Context, id: String) = store(context, id).ensureIdentity().publicKey

        fun message(failure: Exception): String = when ((failure as? Failure)?.reason) {
            "UNREACHABLE" -> "SSH に接続できません。IPv4・ポート・ネットワークと、Linux の SSH サーバーが Ed25519 を提供しているか確認してください。"
            "TIMEOUT" -> "SSH の応答がありません。ネットワークと SSH サーバーを確認して再試行してください。"
            "PIN_CHANGED" -> "ホスト鍵が照合時と違います。Linux 側の指紋を確認し、最初からやり直してください。"
            "PASSWORD_REJECTED" -> "パスワード認証が拒否されました。パスワードを確認するか、公開鍵を手動で登録してください。"
            "KEY_REJECTED" -> "公開鍵認証が拒否されました。対象ユーザーの authorized_keys にこの公開鍵が登録されているか確認してください。"
            "INSTALL_FAILED" -> "公開鍵を登録できませんでした。Linux 側の書き込み権限を確認するか、手動で登録してください。"
            "SYSTEMD_RETIREMENT_UNCONFIRMED" -> "接続先でアプリ、タイマー、または作業ディレクトリの終了を確認できません。終了を待って再試行してください。"
            "SYSTEMD_START_OUTCOME_UNKNOWN" -> "同じ起動中の Linux でアプリの起動結果が未確認です。接続先の状態を確認してください。"
            "SYSTEMD_JOURNAL_INVALID", "STALE" -> "終了記録が変わったか、読み取れません。削除画面を開き直してください。"
            "DUPLICATE" -> "このユーザーとホスト鍵の接続先は登録済みです。既存の接続設定から鍵を更新できます。"
            else -> "処理を完了できませんでした。接続先と鍵の状態を確認して再試行してください。"
        }
    }
}
