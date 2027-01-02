package io.github.tinmachine.eidolon

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * 空間CLI（#201）の通知・付箋を一覧するパネル。
 *
 * 依頼の到着は [SpatialObjects] 経由。転送経路が接続されるまでは
 * 空の状態が通常で、その場合はコマンドの使い方を表示する。
 * つかんで移動する操作は、窓とは別の空間配置として後続で扱う。
 */
@Composable
internal fun SpatialObjectsPanel(modifier: Modifier = Modifier) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            nowMs = System.currentTimeMillis()
        }
    }
    // version を読むことで、依頼の到着・削除に追随して再描画する。
    SpatialObjects.version.value
    val requests = SpatialObjects.store.snapshot(nowMs)

    Column(
        modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("空間オブジェクト（${requests.size} 件）", Modifier.weight(1f))
            TextButton(enabled = requests.isNotEmpty(), onClick = { SpatialObjects.clear() }) {
                Text("すべて削除")
            }
        }
        if (requests.isEmpty()) {
            Text(
                "まだ何も届いていません。TermuxやLinuxホストで " +
                    "eidolon-spatial notify \"build done\" や " +
                    "eidolon-spatial pin notes.md を実行すると、ここに現れます。",
            )
        }
        for (request in requests) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier.size(12.dp)
                                .background(spatialColor(request.color), CircleShape),
                        )
                        Text(
                            buildString {
                                append(if (request.kind == SpatialKind.NOTIFY) "通知" else "付箋")
                                request.title?.let { append(" · ").append(it) }
                                append(" · ").append(request.sourceHost)
                                request.expiresAtMs?.let { expires ->
                                    val remaining = ((expires - nowMs) / 1000).coerceAtLeast(0)
                                    append(" · あと ").append(remaining).append(" 秒")
                                }
                            },
                            Modifier.weight(1f),
                        )
                        TextButton(onClick = { SpatialObjects.remove(request.id) }) {
                            Text("削除")
                        }
                    }
                    Text(request.text)
                }
            }
        }
    }
}

private fun spatialColor(color: SpatialColor): Color = when (color) {
    SpatialColor.TEAL -> Color(0xFF2DD4BF)
    SpatialColor.VIOLET -> Color(0xFFA78BFA)
    SpatialColor.YELLOW -> Color(0xFFFACC15)
    SpatialColor.PINK -> Color(0xFFF472B6)
    SpatialColor.GREEN -> Color(0xFF4ADE80)
    SpatialColor.GRAY -> Color(0xFF9CA3AF)
}
