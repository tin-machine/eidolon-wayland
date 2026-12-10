package io.github.tinmachine.eidolon

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect

/** 公開鍵だけをclipboardへ送る。秘密鍵はこのUIへ渡さない。 */
@Composable fun ConnectionSettings(openShelf: () -> Unit) {
    val state=NativeSessionHost.connectionUi.value
    val context=LocalContext.current
    val focus=LocalFocusManager.current
    LaunchedEffect(NativeSessionHost.launcherFocusReset.value) {focus.clearFocus(force=true)}
    val linux=NativeSessionHost.selectedConnection.value==LinuxConnectionProfile.ID
    Text("接続先: ${NativeSessionHost.connectionTarget.value}",color=Color.White)
    Row {
        Button(enabled=state.canSave && linux,onClick={NativeSessionHost.selectConnection("termux-local")}) {Text("このQuestのTermuxを選ぶ")}
        Button(enabled=!linux && (state.canSave || NativeSessionHost.canSelectLinuxRecovery.value),onClick={NativeSessionHost.selectConnection(LinuxConnectionProfile.ID)}) {
            Text(if(NativeSessionHost.canSelectLinuxRecovery.value) "Linuxの回収先を選ぶ" else "別のLinuxを選ぶ")
        }
    }
    if(!state.canSave) Text("接続先の変更は、前の接続・ウィンドウ・回収の終了確認後にできます。",color=Color.White)
    var expanded by remember {mutableStateOf(false)}
    Button(onClick={expanded=!expanded;NativeSessionHost.resetInput()}) {Text(if(expanded) "接続設定を閉じる" else "接続設定・初回ペアリング")}
    LauncherConnectionSettings(openShelf)
    if(!expanded) return
    GuiSessionPolicySettings()
    if(linux) { LinuxConnectionSettings();return }
    var username by remember(state.savedToken) {mutableStateOf(state.username)}
    var hostKey by remember(state.savedToken) {mutableStateOf(state.hostKey)}
    var confirmed by remember(username,hostKey,state.savedToken) {mutableStateOf(false)}
    val proposed=runCatching {ConnectionProfile.parse(username,hostKey)}.getOrNull()
    Column {
        Text("1. APKの公開鍵をTermuxに登録します",color=Color.White)
        SelectionContainer {Text(state.publicKey.ifEmpty {"公開鍵を準備中"},color=Color.White)}
        Button(enabled=state.publicKey.isNotEmpty(),onClick={
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Eidolon public key",state.publicKey))
        }) {Text("APK公開鍵をコピー")}
        Text("Termuxで eidolon-pair に公開鍵を渡し、表示されたusernameとhost_keyを以下へ貼り付けます。",color=Color.White)
        Text("2. Termuxの公開情報を入力します（端末内の127.0.0.1:8022へ接続）",color=Color.White)
        OutlinedTextField(value=username,onValueChange={username=it.take(64)},label={Text("Termux username")},singleLine=true,enabled=state.canSave)
        OutlinedTextField(value=hostKey,onValueChange={hostKey=it.take(4096)},label={Text("host_key（ssh-ed25519 …）")},enabled=state.canSave)
        Text(if(proposed==null) "usernameとEd25519公開ホスト鍵を入力してください" else "照合する指紋: ${proposed.fingerprint}",color=Color.White)
        if(state.hostKey.isNotEmpty()) Text("保存済みの指紋: ${ConnectionProfile.fingerprint(state.hostKey)}",color=Color.White)
        Row {
            Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=state.canSave && proposed!=null)
            Text("Termuxのhost_fingerprintと一致することを確認しました",color=Color.White)
        }
        Button(enabled=state.canSave && proposed!=null && confirmed,onClick={
            NativeSessionHost.saveConnection(username,hostKey,state.savedToken,confirmed)
        }) {Text(if(state.savedToken.isEmpty()) "接続設定を保存" else "確認した鍵・接続設定へ変更")}
        if(!state.canSave) Text("接続を切断し、前回の終了確認が済むと保存できます。",color=Color.White)
        Text(state.message,color=Color.White)
    }
}

@Composable private fun GuiSessionPolicySettings() {
    var saved by remember { mutableStateOf(NativeSessionHost.guiSessionPolicy) }
    var draft by remember { mutableStateOf(saved.minutes.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    Text("GUI アプリの無応答時の待機時間（分）", color = Color.White)
    Row {
        for (minutes in listOf(5, 15, 60)) {
            Button(onClick = { draft = minutes.toString(); error = null }) { Text("$minutes 分") }
        }
    }
    OutlinedTextField(
        value = draft,
        onValueChange = { draft = it; error = null },
        label = { Text("1〜1440 分") },
        singleLine = true,
        isError = error != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = { Text(error ?: "保存済み ${saved.minutes} 分。次回起動するアプリから適用") },
    )
    Button(onClick = {
        error = when (NativeSessionHost.saveGuiSessionPolicy(draft)) {
            GuiSessionPolicyStore.SaveResult.Saved -> {
                saved = NativeSessionHost.guiSessionPolicy
                draft = saved.minutes.toString()
                null
            }
            GuiSessionPolicyStore.SaveResult.InvalidInput -> "1〜1440 の整数を入力してください"
            GuiSessionPolicyStore.SaveResult.WriteFailed -> "待機時間を保存できませんでした"
        }
    }) { Text("待機時間を保存") }
}

@Composable private fun UbuntuSystemdConnectionSettings(canSave: Boolean) {
    val settings = NativeSessionHost.ubuntuSystemdSettings.value
    if (!settings.supported) return
    var editing by remember(settings.storage) { mutableStateOf(false) }
    var path by remember(settings.pin, settings.storage) { mutableStateOf(settings.pin?.path.orEmpty()) }
    var digest by remember(settings.pin, settings.storage) { mutableStateOf(settings.pin?.sha256.orEmpty()) }
    var confirmed by remember(path, digest, settings.storage) { mutableStateOf(false) }
    val pin = remember(path, digest) { runCatching { UbuntuSystemdPin(path, digest) }.getOrNull() }
    Button(onClick = { editing = !editing }) {
        Text(if (settings.pin == null) "Ubuntu systemd の起動設定" else "Ubuntu systemd を使用中")
    }
    if (!editing) return
    Text("Chrome は Quest 専用の新しいプロファイルを使用します", color = Color.White)
    OutlinedTextField(path, { path = it.take(1024) }, label = { Text("Ubuntu 上の Waypipe の絶対パス") },
        singleLine = true, enabled = canSave)
    OutlinedTextField(digest, { digest = it.take(64) }, label = { Text("Waypipe の SHA-256") },
        singleLine = true, enabled = canSave)
    Row {
        Checkbox(checked = confirmed, onCheckedChange = { confirmed = it }, enabled = canSave)
        Text("Ubuntu で Waypipe の SHA-256 を照合しました", color = Color.White)
    }
    Button(enabled = canSave && confirmed && pin != null,
        onClick = { NativeSessionHost.saveUbuntuSystemd(settings.storage, pin) }) { Text("Ubuntu systemd に切り替える") }
    if (settings.pin != null) {
        Button(enabled = canSave, onClick = { NativeSessionHost.saveUbuntuSystemd(settings.storage, null) }) {
            Text("元の起動方式に戻す")
        }
    }
    settings.message?.let { Text(it, color = Color.White) }
}

@Composable private fun LinuxConnectionSettings() {
    val state=NativeSessionHost.linuxConnectionUi.value
    val context=LocalContext.current
    UbuntuSystemdConnectionSettings(state.canSave)
    var editingBackend by remember(state.backend,state.settingsCapture) {mutableStateOf(state.backend)}
    var name by remember(state.savedBinding) {mutableStateOf(state.displayName)}
    var host by remember(state.savedBinding) {mutableStateOf(state.host)}
    var port by remember(state.savedBinding) {mutableStateOf(state.port)}
    var username by remember(state.savedBinding) {mutableStateOf(state.username)}
    var hostKey by remember(state.savedBinding) {mutableStateOf(state.hostKey)}
    var confirmed by remember(name,host,port,username,hostKey,state.savedBinding) {mutableStateOf(false)}
    val draft=LinuxConnectionDraft(name,host,port,username,hostKey)
    // 入力検証だけ。保存時はHostが実installationと現在bindingを別途捕捉する。
    val proposed=runCatching {LinuxConnectionProfile.propose(draft,"0".repeat(32),null)}.getOrNull()
    val ipv4=proposed?.let {LinuxConnectionProfile.endpointSupport(it)==LinuxConnectionProfile.EndpointSupport.IPV4}==true
    var pins by remember(state.pinsToken,state.savedBinding) {mutableStateOf(state.pinsJson)}
    var pinsConfirmed by remember(pins,state.pinsToken,state.savedBinding) {mutableStateOf(false)}
    val validPins=runCatching {LinuxDesktopPins.parse(pins)}.isSuccess
    var v3 by remember(state.settingsCapture) {mutableStateOf(state.v3Json)}
    var v3Confirmed by remember(v3,state.settingsCapture) {mutableStateOf(false)}
    var switchConfirmed by remember(state.settingsCapture) {mutableStateOf(false)}
    val v3Bytes=v3.toByteArray(Charsets.UTF_8).size
    val validV3=remember(v3) {runCatching {LinuxDesktopV3Config.parse(v3)}.isSuccess}
    val profileEditable=state.canSave && (editingBackend==LinuxDesktopBackend.V3 || state.backend!=LinuxDesktopBackend.V3)
    Column {
        Text(when(state.settingsStatus) {
            "READY_V3" -> "保存済みの版: Linux Desktop v3"
            "READY_V2" -> "保存済みの版: Linux Desktop v2"
            "LEGACY_V2" -> "保存済みの版: Linux Desktop v2（既存設定）"
            "SAVE_PENDING" -> "有効化待ち: 元の設定保存を再開してください"
            "BLOCKED" -> "設定不一致: 保存内容を利用できません"
            else -> "Linux Desktopの版は未設定です"
        },color=Color.White)
        Row {
            Button(enabled=state.canSave,onClick={editingBackend=LinuxDesktopBackend.V3}) {Text("v3 / Linuxアプリの設定")}
            Button(enabled=state.canSave,onClick={editingBackend=LinuxDesktopBackend.V2}) {Text("v2 / 固定GTKの設定")}
        }
        if(state.canResume) Button(onClick={NativeSessionHost.resumeLinuxSettings(state.settingsCapture)}) {Text("元の設定保存を再開")}
        if(state.savePhase!="idle" && state.savePhase!="committed") {
            Text(when(state.savePhase) {
                "origin_stopping","runtime_stopping" -> "保存前に、前のアプリとRuntimeを回収しています"
                "recovery_required","recovering" -> "前回の回収を確認しています。設定はまだ保存していません"
                "publishing" -> "設定の保存と読み戻しを確認しています"
                else -> "設定保存は未完了です。表示された再開方法を確認してください"
            },color=Color.White)
            if(NativeSessionHost.launcherUi.value.canRecover)
                Button(onClick={NativeSessionHost.recoverLinuxDesktop()}) {Text("元の処理を回収する")}
        }
        LinuxDesktopV3Messages.settingsReason(state.firstFailure)?.let {Text("最初の失敗: $it",color=Color(0xFFFFD59E))}
        LinuxDesktopV3Messages.reason(state.cleanupFailure)?.let {Text("回収の未完了: $it",color=Color(0xFFFFD59E))}
        Text("1. このLinux接続用の公開鍵を登録します",color=Color.White)
        Text("Termux用とは別の鍵です。接続先ユーザーのSSH公開鍵認証へ登録してください。",color=Color.White)
        SelectionContainer {Text(state.publicKey.ifEmpty {"公開鍵を準備中"},color=Color.White)}
        Button(enabled=state.publicKey.isNotEmpty(),onClick={
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Eidolon Linux public key",state.publicKey))
        }) {Text("Linux用公開鍵をコピー")}
        Text("2. 接続先と、別経路で照合したホスト鍵を保存します",color=Color.White)
        ConnectionField(name,{name=it.take(160)},"表示名",profileEditable)
        ConnectionField(host,{host=it.take(253)},"LinuxのIPv4アドレス",profileEditable)
        ConnectionField(port,{port=it.take(5)},"SSHポート",profileEditable)
        ConnectionField(username,{username=it.take(64)},"Linux username",profileEditable)
        ConnectionField(hostKey,{hostKey=it.take(4096)},"host_key（ssh-ed25519 …）",profileEditable,false)
        Text("この版の接続対象はIPv4です。DNS名・IPv6では接続できません。",color=Color.White)
        val fingerprint=proposed?.hostKey?.let {ConnectionProfile.fingerprint(it)}
        Text(fingerprint?.let {"照合する指紋: $it"} ?: "接続先とEd25519公開ホスト鍵を入力してください",color=Color.White)
        Row {
            Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=profileEditable && proposed!=null && ipv4)
            Text("接続先のホスト鍵の指紋と一致することを確認しました",color=Color.White)
        }
        if(editingBackend==LinuxDesktopBackend.V3) {
            Text("3. Linux Desktop v3の設定を読み込みます",color=Color.White)
            Text("対象の Ubuntu アカウント向けに出力した v3 設定 JSON を貼り付けてください。接続先と転送用ファイルをまとめて保存します。",color=Color.White)
            ConnectionField(v3,{v3=it},"v3設定JSON",state.canSave,false)
            Text("${v3Bytes} / ${LinuxDesktopV3Config.MAX_BYTES} bytes · ${if(validV3) "形式と照合値を確認しました" else "設定JSONを確認してください"}",color=Color.White)
            Row {
                Checkbox(checked=v3Confirmed,onCheckedChange={v3Confirmed=it},enabled=state.canSave && validV3)
                Text("接続先に用意した固定bundleの設定と一致します",color=Color.White)
            }
            Button(enabled=state.canSave && proposed!=null && ipv4 && confirmed && validV3 && v3Confirmed,onClick={
                NativeSessionHost.saveLinuxV3Configuration(draft,v3,state.settingsCapture,confirmed && v3Confirmed)
            }) {Text("接続先とv3設定を保存")}
            Text("保存前に実行中のアプリとRuntimeを回収します。未完了の場合は元の設定を保持し、必要な回収・再開操作を表示します。",color=Color.White)
        } else {
            if(state.backend==LinuxDesktopBackend.V3) Text("v2へ切り替えた後に接続先を編集できます。保存済みのv3設定は保持します。",color=Color.White)
            else Button(enabled=profileEditable && proposed!=null && ipv4 && confirmed,onClick={
                NativeSessionHost.saveLinuxConnection(draft,state.savedBinding,confirmed)
            }) {Text("Linux接続設定を保存")}
            Text("3. 固定GTKデモの転送用ファイルを確認します",color=Color.White)
            Text("固定builderの --print-pins で出力したJSONを貼り付けてください。接続先を変更した場合も再確認が必要です。",color=Color.White)
            ConnectionField(pins,{pins=it},"転送用ファイルの確認情報（JSON）",state.canSave,false)
            Text(if(state.pinsReady) "保存した接続先に対してv2確認情報があります" else "この接続先に対するv2確認情報の保存が必要です",color=Color.White)
            Row {
                Checkbox(checked=pinsConfirmed,onCheckedChange={pinsConfirmed=it},enabled=state.canSave && validPins && state.savedBinding.isNotEmpty())
                Text("接続先に用意した固定bundleの確認情報と一致します",color=Color.White)
            }
            Button(enabled=state.canSave && validPins && state.savedBinding.isNotEmpty() && pinsConfirmed,onClick={
                NativeSessionHost.saveLinuxPins(pins,state.savedBinding,state.pinsToken,pinsConfirmed)
            }) {Text(if(state.backend==LinuxDesktopBackend.V3) "v2転送情報を保存して切り替える" else "転送用ファイルの確認情報を保存")}
            if(state.backend==LinuxDesktopBackend.V3 && state.pinsReady) {
                Row {
                    Checkbox(checked=switchConfirmed,onCheckedChange={switchConfirmed=it},enabled=state.canSave)
                    Text("保存済みのv2確認情報を使い、v2へ切り替えます",color=Color.White)
                }
                Button(enabled=state.canSave && switchConfirmed,onClick={
                    NativeSessionHost.switchLinuxBackendV2(state.settingsCapture,switchConfirmed)
                }) {Text("保存済みv2設定へ切り替える")}
            }
        }
        Text(state.message,color=Color.White)
    }
}

@Composable internal fun ConnectionField(value:String,change:(String)->Unit,label:String,enabled:Boolean,singleLine:Boolean=true,
                                          modifier: Modifier = Modifier, password: Boolean = false) {
    val token=remember {"connection-${java.util.UUID.randomUUID()}"}
    DisposableEffect(token) {onDispose {NativeSessionHost.panelTextInput(token,false)}}
    OutlinedTextField(value=value,onValueChange=change,label={Text(label)},enabled=enabled,singleLine=singleLine,
        visualTransformation=if (password) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions=if (password) androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password) else androidx.compose.foundation.text.KeyboardOptions.Default,
        modifier=modifier.onFocusChanged {NativeSessionHost.panelTextInput(token,it.isFocused)})
}
