package io.github.tinmachine.eidolon

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun HandTapSettings(launcher: HandTapLauncher, grip: HandTapGrip, close: () -> Unit) {
    var side by remember { mutableStateOf(WristSide.LEFT) }
    var face by remember { mutableStateOf(HandTapFace.PALM) }
    var region by remember { mutableStateOf(HandTapRegion.CENTER) }
    val preview = launcher.previewing.value
    var query by remember { mutableStateOf("") }
    val selected = HandTapSlot(side, face, region)
    val assigned = launcher.assignments[selected]
    val observed = launcher.detected.value
    Surface(modifier = Modifier.onSizeChanged { grip.panelSize = it },
        color = Color(0xFF152534), contentColor = Color.White) {
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("手のタップランチャー", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                Text(if (launcher.enabled.value) "有効" else "無効")
                Switch(checked = launcher.enabled.value, onCheckedChange = launcher::enable)
                TextButton(onClick = close) { Text("閉じる") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("リングを常時表示")
                Switch(checked = launcher.alwaysShow.value, onCheckedChange = {
                    grip.cancel()
                    launcher.setAlwaysShow(it)
                })
                Column(Modifier.weight(1f)) {
                    var angle by remember(launcher.showAngle.value) {
                        mutableFloatStateOf(launcher.showAngle.value.toFloat())
                    }
                    Text("表示開始角度 ${angle.roundToInt()}°")
                    Slider(
                        value = angle, onValueChange = { angle = it },
                        onValueChangeFinished = {
                            grip.cancel()
                            launcher.setShowAngle(angle.roundToInt())
                        },
                        valueRange = handTapAngleRange.first.toFloat()..handTapAngleRange.last.toFloat(),
                        enabled = !launcher.alwaysShow.value,
                    )
                }
                Column(Modifier.weight(1f)) {
                    var size by remember(launcher.ringSizePercent.value) {
                        mutableFloatStateOf(launcher.ringSizePercent.value.toFloat())
                    }
                    Text("円の大きさ ${size.roundToInt()}%")
                    Slider(
                        value = size, onValueChange = { size = it },
                        onValueChangeFinished = {
                            grip.cancel()
                            launcher.setRingSizePercent(size.roundToInt())
                        },
                        valueRange = handTapRingSizePercentRange.first.toFloat()..handTapRingSizePercentRange.last.toFloat(),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(Modifier.width(254.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in WristSide.entries) FilterChip(side == option, {
                            grip.cancel()
                            side = option
                        }, { Text("${option.title}手") })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in HandTapFace.entries) FilterChip(face == option, {
                            grip.cancel()
                            face = option
                        }, { Text(option.label) })
                    }
                    val highlighted = observed?.takeIf { it.side == side && it.face == face }?.region
                    val assignments = HandTapRegion.entries.associateWith {
                        launcher.assignments[HandTapSlot(side, face, it)]
                    }
                    HandTapDiagram(side, face, region, highlighted, assignments, grip, { region = it },
                        Modifier.width(210.dp).weight(1f))
                    TextButton(onClick = {
                        grip.cancel()
                        launcher.setPreview(!preview)
                    }) {
                        Text(if (preview) "認識確認を終了" else "認識確認")
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(selected.label, style = MaterialTheme.typography.titleLarge)
                    if (preview) {
                        val tracking = launcher.tracking.value
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(trackingLine("左手", tracking.left), style = MaterialTheme.typography.bodySmall)
                            Text(trackingLine("右手", tracking.right), style = MaterialTheme.typography.bodySmall)
                        }
                        val progress = launcher.progress.value
                        val guidance = when {
                            tracking.busy -> "別の操作中です。指を離してください。"
                            observed != null -> "認識中　${observed.label}"
                            side == WristSide.LEFT -> progress.left.label
                            else -> progress.right.label
                        }
                        Text(guidance, style = MaterialTheme.typography.bodySmall)
                    }
                    if (assigned == null) Text("未設定")
                    else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            HandTapAssignedIcon(assigned)
                            Text("${assigned.label} · ${assigned.hostLabel}", Modifier.padding(start = 6.dp).weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { launcher.assign(selected, null) }, enabled = grip.drag == null) {
                                Text("割り当てを解除")
                            }
                        }
                        val state = NativeSessionHost.shelfState(assigned.source)
                        assigned.launchRefusal(state, state.entries.singleOrNull(assigned::matches))?.let {
                            Text(it, color = Color(0xFFFFD296), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                            label = { Text("アプリ名・ホスト名で検索") })
                        TextButton(onClick = NativeSessionHost::refreshLauncherMenu) { Text("一覧を更新") }
                    }
                    LazyColumn(Modifier.weight(1f)) {
                        for (source in NativeSessionHost.launcherSources()) {
                            val state = NativeSessionHost.shelfState(source)
                            val host = hostName(source)
                            val entries = state.entries.ifEmpty {
                                NativeSessionHost.shelfCatalogs[launcherSourceKey(source)]?.entries.orEmpty()
                            }.filter { it.matchesShelfQuery(query.trim(), source.linux, host, source.title) }
                            item {
                                Text(host, Modifier.padding(top = 8.dp), color = Color(0xFF8DEBD0))
                                if (entries.isEmpty()) Text("表示できるアプリがありません")
                            }
                            items(entries) { entry ->
                                val app = if (entry.available) HandTapAssignment.create(source, entry) else null
                                TextButton(
                                    enabled = app != null,
                                    onClick = { if (grip.drag == null && app != null) launcher.assign(selected, app) },
                                    modifier = Modifier.fillMaxWidth().handTapHit(grip.apps, app),
                                ) {
                                    LauncherAppIcon(source, state, entry)
                                    Text(entry.label, Modifier.padding(start = 6.dp).weight(1f),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    val held = grip.drag
                    val confirmed = launcher.confirmed.value
                    val message = when {
                        held != null -> "掴んでいるアプリ · ${held.app.label} · ${held.app.hostLabel}"
                        confirmed == null -> "アプリをグリップで掴み、手の図の枠で離すと割り当てられます。"
                        confirmed !in launcher.assignments -> "この枠は未設定です。"
                        else -> "アプリを起動するには、設定画面を閉じてください。"
                    }
                    Text(message, color = if (confirmed != null) Color(0xFF8DEBD0) else Color(0xFFD1E0EA),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun <T> Modifier.handTapHit(areas: MutableSet<() -> Pair<Rect, T>?>, value: T?): Modifier {
    val current by rememberUpdatedState(value)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    DisposableEffect(areas) {
        val area = {
            val item = current
            val layout = coordinates?.takeIf { it.isAttached }
            if (item == null || layout == null) null else layout.boundsInRoot() to item
        }
        areas.add(area)
        onDispose { areas.remove(area) }
    }
    return onGloballyPositioned { coordinates = it }
}

private fun trackingLine(side: String, hand: HandTapHandStatus): String {
    val facing = hand.facing ?: return "$side　手の姿勢 —"
    return "$side　${facing.face.label} ${facing.degrees.roundToInt()}°"
}

@Composable
private fun HandTapAssignedIcon(assigned: HandTapAssignment) {
    val state = NativeSessionHost.shelfState(assigned.source)
    val entry = assigned.catalogEntries(state).singleOrNull(assigned::matches)
    if (entry != null) LauncherAppIcon(assigned.source, state, entry)
    else Text(launcherIcon(assigned.icon))
}

@Composable
private fun HandTapDiagram(
    side: WristSide, face: HandTapFace, selected: HandTapRegion, detected: HandTapRegion?,
    assignments: Map<HandTapRegion, HandTapAssignment?>, grip: HandTapGrip, select: (HandTapRegion) -> Unit, modifier: Modifier,
) {
    val mirror = (side == WristSide.RIGHT) != (face == HandTapFace.BACK)
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            fun pt(x: Float, y: Float) = Offset((if (mirror) 1f - x else x) * size.width, y * size.height)
            val hand = Path().apply {
                fun line(x: Float, y: Float) = pt(x, y).let { lineTo(it.x, it.y) }
                fun curve(x1: Float, y1: Float, x2: Float, y2: Float, x: Float, y: Float) {
                    val a = pt(x1, y1); val b = pt(x2, y2); val c = pt(x, y)
                    cubicTo(a.x, a.y, b.x, b.y, c.x, c.y)
                }
                pt(.38f, .96f).let { moveTo(it.x, it.y) }
                line(.35f, .81f)
                curve(.24f, .75f, .11f, .59f, .09f, .51f)
                curve(.07f, .43f, .15f, .41f, .2f, .47f)
                line(.32f, .57f)
                line(.32f, .19f)
                curve(.32f, .103f, .425f, .103f, .425f, .19f)
                line(.44f, .35f)
                line(.46f, .095f)
                curve(.46f, .015f, .56f, .013f, .56f, .095f)
                line(.565f, .34f)
                line(.61f, .135f)
                curve(.635f, .06f, .72f, .08f, .71f, .16f)
                line(.69f, .38f)
                line(.75f, .24f)
                curve(.79f, .178f, .865f, .2f, .845f, .28f)
                line(.80f, .56f)
                curve(.793f, .72f, .725f, .76f, .72f, .84f)
                line(.715f, .96f)
                close()
            }
            drawPath(hand, if (face == HandTapFace.PALM) Color(0xFFF0BD9F) else Color(0xFFCB9987))
            drawPath(hand, Color(0xFFF8D8C3), style = Stroke(2.dp.toPx()))
            if (face == HandTapFace.PALM) {
                drawLine(Color(0xFF9C5A53), pt(.36f, .56f), pt(.64f, .477f), 2.dp.toPx())
                drawLine(Color(0xFF9C5A53), pt(.405f, .646f), pt(.68f, .575f), 2.dp.toPx())
            } else {
                for ((x, y) in listOf(.376f to .15f, .51f to .07f, .659f to .117f, .795f to .222f)) {
                    val center = pt(x, y)
                    drawOval(Color(0xFFFBDACD), center - Offset(size.width * .025f, 0f),
                        Size(size.width * .05f, size.height * .052f))
                }
            }
        }
        Column(Modifier.fillMaxSize().padding(
            start = if (mirror) 15.dp else 54.dp,
            end = if (mirror) 54.dp else 15.dp,
            top = 26.dp, bottom = 22.dp,
        )) {
            for (item in HandTapRegion.entries) {
                val slot = HandTapSlot(side, face, item)
                val active = item == detected
                val chosen = item == selected
                val fill = when {
                    active || slot == grip.drag?.target -> Color(0xE017785F)
                    chosen -> Color(0xCB104559)
                    else -> Color(0xA02A202B)
                }
                Box(
                    Modifier.fillMaxWidth().weight(1f).padding(vertical = 11.dp)
                        .handTapHit(grip.targets, slot)
                        .selectable(chosen, role = Role.Button, onClick = { if (grip.drag == null) select(item) })
                        .semantics { contentDescription = slot.label },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier.background(fill, MaterialTheme.shapes.medium)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(item.label, color = Color.White)
                        val app = assignments[item]
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (app != null) HandTapAssignedIcon(app)
                            Text(app?.label ?: "未設定", color = Color(0xFFE1ECF0), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }
    }
}
