package io.github.tinmachine.eidolon

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

internal enum class TerminalAction(val label: String, val default: String) {
    IME("日本語入力", "Ctrl+Space"), HISTORY("履歴・検索", "Ctrl+F"), PASTE("貼り付け", "Ctrl+V")
}

@Composable
internal fun TerminalShortcutSettings(
    bindings: Map<TerminalAction, String>,
    update: (TerminalAction, String) -> Unit,
) {
    var editing by remember { mutableStateOf<TerminalAction?>(null) }
    var chord by remember { mutableStateOf("") }
    for (action in TerminalAction.entries) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(action.label, color = Color.White)
            TextButton(onClick = { editing = action; chord = bindings[action].orEmpty() }) {
                Text(bindings[action].orEmpty().ifEmpty { "割り当てなし" })
            }
            TextButton(onClick = { update(action, ""); editing = null }) { Text("解除") }
        }
    }
    TextButton(onClick = {
        TerminalAction.entries.forEach { update(it, it.default) }
        editing = null
    }) { Text("キーをすべて初期値に戻す") }
    editing?.let { action ->
        OutlinedTextField(chord, { chord = it }, singleLine = true, label = { Text("${action.label}のキー（例 Ctrl+Alt+J）") })
        val parsed = ShortcutChord.parse(chord.trim())
        val duplicate = bindings.any { (other, value) -> other != action && value == chord.trim() }
        if (parsed == null || duplicate) Text("共通キー・重複を避けて Ctrl+英字や F1〜F12 を指定してください")
        Row {
            TextButton(enabled = parsed != null && !duplicate, onClick = { update(action, chord.trim()); editing = null }) { Text("適用") }
            TextButton(onClick = { editing = null }) { Text("取消") }
        }
    }
}
