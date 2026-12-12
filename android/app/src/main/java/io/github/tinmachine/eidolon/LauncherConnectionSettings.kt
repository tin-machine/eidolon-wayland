package io.github.tinmachine.eidolon

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager

private enum class ConnectionPage { LIST, ADD, DETAILS, LINUX, WINDOWS, PAIR, EDIT, RENEW, REMOVE, POLICY, RECOVERY }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LauncherConnectionSettings(
    termuxRoute: Boolean, openShelf: (LauncherSource) -> Unit,
    allowTermux: () -> Unit, termuxServices: @Composable () -> Unit,
) {
    val rows = NativeSessionHost.launcherConnectionsUi.value
    val ready = NativeSessionHost.connectionDirectoryReady.value
    var page by remember(termuxRoute) { mutableStateOf(ConnectionPage.LIST) }
    var selected by remember(termuxRoute) { mutableStateOf<String?>(null) }
    var editTarget by remember { mutableStateOf<LauncherConnection?>(null) }
    var removalBinding by remember { mutableStateOf<String?>(null) }
    var unregistered by remember { mutableStateOf(false) }
    fun confirmRemoval(target: LauncherConnection, orphan: Boolean = false) {
        removalBinding = when (target.source) {
            LauncherSource.UBUNTU -> NativeSessionHost.linuxConnectionUi.value.savedBinding
            LauncherSource.TERMUX -> NativeSessionHost.connectionUi.value.savedToken
            else -> null
        }
        editTarget = target
        unregistered = orphan
        page = ConnectionPage.REMOVE
    }
    var primary by remember { mutableStateOf<NativeSessionHost.LinuxConnectionUi?>(null) }
    val row = rows.singleOrNull { it.id == selected }
    val termux = rows.firstOrNull { it.source == LauncherSource.TERMUX }
    val message = NativeSessionHost.launcherConnectionMessage.value
    val drafts = LocalContext.current.getSharedPreferences("linux_enrollment_draft", Context.MODE_PRIVATE)
    var draftName by remember(page) { mutableStateOf(drafts.getString("name", null)) }
    fun details(target: LauncherConnection) { selected = target.id; page = ConnectionPage.DETAILS }
    fun back() { page = if (row == null) ConnectionPage.LIST else ConnectionPage.DETAILS }
    LaunchedEffect(termuxRoute, ready) {
        if (termuxRoute && ready) {
            if (termux != null) details(termux) else page = ConnectionPage.ADD
        }
    }
    LaunchedEffect(termux?.id, page) {
        if (page == ConnectionPage.PAIR && selected == null && termux != null) details(termux)
    }
    if (message.isNotEmpty()) Text(message, color = Color.White)
    when (page) {
        ConnectionPage.LIST -> {
            if (!ready) {
                Text("接続先を読み込み中、または保存状態の確認が必要です。", color = Color.White)
                TextButton(onClick = { page = ConnectionPage.RECOVERY }) { Text("保存状態を確認") }
                return
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { page = ConnectionPage.POLICY }) { Text("共通の接続設定") }
                Button(onClick = { selected = null; page = ConnectionPage.ADD }) { Text("＋ 接続先を追加") }
            }
            if (rows.isEmpty()) Text("接続先がありません", color = Color.White)
            else ConnectionListRow("設定名", "接続状態", "接続方法", {}, {})
            rows.forEach { connection ->
                val source = connection.source
                val state = NativeSessionHost.shelfState(source)
                val status = when {
                    connection is LauncherConnection.Windows -> "設定のみ"
                    state.connected -> "接続済み"
                    state.firstFailure != null || state.menuRefreshFailed -> "接続エラー"
                    state.busy || state.menuRefreshing -> "接続中"
                    else -> "未接続"
                }
                HorizontalDivider()
                ConnectionListRow(connection.name, status, source.connectionMethod(), {
                    if (state.connected || connection is LauncherConnection.Windows)
                        OutlinedButton(onClick = { openShelf(source) }) { Text("アプリを見る") }
                    else OutlinedButton(enabled = !state.busy || state.menuRefreshFailed || state.recoveryWait != null,
                        onClick = { NativeSessionHost.refreshShelfHost(source) }) { Text("接続") }
                }, { TextButton(onClick = { details(connection) }) { Text("詳細") } })
            }
        }
        ConnectionPage.ADD -> {
            Text("追加する接続方式を選択", color = Color.White)
            if (draftName == null) Button(onClick = { page = ConnectionPage.LINUX }) { Text("Linux PC（SSH）") }
            else Row {
                Button(onClick = { page = ConnectionPage.LINUX }) { Text("${draftName} の登録を再開") }
                TextButton(onClick = { drafts.edit().clear().apply(); draftName = null }) { Text("下書きを破棄") }
            }
            if (rows.none { it.source == LauncherSource.UBUNTU } && NativeSessionHost.linuxConnectionUi.value.savedBinding.isNotEmpty()) {
                OutlinedButton(onClick = { NativeSessionHost.restoreRegistration(LauncherSource.UBUNTU) { ok ->
                    if (ok) page = ConnectionPage.LIST
                } }) { Text("保存済みの Linux 接続先を再登録") }
                val saved = NativeSessionHost.linuxConnectionUi.value
                TextButton(onClick = { confirmRemoval(LauncherConnection.LocalProfile(LauncherSource.UBUNTU, saved.displayName), true) }) {
                    Text("保存済みの ${saved.displayName} の設定を削除")
                }
            }
            if (termux == null && NativeSessionHost.connectionUi.value.savedToken.isNotEmpty())
                TextButton(onClick = { confirmRemoval(LauncherConnection.LocalProfile(LauncherSource.TERMUX, LauncherSource.TERMUX.title), true) }) {
                    Text("保存済みの Termux の設定を削除")
                }
            if (termux == null) OutlinedButton(onClick = {
                if (NativeSessionHost.connectionUi.value.savedToken.isEmpty()) page = ConnectionPage.PAIR
                else NativeSessionHost.restoreRegistration(LauncherSource.TERMUX) { ok -> if (ok) page = ConnectionPage.LIST }
            }) { Text("この Quest の Termux") }
            OutlinedButton(onClick = { page = ConnectionPage.WINDOWS }) { Text("Windows PC（RDP・設定のみ）") }
            TextButton(onClick = { page = ConnectionPage.LIST }) { Text("一覧に戻る") }
        }
        ConnectionPage.DETAILS -> if (row == null) {
            LaunchedEffect(Unit) { page = ConnectionPage.LIST }
        } else key(row.id) {
            val state = NativeSessionHost.shelfState(row.source)
            var name by remember(row.name) { mutableStateOf(row.name) }
            Text(row.source.connectionMethod(), color = Color.White)
            ConnectionInput("表示名", name, { name = it }, 80)
            OutlinedButton(enabled = LauncherConnection.validName(name.trim()) && name.trim() != row.name,
                onClick = { NativeSessionHost.renameConnection(row.source, name.trim()) }) { Text("表示名を保存") }
            if (row !is LauncherConnection.Windows) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(row.startup, { NativeSessionHost.setStartupConnection(row.source, it) })
                    Text("Eidolon 起動時に自動接続", color = Color.White)
                }
                Text(state.message, color = Color.White)
                if (state.catalogComplete || state.connected)
                    OutlinedButton(onClick = { openShelf(row.source) }) { Text("アプリを見る") }
                if (state.canStop) OutlinedButton(onClick = { NativeSessionHost.stopShelfHost(row.source) }) { Text("接続を閉じる") }
            }
            FlowRow {
                TextButton(onClick = { editTarget = row; page = if (row.source == LauncherSource.TERMUX)
                    ConnectionPage.PAIR else ConnectionPage.EDIT }) { Text("接続設定を編集") }
                if (row.source.linux) TextButton(enabled = !state.canStop, onClick = {
                    editTarget = row
                    primary = if (row.source == LauncherSource.UBUNTU) NativeSessionHost.linuxConnectionUi.value else null
                    page = ConnectionPage.RENEW
                }) { Text("クライアント鍵を更新") }
                TextButton(onClick = { confirmRemoval(row) }) { Text("接続先を削除") }
            }
            TextButton(onClick = { selected = null; page = ConnectionPage.LIST }) { Text("一覧に戻る") }
            if (row.source == LauncherSource.TERMUX) {
                OutlinedButton(onClick = allowTermux) { Text("Termux 連携を許可") }
                termuxServices()
            }
        }
        ConnectionPage.PAIR -> {
            TextButton(onClick = { back() }) { Text("戻る") }
            OutlinedButton(onClick = allowTermux) { Text("Termux 連携を許可") }
            TermuxPairingSettings()
        }
        ConnectionPage.LINUX -> LinuxEnrollmentWizard(close = { page = ConnectionPage.LIST }, openShelf = openShelf)
        ConnectionPage.RENEW -> LinuxEnrollmentWizard(editTarget as? LauncherConnection.Linux, primary, { back() }, openShelf)
        ConnectionPage.WINDOWS -> {
            AddWindowsConnection { page = ConnectionPage.LIST }
            TextButton(onClick = { page = ConnectionPage.ADD }) { Text("取消") }
        }
        ConnectionPage.EDIT -> {
            TextButton(onClick = { back() }) { Text("戻る") }
            when (val target = editTarget) {
                is LauncherConnection.Linux -> LinuxConnectionForm(target) { back() }
                is LauncherConnection.Windows -> AddWindowsConnection(target) { back() }
                else -> PrimaryConnectionSettings()
            }
        }
        ConnectionPage.REMOVE -> {
            val target = editTarget ?: return
            Text("${target.name} の接続設定をこの Quest から削除しますか？", color = Color.White)
            Text("この接続先のアプリを手のランチャーから外し、接続先と認証の設定を削除します。再接続には新規登録が必要です。", color = Color.White)
            Text("この接続先のお気に入りや手の割り当てからは起動できなくなります。", color = Color.White)
            val status by produceState<NativeSessionHost.RemovalStatus?>(null, target) {
                while (true) {
                    value = NativeSessionHost.removalStatus(target)
                    delay(500)
                }
            }
            val removal = status
            var checking by remember(target) { mutableStateOf(false) }
            if (removal == null) Text("接続状態を確認中…")
            else if (removal.connections.isNotEmpty()) {
                Text("削除する前に、次の接続を切断してください。切断すると、その接続で実行中のアプリも終了します。")
                removal.connections.forEach { (source, stopping) ->
                    val name = rows.firstOrNull { it.id == source.profile }?.name ?:
                        if (source == target.source) target.name else source.title
                    OutlinedButton(enabled = !stopping, onClick = { NativeSessionHost.stopShelfHost(source) }) {
                        Text(if (stopping) "${name} を切断中…" else "${name} を切断")
                    }
                }
            } else if (removal.error != null) Text(removal.error)
            else if (removal.pending > 0) {
                Text("この接続先には終了未確認のアプリ記録が ${removal.pending} 件あります。接続先に SSH で照会します。")
                OutlinedButton(enabled = removal.ready && !checking, onClick = {
                    checking = true
                    NativeSessionHost.reconcileRemoval(target, removalBinding, unregistered) { checking = false }
                }) { Text(if (checking) "終了記録を照合中…" else "終了記録を照合") }
            } else if (!removal.ready) Text("接続の終了と回収を待っています。")
            Row {
                OutlinedButton(enabled = !checking, onClick = { if (unregistered) page = ConnectionPage.ADD else back() }) { Text("取消") }
                Button(enabled = !checking && removal?.ready == true && removal.pending == 0 && removal.connections.isEmpty(), onClick = { NativeSessionHost.removeLauncherConnection(target, removalBinding, unregistered) { ok ->
                    if (ok) { selected = null; page = if (unregistered) ConnectionPage.ADD else ConnectionPage.LIST }
                } }) { Text("設定を削除する") }
            }
        }
        ConnectionPage.POLICY, ConnectionPage.RECOVERY -> {
            TextButton(onClick = { page = ConnectionPage.LIST }) { Text("一覧に戻る") }
            if (page == ConnectionPage.POLICY) GuiSessionPolicySettings() else {
                OutlinedButton(onClick = NativeSessionHost::retryConnectionDirectory) { Text("一覧を再読み込み") }
                PrimaryConnectionSettings()
            }
        }
    }
}

@Composable
private fun ConnectionListRow(name: String, status: String, method: String,
                              action: @Composable () -> Unit, details: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1.4f), color = Color.White)
        Text(status, Modifier.weight(1f), color = Color.White)
        Text(method, Modifier.weight(1.1f), color = Color.White)
        Box(Modifier.width(132.dp), contentAlignment = Alignment.Center) { action() }
        Box(Modifier.width(72.dp), contentAlignment = Alignment.Center) { details() }
    }
}

@Composable
private fun PrimaryConnectionSettings() {
    if (NativeSessionHost.canSelectLinuxRecovery.value)
        Button(onClick = { NativeSessionHost.selectConnection(LinuxConnectionProfile.ID) }) { Text("前回の Linux の処理を回収") }
    LinuxConnectionSettings()
}

@Composable
private fun LinuxConnectionForm(previous: LauncherConnection.Linux, saved: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val name = previous.name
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
private fun AddWindowsConnection(previous: LauncherConnection.Windows? = null, saved: () -> Unit) {
    val focus = LocalFocusManager.current
    var name by remember { mutableStateOf(previous?.name.orEmpty()) }
    var host by remember { mutableStateOf(previous?.host.orEmpty()) }
    var port by remember { mutableStateOf(previous?.port?.toString() ?: "3389") }
    var username by remember { mutableStateOf(previous?.username.orEmpty()) }
    var certificate by remember { mutableStateOf(previous?.certificate.orEmpty()) }
    var alias by remember { mutableStateOf("") }
    var appName by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf(previous?.apps.orEmpty()) }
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
            username.trim(), certificate.trim().lowercase().ifBlank { null }, apps, previous) { success ->
            busy = false
            if (success) saved()
        }
    }) { Text("Windows 接続先を保存") }
}

@Composable
internal fun ConnectionInput(label: String, value: String, change: (String) -> Unit, limit: Int, enabled: Boolean = true) {
    ConnectionField(value, { change(it.take(limit)) }, label, enabled = enabled, modifier = Modifier.fillMaxWidth())
}
