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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun HandTapSettings(launcher: HandTapLauncher, close: () -> Unit) {
    var side by remember { mutableStateOf(WristSide.LEFT) }
    var face by remember { mutableStateOf(HandTapFace.PALM) }
    var region by remember { mutableStateOf(HandTapRegion.CENTER) }
    val preview = launcher.previewing.value
    var query by remember { mutableStateOf("") }
    val selected = HandTapSlot(side, face, region)
    val assigned = launcher.assignments[selected]
    val observed = launcher.detected.value
    LaunchedEffect(preview, observed) {
        if (preview && observed != null) {
            side = observed.side
            face = observed.face
        }
    }
    Surface(color = Color(0xFF152534), contentColor = Color.White) {
        Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("手のタップランチャー", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                Text(if (launcher.enabled.value) "有効" else "無効")
                Switch(checked = launcher.enabled.value, onCheckedChange = launcher::enable)
                TextButton(onClick = close) { Text("閉じる") }
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(Modifier.width(254.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in WristSide.entries) FilterChip(side == option, { side = option }, { Text("${option.title}手") })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in HandTapFace.entries) FilterChip(face == option, { face = option }, { Text(option.label) })
                    }
                    val highlighted = observed?.takeIf { it.side == side && it.face == face }?.region
                    val labels = HandTapRegion.entries.associateWith {
                        launcher.assignments[HandTapSlot(side, face, it)]?.label ?: "未設定"
                    }
                    HandTapDiagram(side, face, region, highlighted, labels, { region = it },
                        Modifier.width(210.dp).weight(1f))
                    TextButton(onClick = { launcher.setPreview(!preview) }) {
                        Text(if (preview) "認識確認を終了" else "認識確認")
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(selected.label, style = MaterialTheme.typography.titleLarge)
                    if (preview) {
                        Text("手の甲は水色、手のひらは紫の輪です。反対の人差し指を入れると、甲は黄色、ひらはピンクに変わります。横か上へ出すと緑に光り、選択できます。")
                        val tracking = launcher.tracking.value
                        Text(when {
                            tracking.busy -> "別の操作中です。指を離してください。"
                            observed != null -> "認識中　${observed.label}"
                            tracking.available -> "手の向きと指の位置を確認しています"
                            else -> "操作面の手と、反対の手の人差し指をカメラに向けてください"
                        })
                        val progress = launcher.progress.value
                        Text(trackingLine("左手", tracking.left))
                        Text(progress.left.label, style = MaterialTheme.typography.bodySmall)
                        Text(trackingLine("右手", tracking.right))
                        Text(progress.right.label, style = MaterialTheme.typography.bodySmall)
                        launcher.confirmed.value?.let { Text("タップを確認　${it.label}", color = Color(0xFF8DEBD0)) }
                    } else {
                        if (assigned == null) Text("未設定")
                        else {
                            Text("${launcherIcon(assigned.icon)}  ${assigned.label} · ${assigned.hostLabel}")
                            val state = NativeSessionHost.shelfState(assigned.source)
                            assigned.launchRefusal(state, state.entries.singleOrNull(assigned::matches))?.let {
                                Text(it, color = Color(0xFFFFD296))
                            }
                            TextButton(onClick = { launcher.assign(selected, null) }) { Text("割り当てを解除") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true,
                                label = { Text("アプリ名・ホスト名で検索") })
                            TextButton(onClick = NativeSessionHost::refreshLauncherMenu) { Text("一覧を更新") }
                        }
                        LazyColumn(Modifier.weight(1f)) {
                            for (source in LauncherSource.entries) {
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
                                    TextButton(
                                        enabled = entry.available && (!source.linux ||
                                            NativeSessionHost.linuxConnectionUi.value.savedBinding.isNotBlank()),
                                        onClick = { HandTapAssignment.create(source, entry)?.let { launcher.assign(selected, it) } },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        LauncherAppIcon(source, state, entry)
                                        Text(entry.label, Modifier.padding(start = 6.dp).weight(1f),
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                    Text("手のタップでアプリを起動するには、設定画面を閉じてください。", color = Color(0xFFD1E0EA),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun trackingLine(side: String, hand: HandTapHandStatus): String {
    val system = if (hand.menu) "・Questメニュー" else if (hand.reserved) "・システム姿勢" else ""
    return "$side　${hand.face?.label ?: "手の姿勢 —"}・輪${hand.pads}　人差し指 ${if (hand.tip) "○" else "—"}$system"
}

@Composable
private fun HandTapDiagram(
    side: WristSide, face: HandTapFace, selected: HandTapRegion, detected: HandTapRegion?,
    labels: Map<HandTapRegion, String>, select: (HandTapRegion) -> Unit, modifier: Modifier,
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
                val active = item == detected
                val chosen = item == selected
                val fill = when {
                    active -> Color(0xE017785F)
                    chosen -> Color(0xCB104559)
                    else -> Color(0xA02A202B)
                }
                Box(
                    Modifier.fillMaxWidth().weight(1f).padding(vertical = 11.dp)
                        .selectable(chosen, role = Role.Button, onClick = { select(item) })
                        .semantics { contentDescription = HandTapSlot(side, face, item).label },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier.background(fill, MaterialTheme.shapes.medium)
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(item.label, color = Color.White)
                        Text(labels.getValue(item), color = Color(0xFFE1ECF0), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
