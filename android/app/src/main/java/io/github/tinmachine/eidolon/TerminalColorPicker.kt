package io.github.tinmachine.eidolon

import android.graphics.Color as Argb
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Hue runs horizontally, saturation vertically. Brightness is independent of the selected hue. */
@Composable
internal fun TerminalColorSetting(
    label: String,
    enabled: Boolean,
    fixed: Int?,
    onEnable: (Boolean) -> Unit,
    onColor: (Int?) -> Unit,
) {
    var choosing by remember { mutableStateOf(false) }
    var initial by remember { mutableIntStateOf(0xffc8ff00.toInt()) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = Color.White)
            Switch(enabled, onEnable, Modifier.semantics { contentDescription = label })
            TextButton(
                onClick = {
                    onColor(null)
                    choosing = false
                }
            ) {
                Text(if (fixed == null) "自動色 ✓" else "自動色")
            }
            TextButton(
                onClick = {
                    initial = fixed ?: initial
                    choosing = !choosing
                }
            ) {
                if (fixed != null)
                    Box(Modifier.size(18.dp).background(Color(fixed)).border(1.dp, Color.White))
                Text("色を選ぶ", Modifier.semantics { contentDescription = "${label}の色を選ぶ" })
            }
        }
        if (choosing)
            key(initial) {
                val hsv = remember { FloatArray(3).also { Argb.colorToHSV(initial, it) } }
                var h by remember { mutableFloatStateOf(hsv[0]) }
                var s by remember { mutableFloatStateOf(hsv[1]) }
                var v by remember { mutableFloatStateOf(hsv[2]) }
                val current = Argb.HSVToColor(floatArrayOf(h, s, v))
                val spectrum = remember {
                    Brush.horizontalGradient(
                        listOf(
                            Color.Red,
                            Color.Yellow,
                            Color.Green,
                            Color.Cyan,
                            Color.Blue,
                            Color.Magenta,
                            Color.Red,
                        )
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Canvas(
                        Modifier.weight(1f)
                            .height(120.dp)
                            .semantics { contentDescription = "${label}の色相・彩度" }
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    fun select(pos: Offset) {
                                        h = (pos.x / size.width).coerceIn(0f, 1f) * 359.99f
                                        s = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                                    }
                                    select(down.position)
                                    down.consume()
                                    do {
                                        val event = awaitPointerEvent()
                                        val pointer =
                                            event.changes.firstOrNull { it.id == down.id } ?: break
                                        select(pointer.position)
                                        pointer.consume()
                                    } while (pointer.pressed)
                                }
                            }
                    ) {
                        drawRect(spectrum)
                        drawRect(
                            Brush.verticalGradient(
                                listOf(Color.White.copy(alpha = 0f), Color.White)
                            )
                        )
                        drawRect(Color.Black.copy(alpha = 1f - v))
                        val pos = Offset(h / 360f * size.width, (1f - s) * size.height)
                        drawCircle(Color.Black, 8.dp.toPx(), pos, style = Stroke(4.dp.toPx()))
                        drawCircle(Color.White, 8.dp.toPx(), pos, style = Stroke(2.dp.toPx()))
                    }
                    Column {
                        Text("選択色", color = Color.White)
                        Box(
                            Modifier.size(46.dp)
                                .background(Color(current))
                                .border(1.dp, Color.White)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("明るさ", color = Color.White)
                    Slider(
                        v,
                        { v = it },
                        modifier =
                            Modifier.weight(1f).semantics { contentDescription = "${label}の明るさ" },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    for ((name, color) in
                        listOf(
                            "白" to -1,
                            "黒" to Argb.BLACK,
                            "黄緑" to 0xffc8ff00.toInt(),
                            "橙" to 0xffff9000.toInt(),
                            "水色" to Argb.CYAN,
                            "紫" to 0xffa060ff.toInt(),
                        )) {
                        Box(
                            Modifier.size(32.dp)
                                .background(Color(color))
                                .border(1.dp, Color.White)
                                .semantics { contentDescription = name }
                                .clickable {
                                    Argb.colorToHSV(color, hsv)
                                    h = hsv[0]
                                    s = hsv[1]
                                    v = hsv[2]
                                }
                        )
                    }
                }
                Row {
                    TextButton(
                        onClick = {
                            onColor(current)
                            initial = current
                            choosing = false
                        }
                    ) {
                        Text("この色を使う")
                    }
                    TextButton(onClick = { choosing = false }) { Text("取消") }
                }
            }
    }
}
