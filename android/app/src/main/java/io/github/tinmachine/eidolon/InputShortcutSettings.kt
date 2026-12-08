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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

internal enum class ShortcutModifier { Ctrl, Alt, Shift, Meta }

internal data class KeyboardShortcut(
    val label: String,
    val key: String,
    val modifiers: Set<ShortcutModifier>,
    val allowExtraModifiers: Boolean = false,
    val action: SpatialInputAction? = null,
) {
    val chord: String get() = (ShortcutModifier.entries.filter { it in modifiers }.map { it.name } + key).joinToString("+")

    fun reserves(key: String, modifiers: Set<ShortcutModifier>): Boolean =
        this.key == key && modifiers.containsAll(this.modifiers) &&
            (allowExtraModifiers || modifiers == this.modifiers)
}

internal val commonKeyboardShortcuts = listOf(
    KeyboardShortcut("IME の切り替え", "Space", setOf(ShortcutModifier.Shift)),
    KeyboardShortcut(SpatialInputAction.LAUNCHER.label, "L", setOf(ShortcutModifier.Ctrl, ShortcutModifier.Alt),
        action = SpatialInputAction.LAUNCHER),
    KeyboardShortcut("マウス操作の切り替え", "M", setOf(ShortcutModifier.Ctrl, ShortcutModifier.Alt), allowExtraModifiers = true),
)

@Composable
internal fun InputShortcutSettings() {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "固定の入力操作を閉じる" else "固定の入力操作を見る")
    }
    if (!expanded) return
    for (shortcut in commonKeyboardShortcuts) {
        val extra = if (shortcut.allowExtraModifiers) "（Shift・Meta の同時押しを含む）" else ""
        FixedInputRow(shortcut.label, shortcut.chord + extra)
    }
    FixedInputRow("指した窓を手前に呼び寄せる", "右コントローラー A を押し、窓を指して離す")
    FixedInputRow("呼び寄せた窓を元の配置に戻す", "右 A を押しながら B、または同時押し")
    FixedInputRow("アプリに右クリックを渡す", "右 B 単独・左 Y・マウス右ボタン")
    FixedInputRow("クリック、ドラッグ", "人差し指のピンチ／トリガー")
    FixedInputRow("窓の移動、両手リサイズ", "中指のピンチ／側面グリップ")
    FixedInputRow("手首・手のタップランチャー", "各ランチャーの設定")

    var key by remember { mutableStateOf("Space") }
    var modifiers by remember { mutableStateOf(emptySet<ShortcutModifier>()) }
    Text("固定キーとの重複を確認")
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
    val reserved = commonKeyboardShortcuts.firstOrNull { it.reserves(key, modifiers) }
    Text(reserved?.let { "「${it.label}」の固定キーです。" } ?: "Eidolon の固定キーとの重複はありません。")
}

@Composable
private fun FixedInputRow(action: String, input: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(action, Modifier.weight(1f), color = Color.White)
        Text(input, Modifier.weight(1f), color = Color.White)
    }
}
