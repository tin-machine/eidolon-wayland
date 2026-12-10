package io.github.tinmachine.eidolon

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LinuxEnrollmentWizard(
    previous: LauncherConnection.Linux? = null, primary: NativeSessionHost.LinuxConnectionUi? = null,
    close: () -> Unit, openShelf: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("linux_enrollment_draft", Context.MODE_PRIVATE) }
    val rotation = previous != null || primary != null
    val existingPin = previous?.profile?.hostKey ?: primary?.hostKey
    val previousKey = previous?.clientKeyId ?: primary?.clientKeyId
    var name by remember { mutableStateOf(previous?.name ?: primary?.displayName ?: prefs.getString("name", "").orEmpty()) }
    var host by remember { mutableStateOf(previous?.profile?.host ?: primary?.host ?: prefs.getString("host", "").orEmpty()) }
    var port by remember { mutableStateOf(previous?.profile?.port?.toString() ?: primary?.port ?: prefs.getString("port", "22").orEmpty()) }
    var user by remember { mutableStateOf(previous?.profile?.username ?: primary?.username ?: prefs.getString("user", "").orEmpty()) }
    var pin by remember { mutableStateOf("") }
    var publicKey by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var path by remember { mutableStateOf(previous?.waypipe?.path ?: if (rotation) "" else prefs.getString("path", "").orEmpty()) }
    var waypipe by remember { mutableStateOf<UbuntuSystemdPin?>(null) }
    var keyVerified by remember { mutableStateOf(false) }
    var startup by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf<LauncherSource?>(null) }
    var step by remember { mutableStateOf(1) }
    var busy by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    val draft = LinuxConnectionDraft(name.trim(), host.trim(), port.trim(), user.trim(), pin)
    val enrollment = LinuxEnrollment(draft)
    val id = enrollment.candidateId(previousKey)
    fun work(block: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus(force = true)
        busy = true
        info = ""
        scope.launch {
            try { block() }
            catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { info = LinuxEnrollment.message(failure) }
            finally { busy = false }
        }
    }

    val resumed = !rotation && prefs.getString("host", null) == draft.host &&
        prefs.getString("port", null) == draft.port && prefs.getString("user", null) == draft.username
    fun saveDraft() {
        prefs.edit().putString("name", draft.displayName).putString("host", draft.host).putString("port", draft.port)
            .putString("user", draft.username).putString("pin", pin).putString("path", path.trim())
            .putBoolean("verified", keyVerified).apply()
        close()
    }

    val title = when (step) {
        1 -> "接続先を指定"
        2 -> "Linux のホスト鍵を照合"
        3 -> "Quest の公開鍵を登録"
        else -> "鍵認証とアプリ一覧を確認"
    }
    Text("${if (rotation) "クライアント鍵を更新" else "Linux 接続先を追加"} · $step / 4  $title")
    when (step) {
        1 -> {
            ConnectionInput("表示名", name, { name = it }, 80, !rotation && !busy)
            ConnectionInput("IPv4 アドレス", host, { host = it }, 15, !rotation && !busy)
            ConnectionInput("SSH ポート", port, { port = it }, 5, !rotation && !busy)
            ConnectionInput("SSH ユーザー名", user, { user = it }, 64, !rotation && !busy)
            val ipv4 = draft.host.split('.').let { it.size == 4 && it.all { n ->
                val v = n.toIntOrNull()
                v != null && v in 0..255 && n == v.toString()
            } }
            Button(enabled = !busy && ipv4 && draft.port.toIntOrNull() in 1..65535 &&
                draft.port == draft.port.toIntOrNull().toString() && LauncherConnection.validName(draft.displayName) &&
                draft.username.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")), onClick = { work {
                val found = withContext(Dispatchers.IO) { enrollment.discover() }
                val expected = existingPin ?: if (resumed) prefs.getString("pin", null) else null
                if (expected != null && found != expected) throw LinuxEnrollment.Failure("PIN_CHANGED")
                val main = NativeSessionHost.linuxConnectionUi.value
                if (!rotation && ((main.hostKey == found && main.username == draft.username) ||
                    NativeSessionHost.launcherConnectionsUi.value.filterIsInstance<LauncherConnection.Linux>()
                        .any { it.profile.hostKey == found && it.profile.username == draft.username })) {
                    throw LinuxEnrollment.Failure("DUPLICATE")
                }
                pin = found
                step = 2
            } }) { Text("SSH の到達を確認") }
        }
        2 -> {
            Text("${draft.username}@${draft.host}:${draft.port}")
            Text("接続先の Linux 本体で次のコマンドを実行し、SHA256 の指紋を照合してください。")
            SelectionContainer { Text("ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub -E sha256") }
            SelectionContainer { Text(ConnectionProfile.fingerprint(pin)) }
            Button(enabled = !busy, onClick = { work {
                publicKey = withContext(Dispatchers.IO) { LinuxEnrollment.prepare(context, id) }
                step = if (resumed && prefs.getBoolean("verified", false)) 4 else 3
            } }) { Text("指紋の一致を確認して鍵を準備") }
            TextButton(enabled = !busy, onClick = { pin = ""; info = ""; step = 1 }) { Text("接続先に戻る") }
        }
        3 -> {
            Text("接続先の SSH パスワードで公開鍵を登録できます。パスワードは今回の認証にだけ使います。")
            ConnectionField(password, { password = it.take(256) }, "今回だけ使う SSH パスワード", !busy, password = true)
            Button(enabled = !busy && password.isNotEmpty(), onClick = {
                val bytes = password.encodeToByteArray()
                password = ""
                work {
                    try { withContext(Dispatchers.IO) { enrollment.install(publicKey, bytes) } }
                    finally { bytes.fill(0) }
                    step = 4
                }
            }) { Text("パスワードで公開鍵を登録") }
            Text("手動登録する場合は、Linux の対象ユーザーの ~/.ssh/authorized_keys にこの公開鍵を1行で追加してください。")
            SelectionContainer { Text(publicKey) }
            OutlinedButton(enabled = !busy, onClick = {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Eidolon SSH public key", publicKey))
                info = "公開鍵をコピーしました"
            }) { Text("公開鍵をコピー") }
            OutlinedButton(enabled = !busy, onClick = { password = ""; step = 4; info = "" }) { Text("手動登録した鍵を確認する") }
            if (!rotation) TextButton(enabled = !busy, onClick = ::saveDraft) { Text("後で登録を続ける") }
        }
        4 -> {
            val saved = source
            if (saved == null) {
                if (keyVerified) Text("公開鍵による SSH ログインを確認しました。")
                if (!rotation) ConnectionInput("Waypipe の絶対パス（空欄で自動検出）", path, {
                    path = it; waypipe = null; keyVerified = false
                }, 1024, !busy)
                Button(enabled = !busy, onClick = { work {
                    keyVerified = false
                    waypipe = null
                    waypipe = withContext(Dispatchers.IO) { enrollment.verify(context, id, path.trim()) }
                    keyVerified = true
                    if (waypipe == null && !rotation) info = "Waypipe を確認できません。Linux にインストールするか絶対パスを指定して再試行してください。"
                } }) { Text("公開鍵でログインを確認") }
                if (!rotation) waypipe?.let {
                    SelectionContainer { Text("検出した Waypipe　${it.path}\nSHA-256　${it.sha256}") }
                }
                if (!rotation) Row {
                    Checkbox(startup, { startup = it }, enabled = !busy)
                    Text("Eidolon 起動時に自動接続")
                }
                if (keyVerified && !rotation && waypipe == null) {
                    OutlinedButton(enabled = !busy, onClick = ::saveDraft) { Text("SSH 設定を保存して後で Waypipe を設定") }
                }
                if (rotation) Text("以前の鍵は、同じ鍵を使う接続がすべて移行した後で Linux 側から削除できます。")
                Button(enabled = !busy && keyVerified && (rotation || waypipe != null), onClick = {
                    busy = true
                    val done: (Boolean) -> Unit = { ok ->
                        busy = false
                        if (ok) {
                            val target = if (primary != null) LauncherSource.UBUNTU else NativeSessionHost.launcherConnectionsUi.value
                                .filterIsInstance<LauncherConnection.Linux>().single { it.clientKeyId == id }.source
                            if (!rotation) {
                                NativeSessionHost.setStartupConnection(target, startup)
                                prefs.edit().clear().apply()
                            }
                            source = target
                            info = ""
                            NativeSessionHost.refreshShelfHost(target)
                        } else info = "保存できません。接続と実行中のアプリを閉じ、登録枠と回収状態を確認してください。"
                    }
                    if (primary != null) NativeSessionHost.renewPrimaryKey(primary.savedBinding, previousKey, id, publicKey, done)
                    else {
                        val executable = checkNotNull(previous?.waypipe ?: waypipe)
                        NativeSessionHost.saveLinuxLauncherConnection(draft, executable.path, executable.sha256, true, previous, id, done)
                    }
                }) { Text(if (rotation) "新しい鍵に切り替えて一覧を確認" else "この Waypipe で保存して一覧を確認") }
                TextButton(enabled = !busy, onClick = { keyVerified = false; waypipe = null; info = ""; step = 3 }) { Text("公開鍵の登録に戻る") }
            } else {
                val shelf = NativeSessionHost.shelfState(saved)
                Text("${hostName(saved)} · SSH 鍵認証済み")
                if (shelf.connected && shelf.catalogComplete && !shelf.menuRefreshFailed) {
                    Text("アプリ一覧を取得しました（${shelf.entries.size} 件）")
                    Button(onClick = openShelf) { Text("アプリ棚を開く") }
                } else {
                    Text(shelf.message)
                    OutlinedButton(enabled = !shelf.busy || shelf.menuRefreshFailed || shelf.firstFailure != null,
                        onClick = { NativeSessionHost.refreshShelfHost(saved) }) { Text("一覧の取得を再試行") }
                }
            }
        }
    }
    if (publicKey.isNotEmpty() && source == null) {
        Text("Linux 側に登録した鍵は取消後も残ります。Quest の公開鍵の指紋　${ConnectionProfile.fingerprint(publicKey)}")
    }
    if (busy) Text("処理中…")
    if (info.isNotEmpty()) Text(info)
    TextButton(enabled = !busy, onClick = close) { Text(if (source == null) "取消" else "完了") }
}
