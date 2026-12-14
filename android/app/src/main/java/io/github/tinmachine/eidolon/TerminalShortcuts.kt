package io.github.tinmachine.eidolon

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color

internal enum class TerminalAction(val label: String, val default: String) {
    IME("日本語入力", "Ctrl+Space"), HISTORY("履歴・検索", "Ctrl+F"), PASTE("貼り付け", "Ctrl+V")
}

internal fun terminalShortcutConflict(
    action: TerminalAction,
    label: String,
    bindings: Map<TerminalAction, String>,
    spatial: SpatialInputBindings,
): String? {
    if (label.isEmpty()) return null
    val chord = ShortcutChord.parse(label) ?: return "固定キーを避けて Ctrl+英字や F1〜F12 を指定してください"
    val other = bindings.entries.firstOrNull { it.key != action && it.value == label }
    if (other != null) return "${label} は専用端末の「${other.key.label}」で使用中です"
    val common = spatial.keyAction(null, chord) ?: return null
    return "${label} は共通設定の「${common.label}」で使用中です"
}

@Composable
internal fun TerminalShortcutSettings(
    bindings: Map<TerminalAction, String>,
    spatial: SpatialInputBindings,
    update: (Map<TerminalAction, String>) -> Unit,
) {
    var editing by remember { mutableStateOf<TerminalAction?>(null) }
    var chord by remember { mutableStateOf("") }
    var notice by remember(bindings, spatial) { mutableStateOf<String?>(null) }
    val defaults = TerminalAction.entries.associateWith { it.default }

    fun applyChange(changes: Map<TerminalAction, String>) {
        val next = bindings + changes
        notice = changes.firstNotNullOfOrNull { (action, value) ->
            terminalShortcutConflict(action, value, next, spatial)
        }
        if (notice == null) {
            update(next)
            editing = null
        }
    }

    for (action in TerminalAction.entries) {
        val value = bindings[action].orEmpty()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(action.label, color = Color.White)
            TextButton(onClick = { editing = action; chord = value; notice = null }) {
                Text(value.ifEmpty { "割り当てなし" })
            }
            TextButton(onClick = { applyChange(mapOf(action to "")) }) { Text("解除") }
            TextButton(onClick = { applyChange(mapOf(action to action.default)) },
                enabled = value != action.default) { Text("初期値に戻す") }
        }
        terminalShortcutConflict(action, value, bindings, spatial)?.let { Text(it) }
    }
    TextButton(onClick = { applyChange(defaults) }) { Text("キーをすべて初期値に戻す") }
    notice?.let { Text(it) }
    editing?.let { action ->
        OutlinedTextField(chord, { chord = it; notice = null }, singleLine = true, label = { Text("${action.label}のキー（例 Ctrl+Alt+J）") })
        val value = chord.trim()
        val problem = terminalShortcutConflict(action, value, bindings, spatial)
        problem?.let { Text(it) }
        Row {
            TextButton(enabled = value.isNotEmpty() && problem == null,
                onClick = { applyChange(mapOf(action to value)) }) { Text("適用") }
            TextButton(onClick = { editing = null; notice = null }) { Text("取消") }
        }
    }
}
