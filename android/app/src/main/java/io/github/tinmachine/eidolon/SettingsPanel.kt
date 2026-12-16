package io.github.tinmachine.eidolon

import android.os.Build
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class SettingsPage(val title: String, vararg val sections: SettingsRoute) {
    CONNECTION("接続", SettingsRoute.CONNECTIONS, SettingsRoute.TERMUX),
    APPEARANCE("外観と演出", SettingsRoute.APPEARANCE),
    INPUT("入力", SettingsRoute.KEYBOARD, SettingsRoute.SHORTCUTS),
    WORKSPACE("窓と配置", SettingsRoute.LAYOUT),
    LAUNCHER("HUD・ランチャー", SettingsRoute.WRIST, SettingsRoute.HUD),
    DIAGNOSTICS("診断", SettingsRoute.DIAGNOSTICS);

    companion object {
        fun forRoute(route: SettingsRoute): SettingsPage =
            if (route == SettingsRoute.TOP) CONNECTION else entries.single { route in it.sections }
    }
}

@Composable
internal fun SettingsPanel(
    route: SettingsRoute,
    onPage: (SettingsRoute) -> Unit,
    onClose: () -> Unit,
    sectionContent: @Composable (SettingsRoute) -> Unit,
) {
    val page = SettingsPage.forRoute(route)
    Surface(color = Color(0xFF102331), contentColor = MaterialTheme.colorScheme.onSurface) {
        Column(Modifier.fillMaxSize().padding(20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Eidolon の設定", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                OutlinedButton(onClick = onClose) { Text("設定を閉じる") }
            }
            HorizontalDivider(Modifier.padding(vertical = 10.dp))
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                SettingsScrollColumn(Modifier.width(205.dp), 5.dp) {
                    for (item in SettingsPage.entries) {
                        val select = { onPage(item.sections.first()) }
                        if (item == page) {
                            FilledTonalButton(onClick = select, modifier = Modifier.fillMaxWidth()) { Text(item.title) }
                        } else {
                            TextButton(onClick = select, modifier = Modifier.fillMaxWidth()) { Text(item.title) }
                        }
                    }
                }
                key(route) {
                    SettingsScrollColumn(Modifier.weight(1f), 12.dp) {
                        Text(page.title, style = MaterialTheme.typography.titleLarge)
                        // A direct launcher shortcut puts its own section at the top of the page.
                        if (page == SettingsPage.CONNECTION) {
                            sectionContent(if (route == SettingsRoute.TERMUX) route else SettingsRoute.CONNECTIONS)
                        } else for (section in page.sections.sortedBy { it != route }) {
                            if (page.sections.size > 1) Text(section.label, style = MaterialTheme.typography.titleMedium)
                            sectionContent(section)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScrollColumn(
    modifier: Modifier,
    spacing: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    Box(modifier.fillMaxHeight()) {
        Column(Modifier.fillMaxSize().padding(end = 24.dp).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(spacing), content = content)
        if (scroll.maxValue in 1 until Int.MAX_VALUE) {
            SettingsScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
        }
    }
}

@Composable
private fun SettingsScrollBar(scroll: ScrollState, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = .20f)
    val thumb = MaterialTheme.colorScheme.primary
    fun thumbHeight(height: Float, minimum: Float): Float =
        (height * (height / (height + scroll.maxValue))).coerceIn(minOf(minimum, height), height)
    Canvas(modifier.fillMaxHeight().width(24.dp).pointerInput(scroll) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val height = size.height.toFloat()
            val handle = thumbHeight(height, 28.dp.toPx())
            val travel = height - handle
            if (travel <= 0f || scroll.maxValue == 0) return@awaitEachGesture
            val top = travel * (scroll.value.toFloat() / scroll.maxValue)
            val offset = if (down.position.y in top..(top + handle)) down.position.y - top else handle / 2
            fun move(y: Float) {
                val target = ((y - offset) / travel).coerceIn(0f, 1f) * scroll.maxValue
                scroll.dispatchRawDelta(target - scroll.value)
            }
            down.consume()
            move(down.position.y)
            do {
                val drag = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                move(drag.position.y)
                drag.consume()
            } while (drag.pressed)
        }
    }) {
        val width = 6.dp.toPx()
        val left = (size.width - width) / 2
        val handle = thumbHeight(size.height, 28.dp.toPx())
        val top = (size.height - handle) * (scroll.value.toFloat() / scroll.maxValue.coerceAtLeast(1))
        val radius = CornerRadius(width / 2)
        drawRoundRect(track, Offset(left, 0f), Size(width, size.height), radius)
        drawRoundRect(thumb, Offset(left, top), Size(width, handle), radius)
    }
}

@Composable
internal fun SettingsSection(
    section: SettingsRoute,
    chooseTheme: () -> Unit,
    allowTermux: () -> Unit,
    termuxServiceControls: @Composable () -> Unit,
    hud: QuestStatusHud,
    motion: WindowMotionSettings,
    playMotionPreview: (WindowMotionPlayback) -> Unit,
    cancelMotionPreview: () -> Unit,
    mouseControls: @Composable () -> Unit,
    closeSettings: () -> Unit,
    openShelf: (LauncherSource) -> Unit,
    launcherControls: @Composable () -> Unit,
    anchorControls: @Composable (Boolean) -> Unit,
    spatialInputControls: @Composable () -> Unit,
) {
    when (section) {
        SettingsRoute.CONNECTIONS, SettingsRoute.TERMUX -> LauncherConnectionSettings(
            section == SettingsRoute.TERMUX, openShelf, allowTermux, termuxServiceControls,
        )
        SettingsRoute.APPEARANCE -> {
            val theme = NativeSessionHost.themeUi.value
            DisposableEffect(Unit) { onDispose(cancelMotionPreview) }
            WindowMotionControls(motion, theme, playMotionPreview)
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
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(onClick={NativeSessionHost.setBackground("passthrough")}) { Text("現実を背景に") }
                Button(onClick={NativeSessionHost.setBackground("virtual")}) { Text("単色の背景に") }
            }
        }
        SettingsRoute.KEYBOARD -> {
            mouseControls()
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button(onClick={NativeSessionHost.setKeyboardLayout("us")}) { Text("US配列") }
                Button(onClick={NativeSessionHost.setKeyboardLayout("jis")}) { Text("JIS配列") }
            }
        }
        SettingsRoute.SHORTCUTS -> {
            InputShortcutSettings()
            spatialInputControls()
        }
        SettingsRoute.LAYOUT -> {
            WindowDragControls()
            WorkingSetControls()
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
            for (choice in NativeSessionHost.footBackdropChoices.value) {
                Button(onClick = { NativeSessionHost.toggleFootBackdrop(choice) }) {
                    Text("Termux ${if (choice.slot == 0) 1 else choice.slot} · 窓 ${org.json.JSONObject(choice.target).getString("window")} · " + if (choice.transparent) "黒背景に戻す" else "背景透過に戻す")
                }
            }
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
                    Button(onClick={NativeSessionHost.nudgePose(z=-.3)}) { Text("手前") }
                    Button(onClick={NativeSessionHost.nudgePose(z=.3)}) { Text("奥") }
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
        SettingsRoute.WRIST -> {
            launcherControls()
        }
        SettingsRoute.HUD -> {
            Button(onClick = hud::toggleWindowMetrics) {
                Text("ウィンドー右側のメトリクス　" + if (hud.windowMetrics.value) "オン" else "オフ")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = hud::toggle) { Text(if (hud.enabled.value) "HUD を非表示" else "HUD を表示") }
                if (hud.enabled.value) Button(onClick = hud::recenter) { Text("HUD を置き直す") }
            }
            if (hud.enabled.value) {
                var chooseHud by remember { mutableStateOf(false) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { chooseHud = !chooseHud }) { Text(hud.preset.value.label) }
                    Button(onClick = hud::toggleRotation) {
                        Text(if (hud.rotation.value) "警告の動きを停止" else "警告の動きを有効に")
                    }
                }
                if (chooseHud) Column {
                    HudPreset.entries.filter { it != HudPreset.IMPORTED || NativeSessionHost.themeUi.value.importedHud != null }.forEach { preset ->
                        TextButton(enabled = preset != hud.preset.value, onClick = {
                            hud.selectPreset(preset)
                            chooseHud = false
                        }) { Text(preset.label) }
                    }
                }
            }
        }
        SettingsRoute.DIAGNOSTICS -> {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("入力・エラーのデバッグログ")
                Switch(checked = InputDebugLog.enabled, onCheckedChange = InputDebugLog::enable)
            }
            Text("取っ手の照準・掴み・配置、窓のボタン操作、キーの押下・解放、実行時エラーを記録します。入力文字は保存しません。",
                style = MaterialTheme.typography.bodySmall)
            var inputLog by remember { mutableStateOf<List<String>?>(null) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { inputLog = InputDebugLog.entries() }) {
                    Text(if (inputLog == null) "最近の入力ログを表示" else "入力ログを更新")
                }
                if (inputLog != null) TextButton(onClick = { inputLog = null }) { Text("入力ログを閉じる") }
            }
            inputLog?.let { Text(it.joinToString("\n").ifEmpty { "記録はまだありません" }, style = MaterialTheme.typography.bodySmall) }
            DisposableEffect(hud) {
                hud.setDiagnosticsActive(true)
                onDispose { hud.setDiagnosticsActive(false) }
            }
            val device = NativeSessionHost.deviceMetrics.value
            var clicks by remember { mutableIntStateOf(0) }
            Text(device.summary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(device.processCpuSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(hud.diagnosticGpu.value, color=Color.White, style=MaterialTheme.typography.bodySmall)
            Text(device.processPssSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(device.thermalSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(device.dataFilesystemSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text(device.networkSummary(),color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text("接続先: ${NativeSessionHost.connectionTarget.value} · ${NativeSessionHost.connectionSummary.value}",color=Color.White,style=MaterialTheme.typography.bodySmall)
            Text("Runtime: ${NativeSessionHost.summary.value}",color=Color.White)
            Text(NativeSessionHost.credentialSummary.value,color=Color.White)

            val observing = NativeSessionHost.workloadObservation.value
            Button(onClick={NativeSessionHost.setWorkloadObservation(!observing)}) {
                Text(if(observing) "負荷の計測を停止" else "負荷の計測を再開")
            }

            Button(onClick = { NativeSessionHost.resetInput(); closeSettings() }) { Text("操作パネルへ戻る") }
            Button(onClick = { NativeSessionHost.disconnect() }) { Text("接続を閉じる") }
            Text("Spatial SDK 0.15.0 · Android API ${Build.VERSION.SDK_INT}", color = Color.White)
            Button(onClick = {
                clicks++
                Log.i("EidolonPhase0", "panel_click count=$clicks version=${BuildConfig.VERSION_CODE}")
            }) { Text("確認 / Verify ($clicks)") }
            Button(onClick = { NativeSessionHost.requestSnapshot() }) { Text("診断を保存 / Snapshot") }
        }
        SettingsRoute.TOP, SettingsRoute.HAND_TAP -> error("No inline controls for ${section.id}")
    }
}

@Composable
private fun WindowDragControls() {
    val gain by WindowDragSettings.multiplier.collectAsState()
    Text("ウィンドウ・起動ボタンの前後移動倍率", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(enabled = gain > WindowDragSettings.range.first,
            onClick = { WindowDragSettings.setMultiplier(gain - 1) }) { Text("−1 倍") }
        Text("${gain} 倍")
        OutlinedButton(enabled = gain < WindowDragSettings.range.last,
            onClick = { WindowDragSettings.setMultiplier(gain + 1) }) { Text("＋1 倍") }
        TextButton(enabled = gain != WindowDragSettings.DEFAULT,
            onClick = { WindowDragSettings.setMultiplier(WindowDragSettings.DEFAULT) }) { Text("初期値に戻す") }
    }
    Text("手を前後に 10 cm 動かすと、窓や起動ボタンが約 ${gain * 10} cm 動きます。")
}
