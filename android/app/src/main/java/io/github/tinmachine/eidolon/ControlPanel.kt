package io.github.tinmachine.eidolon

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
internal fun ControlPanel(
    allowTermux: () -> Unit,
    openTermux: () -> Unit,
    mouseEnabled: Boolean,
    toggleMouse: () -> Unit,
    youtube: (YouTubeLink, Boolean) -> Unit,
    openOutline: () -> Unit,
    openNativeTerminal: () -> Unit,
    launcherControls: @Composable () -> Unit = {},
    anchorControls: @Composable (restoring: Boolean) -> Unit,
) {
    val input=NativeSessionHost.inputStatus.value
    val device=NativeSessionHost.deviceMetrics.value
    val linux=NativeSessionHost.selectedConnection.value==LinuxConnectionProfile.ID
    val launcher=NativeSessionHost.launcherUi.value
    Column(Modifier.fillMaxSize().background(Color(0xFF102331)).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp), horizontalAlignment=Alignment.CenterHorizontally) {
        if (NativeSessionHost.launcherExpanded.value) {
            LauncherSettings(
                Modifier.fillMaxSize(),
                launcherControls = launcherControls,
                youtube = youtube,
                openConnectionSettings = {
                    NativeSessionHost.openSettings(SettingsRoute.CONNECTIONS)
                },
            )
            return@Column
        }
        Text("Eidolon · Build ${BuildConfig.VERSION_CODE}",color=Color(0xFF67E8C3),style=MaterialTheme.typography.titleMedium)
        Text(input.message,color=if(input.reason=="READY") Color(0xFF67E8C3) else Color(0xFFFFD59E),style=MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            if(linux) {
                if(launcher.canInspect) Button(onClick={NativeSessionHost.inspectLinuxDesktop()}) {Text("アプリを確認")}
                else if(launcher.canRecover) Button(onClick={NativeSessionHost.recoverLinuxDesktop()}) {Text("前回の回収")}
                else Button(enabled=launcher.canConnect,onClick={NativeSessionHost.connect()}) {Text("Linuxへ接続")}
                if(launcher.canStop) Button(onClick={NativeSessionHost.disconnect()}) {Text("停止・切断")}
            } else Button(onClick={NativeSessionHost.openTerminal()}) {Text("ターミナルを開く")}
            Button(onClick=openNativeTerminal) {Text("専用端末 · Termux")}
            if (BuildConfig.DEBUG) Button(onClick=openOutline) {Text("文字輪郭 PoC")}
            Button(onClick={NativeSessionHost.showLauncher()}) {Text("アプリ")}
            if(!linux && NativeSessionHost.terminalBusy.value) Button(onClick={NativeSessionHost.disconnect()}) {Text("取消")}
            when(input.action) {
                InputStatus.Action.FINISH_EDITING -> Button(onClick={NativeSessionHost.finishLayoutEditing()}) {Text(input.actionLabel)}
                else -> Unit
            }
        }
        val visible=NativeSessionHost.windowChoices.value.filter {it.slot!=null}
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Button(enabled=TerminalImeController.activeState.value || NativeSessionHost.imeAvailable.value,
                onClick={TerminalImeController.toggle()}) {
                Text(if(TerminalImeController.activeState.value) "IME入力を終了 · ${ImeShortcut.LABEL}" else "IME入力 · ${ImeShortcut.LABEL}")
            }
            MouseToggle(mouseEnabled, toggleMouse)
        }
        if(!linux && NativeSessionHost.termuxHelp.value) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Button(onClick=allowTermux) {Text("Termux連携を許可")}
            Button(onClick=openTermux) {Text("Termuxを開く")}
        }
        if(visible.isNotEmpty()) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for(window in visible) Button(enabled=!NativeSessionHost.layoutEditing.value,onClick={NativeSessionHost.focusTerminal(window)}) {
                Text("窓 ${window.window} へ入力")
            }
        }
        anchorControls(true)
        Text(device.summary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
        Text(device.networkSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall,maxLines=2,
            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text("接続先: ${NativeSessionHost.connectionTarget.value} · ${NativeSessionHost.connectionSummary.value}",color=Color.White,style=MaterialTheme.typography.bodySmall,maxLines=2)
        if(linux) Text(if(launcher.v3) "Linuxアプリ · 切断や通信が途絶えると未保存の作業も終了します"
            else "固定GTKデモ · 切断・lease失効で未保存の作業も終了します",color=Color(0xFFFFD59E),style=MaterialTheme.typography.bodySmall)
        Button(onClick = { NativeSessionHost.openSettings(SettingsRoute.TOP) }) { Text("設定と詳細") }
    }
}

@Composable
internal fun MouseToggle(enabled: Boolean, onToggle: () -> Unit) {
    Button(onClick = onToggle) { Text(if (enabled) "マウス ON · Ctrl+Alt+M" else "マウス OFF · Ctrl+Alt+M") }
}

@Composable
internal fun MousepadAnchorControls(anchor: MousepadAnchor, restoring: Boolean) {
    val state = anchor.ui.value
    if (state.restoring != restoring) return
    if (state.message.isNotEmpty()) Text(state.message, color = Color.White)
    if (state.canSave) Button(onClick = anchor::save) { Text("Mousepad を現在の位置に固定") }
    if (state.canRemove) Button(onClick = anchor::remove) { Text("Mousepad の固定を解除") }
    if (state.canRetry || state.canUseTemporaryPosition) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.canRetry) Button(onClick = anchor::retry) { Text("固定位置を再検索") }
            if (state.canUseTemporaryPosition) {
                Button(onClick = anchor::useTemporaryPosition) { Text("今回は現在の位置で操作") }
            }
        }
    }
}
