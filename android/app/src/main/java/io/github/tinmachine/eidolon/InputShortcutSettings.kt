package io.github.tinmachine.eidolon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

internal enum class ShortcutModifier { Ctrl, Alt, Shift, Meta }

internal data class KeyboardShortcut(
    val label: String,
    val key: String,
    val modifiers: Set<ShortcutModifier>,
    val allowExtraModifiers: Boolean = false,
) {
    val chord: String get() = (ShortcutModifier.entries.filter { it in modifiers }.map { it.name } + key).joinToString("+")

    fun reserves(key: String, modifiers: Set<ShortcutModifier>): Boolean =
        this.key == key && modifiers.containsAll(this.modifiers) &&
            (allowExtraModifiers || modifiers == this.modifiers)
}

internal val commonKeyboardShortcuts = listOf(
    KeyboardShortcut("IME の切り替え", "Space", setOf(ShortcutModifier.Shift)),
    KeyboardShortcut("アプリランチャーを開く", "L", setOf(ShortcutModifier.Ctrl, ShortcutModifier.Alt)),
    KeyboardShortcut("マウス操作の切り替え", "M", setOf(ShortcutModifier.Ctrl, ShortcutModifier.Alt), allowExtraModifiers = true),
)

@Composable
internal fun InputShortcutSettings() {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "共通ショートカットを閉じる" else "共通ショートカット")
    }
    if (!expanded) return
    for (shortcut in commonKeyboardShortcuts) {
        val extra = if (shortcut.allowExtraModifiers) "（Shift・Meta を同時に押しても予約）" else ""
        Text("${shortcut.chord}$extra · ${shortcut.label} · Eidolon 固定", color = Color.White)
    }
    Text("右コントローラー A+B · 窓を呼び寄せる／戻す · Eidolon 固定", color = Color.White)
    Text("マウス右クリック · アプリに右クリックを渡す", color = Color.White)
    var key by remember { mutableStateOf("Space") }
    var modifiers by remember { mutableStateOf(emptySet<ShortcutModifier>()) }
    Text("キーボードの組み合わせを確認", color = Color.White)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        commonKeyboardShortcuts.forEach { shortcut ->
            FilterChip(key == shortcut.key, { key = shortcut.key }, { Text(shortcut.key) })
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ShortcutModifier.entries.forEach { modifier ->
            FilterChip(modifier in modifiers, {
                modifiers = if (modifier in modifiers) modifiers - modifier else modifiers + modifier
            }, { Text(modifier.name) })
        }
    }
    val reserved = commonKeyboardShortcuts.filter { it.reserves(key, modifiers) }
    Text(
        if (reserved.isEmpty()) "Eidolon の共通割り当てとの競合なし"
        else "Eidolon が使用 · " + reserved.joinToString("、") { it.label },
        color = if (reserved.isEmpty()) Color.White else Color(0xFFFFD59E),
    )
    Text("Horizon OS や接続先アプリの割り当ては不明です。", color = Color.White)
}
