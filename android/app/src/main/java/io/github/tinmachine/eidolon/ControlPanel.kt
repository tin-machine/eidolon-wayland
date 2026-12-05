package io.github.tinmachine.eidolon

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import android.os.Build
import android.util.Log

@Composable
internal fun ControlPanel(
    chooseTheme: () -> Unit,
    allowTermux: () -> Unit,
    openTermux: () -> Unit,
    termuxServiceControls: @Composable () -> Unit,
    mouseEnabled: Boolean,
    toggleMouse: () -> Unit,
    hudEnabled: () -> Boolean,
    toggleHud: () -> Unit,
    recenterHud: () -> Unit,
    hudRotation: () -> Boolean,
    toggleHudRotation: () -> Unit,
    hudPreset: HudPreset,
    selectHudPreset: (HudPreset) -> Unit,
    launcherControls: @Composable () -> Unit = {},
    openDetailsRequest: Int = 0,
    anchorControls: @Composable (restoring: Boolean) -> Unit,
) {
    var clicks by remember { mutableIntStateOf(0) }
    var details by remember { mutableStateOf(false) }
    var category by remember { mutableStateOf(SettingsRoute.TOP) }
    val settings = NativeSessionHost.settingsNavigation.value
    LaunchedEffect(settings) {
        if (settings.sequence != 0L) {
            category = if (settings.route == SettingsRoute.HAND_TAP) SettingsRoute.TOP else settings.route
            details = settings.route != SettingsRoute.HAND_TAP
        }
    }
    fun shows(route: SettingsRoute) = category == SettingsRoute.TOP || category == route
    LaunchedEffect(openDetailsRequest) {
        if (openDetailsRequest != 0) {
            NativeSessionHost.launcherExpanded.value = false
            category = SettingsRoute.TOP
            details = true
        }
    }
    val launcherShowing = NativeSessionHost.launcherExpanded.value
    SideEffect {
        NativeSessionHost.shownSettings.value = category.takeIf { details && !launcherShowing }
    }
    DisposableEffect(Unit) {
        onDispose { NativeSessionHost.shownSettings.value = null }
    }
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
            Button(onClick=toggleMouse) {
                Text(if (mouseEnabled) "マウス ON · Ctrl+Alt+M" else "マウス OFF · Ctrl+Alt+M")
            }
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
        if(!details) {
            Text(device.summary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(device.networkSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall,maxLines=2,
                overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text("接続先: ${NativeSessionHost.connectionTarget.value} · ${NativeSessionHost.connectionSummary.value}",color=Color.White,style=MaterialTheme.typography.bodySmall,maxLines=2)
            if(linux) Text(if(launcher.v3) "Linuxアプリ · 切断や通信が途絶えると未保存の作業も終了します"
                else "固定GTKデモ · 切断・lease失効で未保存の作業も終了します",color=Color(0xFFFFD59E),style=MaterialTheme.typography.bodySmall)
        }
        Button(onClick={details=!details; if (details) category = SettingsRoute.TOP}) {Text(if(details) "設定と詳細を閉じる" else "設定と詳細")}
        if(details) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
            if (category != SettingsRoute.TOP) Button(onClick = { category = SettingsRoute.TOP }) { Text("設定トップ") }
            if (category == SettingsRoute.TOP) {
                SettingsRoute.entries.filter { it != SettingsRoute.TOP }.chunked(3).forEach { routes ->
                    Row {
                        routes.forEach { route ->
                            TextButton(onClick = {
                                if (route == SettingsRoute.HAND_TAP) NativeSessionHost.openSettings(route)
                                else category = route
                            }) { Text(route.label) }
                        }
                    }
                }
            } else Text(category.label, color = Color.White, style = MaterialTheme.typography.titleMedium)
            if (shows(SettingsRoute.DIAGNOSTICS)) {
                Text(device.summary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text(device.processCpuSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text(device.processPssSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text(device.thermalSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text(device.dataFilesystemSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text(device.networkSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text("接続先: ${NativeSessionHost.connectionTarget.value} · ${NativeSessionHost.connectionSummary.value}",color=Color.White,style=MaterialTheme.typography.bodySmall)
                Text("Runtime: ${NativeSessionHost.summary.value}",color=Color.White)
                Text(NativeSessionHost.credentialSummary.value,color=Color.White)
            }
            if (shows(SettingsRoute.CONNECTIONS)) ConnectionSettings()
            if (shows(SettingsRoute.WRIST) && category != SettingsRoute.TOP) launcherControls()
            if (shows(SettingsRoute.LAYOUT)) WorkingSetControls()
            if (shows(SettingsRoute.TERMUX)) {
                if(!linux) Button(onClick=allowTermux) {Text("Termux連携を許可")}
                termuxServiceControls()
            }
            if (shows(SettingsRoute.LAYOUT)) {
                for (window in NativeSessionHost.windowChoices.value) {
                    Text("ウィンドウ ${window.window} · 初期枠: ${WindowBudget.position(window.slot)}",color=Color.White)
                    if(window.ambiguous) Text("同じアプリを複数開いているため、配置は今回の接続中に保持します",color=Color.White)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Button(onClick={NativeSessionHost.selectWindow(window)}) { Text("配置の対象にする") }
                        Button(onClick={NativeSessionHost.focusTerminal(window)}) { Text("ここへ入力") }
                        Button(onClick={NativeSessionHost.closeWindow(window)}) { Text("閉じる") }
                    }
                }
                Text(NativeSessionHost.workspaceSummary.value,color=Color.White)
            }
            if (shows(SettingsRoute.DIAGNOSTICS)) {
                val observing = NativeSessionHost.workloadObservation.value
                Button(onClick={NativeSessionHost.setWorkloadObservation(!observing)}) {
                    Text(if(observing) "負荷の計測を停止" else "負荷の計測を再開")
                }
            }
            if (shows(SettingsRoute.APPEARANCE)) {
                val theme = NativeSessionHost.themeUi.value
                Text(theme.message, color=Color.White)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(onClick={NativeSessionHost.setTheme("off")}) { Text("装飾なし") }
                    Button(onClick={NativeSessionHost.setTheme("builtin")}) { Text("Cyan Orbit") }
                    Button(enabled=theme.imported,onClick={NativeSessionHost.setTheme("imported")}) { Text("読み込んだテーマ") }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(onClick={chooseTheme()}) { Text("テーマZIPを読み込む") }
                    Button(enabled=!theme.loading,onClick={NativeSessionHost.setTheme(theme.selection,!theme.reduced)}) {
                        Text(if(theme.reduced) "アニメーションを有効に" else "動きを抑える")
                    }
                }
                val summon = NativeSessionHost.summonPreferences.value
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp), verticalAlignment=Alignment.CenterVertically) {
                    Text("呼び寄せ距離 ${summon.distanceCm} cm", color=Color.White)
                    val closer = summon.copy(distanceCm = summon.distanceCm - 5)
                    val farther = summon.copy(distanceCm = summon.distanceCm + 5)
                    TextButton(enabled = closer.valid, onClick = { NativeSessionHost.setSummonPreferences(closer) }) { Text("近く") }
                    TextButton(enabled = farther.valid, onClick = { NativeSessionHost.setSummonPreferences(farther) }) { Text("遠く") }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp), verticalAlignment=Alignment.CenterVertically) {
                    Text("目線より ${summon.belowEyeCm} cm 下", color=Color.White)
                    val higher = summon.copy(belowEyeCm = summon.belowEyeCm - 2)
                    val lower = summon.copy(belowEyeCm = summon.belowEyeCm + 2)
                    TextButton(enabled = higher.valid, onClick = { NativeSessionHost.setSummonPreferences(higher) }) { Text("上へ") }
                    TextButton(enabled = lower.valid, onClick = { NativeSessionHost.setSummonPreferences(lower) }) { Text("下へ") }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(onClick={NativeSessionHost.setBackground("passthrough")}) { Text("現実を背景に") }
                    Button(onClick={NativeSessionHost.setBackground("virtual")}) { Text("単色の背景に") }
                }
            }
            if (shows(SettingsRoute.SHORTCUTS)) InputShortcutSettings()
            if (shows(SettingsRoute.KEYBOARD)) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(onClick={NativeSessionHost.setKeyboardLayout("us")}) { Text("US配列") }
                Button(onClick={NativeSessionHost.setKeyboardLayout("jis")}) { Text("JIS配列") }
            }
            if (shows(SettingsRoute.HUD)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = toggleHud) { Text(if (hudEnabled()) "HUD を非表示" else "HUD を表示") }
                    if (hudEnabled()) Button(onClick = recenterHud) { Text("HUD を置き直す") }
                }
                if (hudEnabled()) {
                    var chooseHud by remember { mutableStateOf(false) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { chooseHud = !chooseHud }) { Text(hudPreset.label) }
                        Button(onClick = toggleHudRotation) {
                            Text(if (hudRotation()) "警告の動きを停止" else "警告の動きを有効に")
                        }
                    }
                    if (chooseHud) Column {
                        HudPreset.entries.filter { it != HudPreset.IMPORTED || NativeSessionHost.themeUi.value.importedHud != null }.forEach { preset ->
                            TextButton(enabled = preset != hudPreset, onClick = {
                                selectHudPreset(preset)
                                chooseHud = false
                            }) { Text(preset.label) }
                        }
                    }
                }
            }
            if (shows(SettingsRoute.LAYOUT)) {
                Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={if(NativeSessionHost.layoutEditing.value) NativeSessionHost.finishLayoutEditing() else NativeSessionHost.setLayoutEditing(true)}) {
                    Text(if(NativeSessionHost.layoutEditing.value) "配置を確定して入力へ戻る" else "配置を編集")
                }
                if(NativeSessionHost.layoutEditing.value) {
                    Text("グリップで移動できます。ボタンは選択したパネルに適用します。",color=Color.White)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Button(onClick={NativeSessionHost.nudgePose(x=-.1)}) { Text("左") }
                        Button(onClick={NativeSessionHost.nudgePose(x=.1)}) { Text("右") }
                        Button(onClick={NativeSessionHost.nudgePose(y=.1)}) { Text("上") }
                        Button(onClick={NativeSessionHost.nudgePose(y=-.1)}) { Text("下") }
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Button(onClick={NativeSessionHost.nudgePose(z=-.1)}) { Text("手前") }
                        Button(onClick={NativeSessionHost.nudgePose(z=.1)}) { Text("奥") }
                        Button(onClick={NativeSessionHost.nudgePose(yaw=-15.0)}) { Text("角度 −15°") }
                        Button(onClick={NativeSessionHost.nudgePose(yaw=15.0)}) { Text("角度 +15°") }
                    }
                }
                anchorControls(false)
                Text(NativeSessionHost.layoutSummary.value,color=Color.White)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.resizeTerminal(800,600)}) { Text("800×600") }
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.resizeTerminal(1024,768)}) { Text("1024×768") }
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.resizeTerminal(1280,720)}) { Text("1280×720") }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.setPhysicalSize(.96,.72)}) { Text("小さく表示") }
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.setPhysicalSize(1.2,.9)}) { Text("標準表示") }
                    Button(enabled=NativeSessionHost.layoutAvailable.value,onClick={NativeSessionHost.setPhysicalSize(1.44,1.08)}) { Text("大きく表示") }
                }
            }
            if (shows(SettingsRoute.DIAGNOSTICS)) {
                Button(onClick = { NativeSessionHost.resetInput() }) { Text("操作パネルへ戻る") }
                Button(onClick = { NativeSessionHost.disconnect() }) { Text("接続を閉じる") }
                Text("Spatial SDK 0.15.0 · Android API ${Build.VERSION.SDK_INT}", color = Color.White)
                Button(onClick = {
                    clicks++
                    Log.i("EidolonPhase0", "panel_click count=$clicks version=${BuildConfig.VERSION_CODE}")
                }) { Text("確認 / Verify ($clicks)") }
                Button(onClick = { NativeSessionHost.requestSnapshot() }) { Text("診断を保存 / Snapshot") }
            }
        }
    }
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
