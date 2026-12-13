@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.tinmachine.eidolon

import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import java.util.UUID

private val candy = Color(0xFFFFC4DF)
internal val launcherColors = darkColorScheme(
    primary = Color(0xFFE5C5FA),
    onPrimary = Color(0xFF28203D),
    secondaryContainer = Color(0xFFD6C6FF),
    onSecondaryContainer = Color(0xFF28203D),
    surface = Color(0xFF281D30),
    onSurface = Color.White,
    onSurfaceVariant = Color(0xFFFFE5F3),
    outline = Color(0xFFB996B9),
)

internal data class LauncherSource(val profile: String, val title: String, val linux: Boolean) {
    companion object {
        val TERMUX = LauncherSource("termux-local", "このQuestのTermux", false)
        val UBUNTU = LauncherSource(LinuxConnectionProfile.ID, "Ubuntu", true)
        val EIDOLON = LauncherSource("eidolon", "Eidolon", false)
    }
}

internal fun launcherIcon(name: String): String = when(name) {
    "builtin:terminal" -> ">_"
    "builtin:editor" -> "✎"
    "builtin:game" -> "★"
    "builtin:settings" -> "⚙"
    else -> "▶"
}

internal fun launchUnavailableReason(code: String?): String? = when (code) {
    "GUI_NOT_VERIFIED" -> "Termux にあるアプリですが、Eidolon から起動するための GUI 設定がまだ確認できていません。"
    "terminal_required" -> "端末が必要"
    "dbus_activation_required" -> "D-Bus による起動が必要"
    "executable_unavailable" -> "実行ファイルが見つかりません"
    "exec_format_unsupported" -> "起動コマンドの形式が未対応"
    "workdir_unavailable" -> "作業ディレクトリを開けません"
    "REMOTEAPP_CLIENT_UNAVAILABLE" -> "Windows RemoteApp の転送には RDP クライアントが必要です"
    else -> null
}

/** The visible snapshot's immutable identity travels with the click, including across delayed UI dispatch. */
private fun launch(state: LauncherUi, id: String) {
    if (state.v3) NativeSessionHost.launchRegistered(state.runtime, state.capture, state.session, state.revision, id)
    else NativeSessionHost.launchRegistered(state.session, state.revision, id)
}

@Composable
fun LauncherStrip(open: () -> Unit = NativeSessionHost::showLauncher) {
    val state=NativeSessionHost.launcherUi.value
    val focus=LocalFocusManager.current
    Row(Modifier.fillMaxSize().padding(8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
        verticalAlignment=Alignment.CenterVertically) {
        if(!state.linux) Button(modifier=Modifier.weight(1f),onClick={focus.clearFocus();NativeSessionHost.openTerminal()},colors=ButtonDefaults.buttonColors(containerColor=candy,contentColor=Color(0xFF28203D))) {
            Text(">_ ターミナル")
        } else Button(modifier=Modifier.weight(1f),enabled=state.canConnect || state.canInspect || state.canRecover || state.canStop,
            onClick={focus.clearFocus();when {
                state.canRecover -> NativeSessionHost.recoverLinuxDesktop()
                state.canInspect -> NativeSessionHost.inspectLinuxDesktop()
                state.canConnect -> NativeSessionHost.connect()
                state.canStop -> NativeSessionHost.disconnect()
            }}) {Text(when {state.canRecover -> "前回の回収";state.canInspect -> "アプリを確認";state.canConnect -> "Linuxへ接続";else -> "停止・切断"})}
        for(entry in state.entries.filter {it.id!="terminal"}.take(2)) {
            val source = if (state.linux) LauncherSource.UBUNTU else LauncherSource.TERMUX
            val target = LauncherTarget.from(source, state, entry)
            Button(modifier=Modifier.weight(1f),enabled=state.connected && entry.available && !state.busy && !NativeSessionHost.terminalBusy.value,
                onClick={
                    if (state.systemd) NativeSessionHost.openLauncherApp(target)
                    else NativeSessionHost.guardAppLaunch(source, state, entry) { launch(state, entry.id) }
                },
                colors=ButtonDefaults.buttonColors(containerColor=Color(0xFFD6C6FF),contentColor=Color(0xFF28203D))) {
                Text("${launcherIcon(entry.icon)} ${entry.label}",maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
        Button(modifier=Modifier.weight(1f),onClick=open,colors=ButtonDefaults.buttonColors(containerColor=Color(0xFFFFDF9E),contentColor=Color(0xFF28203D))) {
            Text(if(state.linux) "Linuxアプリ" else "＋ アプリ")
        }
    }
}

@Composable
private fun LauncherField(label: String, value: String, change: (String)->Unit, modifier: Modifier=Modifier) {
    val token=remember {UUID.randomUUID().toString()}
    DisposableEffect(token) {onDispose {NativeSessionHost.panelTextInput(token,false)}}
    OutlinedTextField(value=value,onValueChange=change,label={Text(label)},singleLine=true,
        modifier=modifier.fillMaxWidth().onFocusChanged {NativeSessionHost.panelTextInput(token,it.isFocused)})
}

@Composable
internal fun LauncherSettings(
    modifier: Modifier = Modifier,
    close: () -> Unit = { NativeSessionHost.launcherExpanded.value = false },
    placeShelf: (() -> Unit)? = null,
    finishShelf: (() -> Unit)? = null,
    toggleFix: (() -> Unit)? = null,
    fixed: Boolean = false,
    anchorStatus: String = "",
    placeApp: ((LauncherTarget, LauncherUi, Boolean, ShelfCardOrigin) -> Unit)? = null,
    cancelPlacement: (() -> Unit)? = null,
    placementFeedback: String? = null,
    launcherControls: (@Composable () -> Unit)? = null,
    openConnectionSettings: (() -> Unit)? = null,
    youtube: (YouTubeLink, Boolean) -> Unit,
) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf("") }
    var favoritesOnly by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var showYouTube by remember { mutableStateOf(false) }
    var videoUrl by remember { mutableStateOf("") }
    var clipboard by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<LauncherSource?>(null) }
    DisposableEffect(Unit) { onDispose { ShelfReasonFocus.clear() } }
    LaunchedEffect(ShelfReasonFocus.request.intValue) {
        ShelfReasonFocus.hovered?.let { detail = it }
    }
    LaunchedEffect(NativeSessionHost.launcherFocusReset.value) { focus.clearFocus(force = true) }
    val hosts = NativeSessionHost.launcherSources().associateWith { NativeSessionHost.shelfState(it) }
    val filter = NativeSessionHost.shelfHostFilter.value
    val only = hosts.keys.firstOrNull { it.profile == filter }
    LaunchedEffect(filter) {
        if (filter != null) { query = ""; favoritesOnly = false; settings = false; clipboard = false; showYouTube = false }
    }
    val entriesByHost = hosts.filterKeys { only == null || it == only }.mapValues { (source, state) ->
        if (state.entries.isNotEmpty() || state.catalogComplete) state.entries
            else NativeSessionHost.shelfCatalogs[launcherSourceKey(source)]?.entries.orEmpty()
    }
    val labelCounts = entriesByHost.mapValues { (_, entries) ->
        entries.groupingBy { it.label.lowercase() }.eachCount()
    }
    val search = query.trim()
    val rows = entriesByHost.flatMap { (source, entries) ->
        entries.filter { entry ->
            (!favoritesOnly || launcherFavoriteKey(source, entry) in NativeSessionHost.launcherFavorites) &&
                entry.matchesShelfQuery(search, source.linux, hostName(source), source.title)
        }.map { entry -> source to entry }
    }.sortedBy { it.second.label.lowercase() }
    MaterialTheme(colorScheme = launcherColors) {
        BoxWithConstraints(modifier.fillMaxSize().background(Color(0xFF281D30)).padding(12.dp)) {
            val wide = maxWidth >= 620.dp
            val dialog = NativeSessionHost.appDialog.value
            Column(if (dialog == null) Modifier else Modifier.clearAndSetSemantics { }.onPreviewKeyEvent { true }, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (cancelPlacement != null) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(placementFeedback ?: NativeSessionHost.launcherPlacementMessage.value,
                            Modifier.weight(1f), color = Color.White)
                        TextButton(onClick = cancelPlacement) { Text("配置を取り消す") }
                    }
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(modifier = Modifier.weight(1f), enabled = placeShelf != null || finishShelf != null,
                        onClick = { (placeShelf ?: finishShelf)?.invoke() }) {
                        Text(if (finishShelf != null) "アプリランチャー · トリガー長押しで移動" else "アプリランチャー", color = candy)
                    }
                    if (toggleFix != null) TextButton(onClick = toggleFix) {
                        Text(if (fixed) "◆ 固定を解除" else "◇ ここに固定")
                    }
                    TextButton(onClick = {
                        focus.clearFocus(force = true)
                        showYouTube = false
                        clipboard = !clipboard
                        settings = false
                    }) { Text(if (clipboard) "アプリ一覧" else "クリップボード") }
                    TextButton(onClick = { focus.clearFocus(); showYouTube = !showYouTube; clipboard = false; settings = false }) { Text(if (showYouTube) "アプリ一覧" else "YouTube") }
                    TextButton(onClick = { showYouTube = false; clipboard = false; settings = !settings }) { Text("設定") }
                    TextButton(onClick = close) { Text("閉じる") }
                }
                if (anchorStatus.isNotEmpty()) Text(anchorStatus, color = candy)
                if (cancelPlacement == null) NativeSessionHost.launcherPlacementMessage.value
                    .takeIf { it.isNotEmpty() }?.let { Text(it, color = candy) }
                if (showYouTube) {
                    val link = YouTubeLink.parse(videoUrl)
                    LauncherField("YouTube の動画 URL（省略するとホーム）", videoUrl, { videoUrl = it })
                    if (link == null) Text("YouTube の動画 URL または共有リンクを入力してください。")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(enabled = link != null, onClick = {
                            focus.clearFocus(force = true)
                            link?.let { youtube(it, false) }
                        }) { Text("Quest Browser で開く") }
                        OutlinedButton(enabled = link?.videoId != null, onClick = {
                            focus.clearFocus(force = true)
                            link?.let { youtube(it, true) }
                        }) { Text("Eidolon の動画パネルで開く") }
                    }
                } else if (clipboard) {
                    ClipboardShelfPanel(Modifier.weight(1f))
                } else if (settings) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        if (LauncherSource.TERMUX in hosts) TermuxLastStartFailure()
                        launcherControls?.invoke()
                        openConnectionSettings?.let { TextButton(onClick = it) { Text("接続設定") } }
                        for ((source, state) in hosts) {
                            if (state.canStop) TextButton(onClick = { NativeSessionHost.stopShelfHost(source) }) {
                                Text(hostName(source) + " の接続を閉じる")
                            }
                            if (source.linux && state.canRecover) TextButton(onClick = NativeSessionHost::recoverLinuxDesktop) { Text("前回の回収") }
                            if (source.linux && state.companionCleanup) TextButton(onClick = NativeSessionHost::recoverCompanion) { Text("追加アプリを回収") }
                        }
                        if (LauncherSource.TERMUX in hosts && !NativeSessionHost.launcherUi.value.linux) TermuxLauncherFiles(NativeSessionHost.launcherUi.value)
                    }
                } else {
                    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (wide) Column { ShelfTabs(favoritesOnly) { favoritesOnly = it } }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!wide) Row { ShelfTabs(favoritesOnly) { favoritesOnly = it } }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                LauncherField("アプリ名・ホスト名で検索", query, { query = it }, Modifier.weight(1f))
                                Text("起動枠 ${NativeSessionHost.launcherCapacity.value.used}/${LauncherCapacity.MAX_APPS}", color = candy)
                                TextButton(enabled = query.isNotEmpty(), onClick = {
                                    query = ""
                                    focus.clearFocus(force = true)
                                    keyboard?.hide()
                                }) { Text("クリア") }
                                TextButton(onClick = NativeSessionHost::refreshVisibleShelf) { Text("更新") }
                            }
                            if (only != null) Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(hostName(only), Modifier.weight(1f))
                                TextButton(onClick = { NativeSessionHost.shelfHostFilter.value = null; NativeSessionHost.refreshLauncherMenu() }) { Text("すべての接続先を表示") }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for ((source, state) in hosts.filterKeys { only == null || it == only }) {
                                    val interactions = remember(source) { MutableInteractionSource() }
                                    val hovered by interactions.collectIsHoveredAsState()
                                    val failed = state.firstFailure != null || state.menuRefreshFailed ||
                                        source == LauncherSource.UBUNTU && !state.connected && NativeSessionHost.ubuntuReconnectNotice.value != null
                                    LaunchedEffect(hovered) {
                                        if (hovered) { ShelfReasonFocus.hovered = source; if (failed) detail = source }
                                        else if (ShelfReasonFocus.hovered == source) ShelfReasonFocus.hovered = null
                                    }
                                    OutlinedButton(onClick = {
                                        if (failed || !state.connected) {
                                            detail = source
                                            if (!state.busy && !state.menuRefreshing) NativeSessionHost.refreshShelfHost(source)
                                        } else detail = if (detail == source) null else source
                                    },
                                        interactionSource = interactions,
                                        modifier = Modifier.hoverable(interactions).onPreviewKeyEvent {
                                            if (it.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP) {
                                                detail = source
                                                true
                                            } else false
                                        }) {
                                        Text((when {
                                            state.menuRefreshing || state.busy && !state.connected -> "… "
                                            failed -> "× "
                                            state.connected -> "● "
                                            state.busy -> "… "
                                            else -> "○ "
                                        }) + hostName(source))
                                    }
                                }
                            }
                            NativeSessionHost.ubuntuReconnectNotice.value?.takeIf { LauncherSource.UBUNTU in hosts }?.let { notice ->
                                Text(notice, color = candy)
                            }
                            detail?.let { selected -> hosts.keys.firstOrNull { it.profile == selected.profile } }?.let { source ->
                                val state = hosts.getValue(source)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(state.message, Modifier.weight(1f), color = Color.White)
                                    TextButton(onClick = { NativeSessionHost.refreshShelfHost(source) }) { Text("再試行") }
                                    openConnectionSettings?.let { TextButton(onClick = it) { Text("接続設定") } }
                                }
                            }
                            if (rows.isEmpty()) Text(if (query.isNotBlank() || favoritesOnly) "一致するアプリはありません"
                                else if (hosts.values.any { it.busy || it.menuRefreshing }) "一覧を取得中"
                                else if (hosts.values.all { it.catalogComplete }) "取得したアプリは0件です"
                                else "ホストの状態を選ぶと、一覧の取得状況を確認できます", color = Color.White)
                            else Text("${rows.size} 件", color = candy)
                            LazyVerticalGrid(GridCells.Adaptive(220.dp), Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(rows, key = { (host, entry) -> launcherSourceKey(host) + ":" + entry.id }) { (host, entry) ->
                                    val state = hosts.getValue(host)
                                    val showDesktopId = host.linux && labelCounts.getValue(host).getValue(entry.label.lowercase()) > 1
                                    ShelfAppCard(host, entry, state, showDesktopId, cancelPlacement != null, placeApp)
                                }
                            }
                        }
                    }
                }
            }
            if (dialog != null) AppFailureDialog(dialog)
        }
    }
}

@Composable
private fun TermuxLastStartFailure() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { TermuxStarter.history(context) }
    var failure by remember(prefs) { mutableStateOf(prefs.getString(TermuxStarter.LastFailure, null)) }
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == TermuxStarter.LastFailure) failure = prefs.getString(key, null)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        failure = prefs.getString(TermuxStarter.LastFailure, null)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    failure?.let { Text("Termux の直近の起動失敗\n$it", color = MaterialTheme.colorScheme.onSurface) }
    var active by remember { mutableStateOf<String?>(null) }
    var report by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { active?.let(TermuxStarter::cancel) } }
    LaunchedEffect(active) {
        val token = active ?: return@LaunchedEffect
        kotlinx.coroutines.delay(10_000)
        if (active == token) {
            TermuxStarter.cancel(token)
            report = "Termux から応答がありませんでした。"
            active = null
        }
    }
    OutlinedButton(enabled = active == null, onClick = {
        val token = UUID.randomUUID().toString()
        active = token
        report = null
        val error = TermuxStarter.readPreviousExit(context, token) { result ->
            if (active == token) { report = result; active = null }
        }
        if (error != null) { report = error; active = null }
    }) { Text(if (active == null) "Termux の前回終了を確認" else "終了履歴を確認中…") }
    report?.let { Text(it, color = MaterialTheme.colorScheme.onSurface) }
}

internal class ShelfAppDialog(val source: LauncherSource, val entry: LauncherEntry, val key: String,
    val host: String, val failure: AppFailure, val connectionFailure: Boolean = false, val retry: (() -> Unit)?)

internal fun retryWaitReason(state: LauncherUi, entry: LauncherEntry?, host: String, capacity: String?): String? {
    state.recoveryWait?.let { return it }
    if (capacity != null) return capacity
    if (state.menuRefreshFailed) return "$host のアプリ一覧を更新できませんでした。ホストの状態を確認してください。"
    if (state.menuRefreshing) return "$host のアプリ一覧を更新しています。"
    if (state.busy) return "$host の処理が完了するまでお待ちください。"
    if (!state.connected) return "$host へ接続し、起動できるアプリ一覧を取得すると再試行できます。"
    if (entry == null) return "現在の $host のアプリ一覧にこのアプリがありません。"
    if (!entry.available) return launchUnavailableReason(entry.error) ?: "現在の一覧ではこのアプリを起動できません。"
    return null
}

@Composable
private fun AppFailureDialog(dialog: ShelfAppDialog) {
    var details by remember(dialog) { mutableStateOf(false) }
    val dismiss = { if (NativeSessionHost.appDialog.value === dialog) NativeSessionHost.appDialog.value = null }
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(dialog) { closeFocus.requestFocus() }
    val failure = if (dialog.connectionFailure) dialog.failure else NativeSessionHost.appFailures.reason(dialog.key) ?: dialog.failure
    val latest = NativeSessionHost.shelfState(dialog.source)
    val entry = latest.entries.firstOrNull { launcherAppKey(dialog.source, latest, it) == dialog.key }
    val waitReason = retryWaitReason(latest, entry, dialog.host, NativeSessionHost.launcherCapacity.value.refusal(dialog.source))
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.7f))
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { dismiss() },
        contentAlignment = Alignment.Center) {
        Surface(modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().padding(16.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
            shape = MaterialTheme.shapes.large, color = Color(0xFF402E48), contentColor = Color.White,
            border = BorderStroke(2.dp, candy)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(dialog.entry.label, style = MaterialTheme.typography.headlineSmall)
                Text(dialog.host + " · " + (dialog.entry.desktopId ?: dialog.entry.id), color = Color(0xFFBBF2DC))
                Text(if (dialog.retry != null && !dialog.connectionFailure) "前回の起動について" else "起動できない理由", color = candy)
                Text(failure.displayReason())
                if (failure.log.isNotBlank()) {
                    TextButton(onClick = {
                        details = !details
                        if (details && failure.event != null && dialog.source == LauncherSource.TERMUX &&
                            !failure.log.startsWith("Android クラッシュログ")) NativeSessionHost.refreshShelfHost(dialog.source)
                    }) { Text(if (details) "診断ログを閉じる" else "診断ログを見る") }
                    if (details) Text(failure.log, Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
                }
                if (!dialog.connectionFailure && dialog.retry != null && waitReason != null) Text("再試行を待つ理由 · $waitReason", color = candy)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(modifier = Modifier.focusRequester(closeFocus), onClick = dismiss) { Text("閉じる") }
                    if (dialog.connectionFailure) {
                        dialog.retry?.let { retry ->
                            OutlinedButton(onClick = { dismiss(); retry() }) { Text("再試行") }
                        }
                        TextButton(onClick = {
                            dismiss()
                            NativeSessionHost.openSettings(SettingsRoute.CONNECTIONS)
                        }) { Text("接続設定を開く") }
                    } else if (dialog.source == LauncherSource.TERMUX && (!latest.connected || latest.menuRefreshFailed)) {
                        OutlinedButton(enabled = !latest.busy && !latest.menuRefreshing, onClick = {
                            if (NativeSessionHost.appDialog.value === dialog) {
                                dismiss()
                                NativeSessionHost.refreshShelfHost(LauncherSource.TERMUX)
                            }
                        }) { Text("Termux に再接続") }
                    } else if (dialog.retry != null) OutlinedButton(enabled = waitReason == null, onClick = {
                        if (NativeSessionHost.appDialog.value === dialog) {
                            dismiss()
                            dialog.retry.invoke()
                        }
                    }) { Text("再試行") }
                }
            }
        }
    }
}

@Composable
private fun ShelfTabs(favoritesOnly: Boolean, select: (Boolean) -> Unit) {
    FilterChip(!favoritesOnly, { select(false) }, { Text("すべてのアプリ") })
    FilterChip(favoritesOnly, { select(true) }, { Text("お気に入り") })
}

internal object ShelfReasonFocus {
    @Volatile var hovered: LauncherSource? = null
    val request = mutableIntStateOf(0)
    fun clear() { hovered = null }
}

internal fun hostName(source: LauncherSource) = NativeSessionHost.connectionName(source)

/** Normalized to the entire shelf panel, independent of virtual display resolution and grid scroll. */
internal class ShelfCardOrigin(val showDesktopId: Boolean) {
    var bounds: Rect? = null
        private set

    fun measure(row: LayoutCoordinates) {
        val root = row.findRootCoordinates().size
        val visible = row.boundsInRoot()
        if (root.width <= 0 || root.height <= 0 || visible.isEmpty) return
        // When the row is clipped, keep the grab target centered on the visible portion.
        val halfWidth = row.size.width / 2f
        val halfHeight = row.size.height / 2f
        val center = visible.center
        bounds = Rect((center.x - halfWidth) / root.width, (center.y - halfHeight) / root.height,
            (center.x + halfWidth) / root.width, (center.y + halfHeight) / root.height)
    }
}

internal val shelfCardColor = Color(0xFF402E48)
internal val shelfCardOutline = Color(0xFFA987A5)

@Composable
internal fun ShelfAppFace(app: ResolvedLauncherApp, showDesktopId: Boolean, modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit) {
    Row(modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        LauncherAppIcon(app.source, app.state, app.entry, app.connection)
        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            Text(app.entry.label, color = Color.White, style = MaterialTheme.typography.titleMedium)
            Text(app.host, color = Color(0xFFBBF2DC))
            app.refusal?.let { Text(it, color = candy, style = MaterialTheme.typography.bodySmall) }
            app.runState()?.label?.let { Text(it, color = Color(0xFFBBF2DC), style = MaterialTheme.typography.bodySmall) }
            if (showDesktopId) app.entry.desktopId?.let { Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall) }
        }
        trailing()
    }
}

@Composable
private fun ShelfAppCard(source: LauncherSource, entry: LauncherEntry, state: LauncherUi,
    showDesktopId: Boolean, placing: Boolean, place: ((LauncherTarget, LauncherUi, Boolean, ShelfCardOrigin) -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    val origin = remember(showDesktopId) { ShelfCardOrigin(showDesktopId) }
    val target = LauncherTarget.from(source, state, entry)
    val app = NativeSessionHost.resolveLauncherApp(target)
    val failure = NativeSessionHost.appFailures.reason(app.key)
    val favorite = target.ref.key()
    OutlinedCard(onClick = { if (!placing) NativeSessionHost.openLauncherApp(target, onShelf = true) },
        colors = CardDefaults.outlinedCardColors(containerColor = shelfCardColor), border = BorderStroke(1.dp, shelfCardOutline)) {
        ShelfAppFace(app, showDesktopId, Modifier.onGloballyPositioned(origin::measure)) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                if (failure != null) Box(Modifier.fillMaxSize().background(Color(0xFFFFCE71), CircleShape)
                    .clearAndSetSemantics { contentDescription = entry.label + " · 前回の起動で問題がありました" },
                    contentAlignment = Alignment.Center) {
                    Text("!", color = Color(0xFF281D30), fontWeight = FontWeight.Bold)
                }
            }
            TextButton(enabled = !placing, onClick = { menu = !menu }, modifier = Modifier.semantics { contentDescription = entry.label + " の操作" }) { Text("⋯") }
        }
        if (menu) Column {
            if (source == LauncherSource.TERMUX && entry.id == "terminal") {
                for (preset in FootBackground.entries) {
                    TextButton(enabled = app.refusal == null, onClick = {
                        menu = false
                        NativeSessionHost.openLauncherApp(LauncherTarget.from(source, state, entry, preset), onShelf = true)
                    }) { Text(preset.label) }
                }
            }
            TextButton(onClick = { NativeSessionHost.toggleLauncherFavorite(favorite); menu = false }) {
                Text(if (favorite in NativeSessionHost.launcherFavorites) "お気に入りを解除" else "お気に入りに追加")
            }
            if (place != null && (source.linux || source == LauncherSource.TERMUX || source == LauncherSource.EIDOLON)) {
                if ((source == LauncherSource.UBUNTU || source == LauncherSource.TERMUX) &&
                    state.v3 && state.runtime == NativeSessionHost.launcherUi.value.runtime)
                    TextButton(enabled = app.refusal == null, onClick = { place(target, state, false, origin); menu = false }) { Text("引き出して起動") }
                TextButton(onClick = { place(target, state, true, origin); menu = false }) { Text("起動ボタンを置く") }
            }
        }
    }
}

internal fun launcherSourceKey(source: LauncherSource): String = if (source == LauncherSource.UBUNTU)
    "ubuntu:${NativeSessionHost.linuxConnectionUi.value.savedBinding}" else source.profile

private fun launcherFavoriteKey(source: LauncherSource, entry: LauncherEntry): String =
    AppRef.forEntry(source, entry).key()

@Composable
private fun TermuxLauncherFiles(state: LauncherUi) {
    val focus = LocalFocusManager.current
    var path by remember(state.path) { mutableStateOf(state.path) }
    var form by remember { mutableStateOf(LauncherForm()) }
    var fileMode by remember { mutableStateOf(false) }
    LauncherField("Termux内の設定ファイル",path,{path=it})
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Button(enabled=state.connected && !state.busy && path.isNotBlank(),onClick={NativeSessionHost.reloadLauncher(path)}) {Text("読込・再読込")}
        Button(onClick={fileMode=!fileMode}) {Text(if(fileMode) "一覧へ戻る" else "ファイルから起動・登録")}
    }
    if(fileMode) {
        Text("ターミナル内で実行 · 相対パスはTermuxのホーム基準",color=Color.White)
        LauncherField("実行ファイル・スクリプト",form.executable,{form=form.copy(executable=it)})
        LauncherField("インタープリター（任意）",form.interpreter,{form=form.copy(interpreter=it)})
        LauncherField("作業ディレクトリ",form.cwd,{form=form.copy(cwd=it)})
        form.args.forEachIndexed {index,arg ->
            Row(verticalAlignment=Alignment.CenterVertically) {
                LauncherField("引数 ${index+1}（空欄も1引数）",arg,{value -> form=form.copy(args=form.args.toMutableList().also {it[index]=value})},Modifier.weight(1f))
                TextButton(onClick={form=form.copy(args=form.args.filterIndexed {i,_-> i!=index})}) {Text("削除")}
            }
        }
        TextButton(enabled=form.args.size<64,onClick={form=form.copy(args=form.args+"")}) {Text("＋ 引数を追加")}
        LauncherField("登録ID",form.id,{form=form.copy(id=it)})
        LauncherField("表示名",form.label,{form=form.copy(label=it)})
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Button(enabled=state.connected && !state.busy && !NativeSessionHost.terminalBusy.value && form.valid(),
                onClick={focus.clearFocus(force=true);NativeSessionHost.launchFile(form)}) {Text("今回だけ起動")}
            Button(enabled=state.connected && !state.busy && form.valid() && path.isNotBlank(),
                onClick={NativeSessionHost.saveLauncher(form,path)}) {Text("設定へ保存")}
        }
        Text("同じ登録IDは置き換えます。保存だけでは起動しません。",color=Color.White,style=MaterialTheme.typography.bodySmall)
    }
}
