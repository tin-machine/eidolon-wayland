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
internal fun WorkspaceInputControls(mouseEnabled: Boolean, toggleMouse: () -> Unit) {
    val input = NativeSessionHost.inputStatus.value
    Text(input.message)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = TerminalImeController.activeState.value || NativeSessionHost.imeAvailable.value,
            onClick = { TerminalImeController.toggle() }) { Text("Linux 窓の IME · ${ImeShortcut.LABEL}") }
        MouseToggle(mouseEnabled, toggleMouse)
        if (input.action == InputStatus.Action.FINISH_EDITING)
            TextButton(onClick = { NativeSessionHost.finishLayoutEditing() }) { Text(input.actionLabel) }
    }
    for (window in NativeSessionHost.windowChoices.value.filter { it.slot != null })
        TextButton(enabled = !NativeSessionHost.layoutEditing.value, onClick = { NativeSessionHost.focusTerminal(window) }) {
            Text("窓 ${window.window} へ入力")
        }
}

@Composable
internal fun WorkspaceConnectionControls() {
    val launcher = NativeSessionHost.launcherUi.value
    if (NativeSessionHost.selectedConnection.value == LinuxConnectionProfile.ID) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (launcher.canInspect) Button(onClick = { NativeSessionHost.inspectLinuxDesktop() }) { Text("アプリを確認") }
            if (launcher.canRecover) Button(onClick = { NativeSessionHost.recoverLinuxDesktop() }) { Text("前回の回収") }
            if (launcher.canConnect) Button(onClick = { NativeSessionHost.connect() }) { Text("Linuxへ接続") }
            if (launcher.canStop) Button(onClick = { NativeSessionHost.disconnect() }) { Text("停止・切断") }
        }
    } else if (NativeSessionHost.terminalBusy.value)
        TextButton(onClick = { NativeSessionHost.disconnect() }) { Text("Termux 接続を取り消す") }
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
