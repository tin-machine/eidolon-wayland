package io.github.tinmachine.eidolon

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LauncherConnectionSettings(openShelf: () -> Unit) {
    var method by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<LauncherConnection.Linux?>(null) }
    var renewing by remember { mutableStateOf<LauncherConnection.Linux?>(null) }
    var primary by remember { mutableStateOf<NativeSessionHost.LinuxConnectionUi?>(null) }
    var removing by remember { mutableStateOf<LauncherConnection?>(null) }
    val connections = NativeSessionHost.launcherConnectionsUi.value
    if (method == "linux" || renewing != null || primary != null) {
        LinuxEnrollmentWizard(renewing, primary, { method = null; renewing = null; primary = null }, openShelf)
        return
    }
    // Quest spatial panels cannot open an Android application window for a dialog.
    removing?.let { connection ->
        Text("${connection.name} を削除", color = Color.White)
        Text("この接続先を使うお気に入りと手の割り当ては、再割り当てが必要になります。", color = Color.White)
        Row {
            OutlinedButton(onClick = { removing = null }) { Text("取消") }
            Button(onClick = {
                removing = null
                NativeSessionHost.removeLauncherConnection(connection)
            }) { Text("接続先を削除") }
        }
        return
    }
    val target = editing
    if (target != null) {
        Text("${target.name} の接続設定", color = Color.White)
        LinuxConnectionForm(target) { editing = null }
        TextButton(onClick = { editing = null }) { Text("取消") }
        Text(NativeSessionHost.launcherConnectionMessage.value, color = Color.White)
        return
    }
    for (source in listOf(LauncherSource.TERMUX, LauncherSource.UBUNTU)) {
        val configured = if (source == LauncherSource.TERMUX) NativeSessionHost.connectionUi.value.savedToken.isNotEmpty()
            else NativeSessionHost.linuxConnectionUi.value.savedBinding.isNotEmpty()
        if (configured) StartupConnectionToggle(source)
        if (configured && source == LauncherSource.UBUNTU) {
            TextButton(enabled = !NativeSessionHost.shelfState(source).canStop, onClick = { primary = NativeSessionHost.linuxConnectionUi.value }) {
                Text("Ubuntu のクライアント鍵を更新")
            }
        }
    }
    for (connection in connections) {
        val source = connection.source
        val state = NativeSessionHost.shelfState(source)
        Text("${connection.name} · ${if (source.linux) "Linux / SSH" else "Windows / RDP"}", color = Color.White)
        Text(state.message, color = Color.White)
        if (connection is LauncherConnection.Linux) StartupConnectionToggle(source)
        FlowRow {
            if (connection is LauncherConnection.Linux) {
                OutlinedButton(
                    enabled = !state.busy || state.menuRefreshFailed || state.recoveryWait != null,
                    onClick = { NativeSessionHost.refreshShelfHost(source) },
                ) { Text("接続・一覧を確認") }
                if (state.canStop) TextButton(onClick = { NativeSessionHost.stopShelfHost(source) }) { Text("接続を閉じる") }
                TextButton(enabled = !state.canStop, onClick = { renewing = connection }) { Text("鍵を更新") }
                TextButton(enabled = !state.canStop, onClick = { editing = connection }) { Text("編集") }
            }
            TextButton(enabled = !state.canStop, onClick = { removing = connection }) { Text("削除") }
        }
    }
    NativeSessionHost.launcherConnectionMessage.value.takeIf { it.isNotEmpty() }?.let { Text(it, color = Color.White) }
    val drafts = LocalContext.current.getSharedPreferences("linux_enrollment_draft", Context.MODE_PRIVATE)
    var draftName by remember(method) { mutableStateOf(drafts.getString("name", null)) }
    if (method == null && draftName != null) Row {
        OutlinedButton(onClick = { method = "linux" }) { Text("${draftName} の登録を再開") }
        TextButton(onClick = { drafts.edit().clear().apply(); draftName = null }) { Text("下書きを破棄") }
    }
    if (method == null) Row {
        Button(enabled = draftName == null, onClick = { method = "linux" }) { Text("＋ Linux 接続先を追加") }
        OutlinedButton(onClick = { method = "windows" }) { Text("＋ Windows 接続先を追加") }
    } else Column(Modifier.fillMaxWidth()) {
        AddWindowsConnection { method = null }
        TextButton(onClick = { method = null }) { Text("取消") }
    }
}

@Composable
private fun StartupConnectionToggle(source: LauncherSource) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked = launcherSourceKey(source) in NativeSessionHost.startupConnections.value,
            onCheckedChange = { NativeSessionHost.setStartupConnection(source, it) })
        Text("${hostName(source)} に Eidolon 起動時に自動接続", color = Color.White)
    }
}

@Composable
private fun LinuxConnectionForm(previous: LauncherConnection.Linux, saved: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var name by remember(previous) { mutableStateOf(previous.name) }
    var host by remember(previous) { mutableStateOf(previous.profile.host) }
    var port by remember(previous) { mutableStateOf(previous.profile.port.toString()) }
    val username = previous.profile.username
    val hostKey = previous.profile.hostKey
    var path by remember(previous) { mutableStateOf(previous.waypipe.path) }
    var sha by remember(previous) { mutableStateOf(previous.waypipe.sha256) }
    var confirmed by remember(host, port) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val publicKey = androidx.compose.runtime.produceState("", previous) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            previous.clientKeyId?.let { id ->
                runCatching { LinuxEnrollment.store(context, id).withPrivateKey(NativeBridge::nativePublicKey) }.getOrDefault("")
            } ?: NativeSessionHost.linuxLauncherPublicKey
        }
    }.value
    SelectionContainer { Text(publicKey, color = Color.White) }
    TextButton(enabled = publicKey.isNotEmpty(), onClick = {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Eidolon Linux public key", publicKey))
    }) { Text("Linux 用公開鍵をコピー") }
    ConnectionInput("表示名", name, { name = it }, 80)
    ConnectionInput("IPv4 アドレス", host, { host = it }, 15)
    ConnectionInput("SSH ポート", port, { port = it }, 5)
    ConnectionInput("SSH ユーザー名", username, {}, 64, enabled = false)
    ConnectionInput("Ed25519 ホスト公開鍵", hostKey, {}, 4096, enabled = false)
    val fingerprint = runCatching { ConnectionProfile.fingerprint(hostKey.trim()) }.getOrNull()
    if (!fingerprint.isNullOrBlank()) Text(fingerprint, color = Color.White)
    Row {
        Checkbox(confirmed, { confirmed = it }, enabled = !fingerprint.isNullOrBlank())
        Text("この接続先のホスト指紋と照合しました", color = Color.White)
    }
    ConnectionInput("Waypipe の絶対パス", path, { path = it }, 1024)
    ConnectionInput("Waypipe の SHA-256", sha, { sha = it }, 64)
    Button(enabled = !busy && confirmed && publicKey.isNotEmpty() && name.isNotBlank() &&
        host.isNotBlank() && username.isNotBlank() && path.isNotBlank() && sha.length == 64, onClick = {
        focus.clearFocus(force = true)
        busy = true
        NativeSessionHost.saveLinuxLauncherConnection(
            LinuxConnectionDraft(name.trim(), host.trim(), port.trim(), username.trim(), hostKey.trim()),
            path.trim(), sha.trim().lowercase(), confirmed, previous,
        ) { success ->
            busy = false
            if (success) saved()
        }
    }) { Text("変更を保存") }
}

@Composable
private fun AddWindowsConnection(saved: () -> Unit) {
    val focus = LocalFocusManager.current
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("3389") }
    var username by remember { mutableStateOf("") }
    var certificate by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<LauncherConnection.RemoteApp>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    Text("接続先と公開アプリを保存できます。アプリを開くには RDP クライアントが必要です。", color = Color.White)
    ConnectionInput("表示名", name, { name = it }, 80)
    ConnectionInput("ホスト名または IPv4 アドレス", host, { host = it }, 253)
    ConnectionInput("RDP ポート", port, { port = it }, 5)
    ConnectionInput("ユーザー名（必要ならドメイン付き）", username, { username = it }, 160)
    ConnectionInput("照合済み TLS 証明書の SHA-256（任意）", certificate, { certificate = it }, 64)
    for (app in apps) Row {
        Text(app.name, color = Color.White)
        TextButton(onClick = { apps = apps - app }) { Text("除く") }
    }
    ConnectionInput("公開アプリの別名", alias, { alias = it }, 128)
    ConnectionInput("公開アプリの表示名", appName, { appName = it }, 80)
    val app = runCatching { LauncherConnection.RemoteApp(alias.trim().removePrefix("||"), appName.trim()) }.getOrNull()
    OutlinedButton(enabled = app != null && apps.size < 32 && apps.none { it.alias == app.alias }, onClick = {
        if (app != null) {
            apps = apps + app
            alias = ""
            appName = ""
        }
    }) { Text("公開アプリを追加") }
    val number = port.toIntOrNull()
    Button(enabled = !busy && name.isNotBlank() && host.isNotBlank() && username.isNotBlank() &&
        number != null && alias.isBlank() && appName.isBlank(), onClick = {
        focus.clearFocus(force = true)
        busy = true
        NativeSessionHost.addWindowsLauncherConnection(name.trim(), host.trim(), checkNotNull(number),
            username.trim(), certificate.trim().lowercase().ifBlank { null }, apps) { success ->
            busy = false
            if (success) saved()
        }
    }) { Text("Windows 接続先を保存") }
}

@Composable
internal fun ConnectionInput(label: String, value: String, change: (String) -> Unit, limit: Int, enabled: Boolean = true) {
    ConnectionField(value, { change(it.take(limit)) }, label, enabled = enabled, modifier = Modifier.fillMaxWidth())
}
