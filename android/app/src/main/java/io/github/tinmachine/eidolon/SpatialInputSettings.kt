package io.github.tinmachine.eidolon

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun SpatialInputSettings(input: MicrogestureInput, terminalBindings: Map<TerminalAction, String>) {
    val store = input.store
    val saved = store.bindings
    var draft by remember(saved) { mutableStateOf(saved) }
    var app by remember { mutableStateOf<String?>(null) }
    var gesture by remember { mutableStateOf(MicroGesture.LEFT_TAP) }
    var editingKey by remember(app) { mutableStateOf<SpatialInputAction?>(null) }
    var search by remember { mutableStateOf("") }
    var changedOnly by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val apps = remember(saved) { (NativeSessionHost.shortcutAppIds() + saved.apps.keys + SpatialInputBindings.FOOT).distinct().sorted() }
    val current = draft.resolve(gesture, app)
    val running = input.capture
    val detected = input.last
    DisposableEffect(input) { onDispose { input.setCapture(null) } }
    LaunchedEffect(running, detected) {
        if (running == MicrogestureInput.Capture.REGISTER && detected != null &&
            detected.result != "追跡またはほかの入力で抑制") gesture = detected.gesture
    }

    HorizontalDivider()
    Text("操作の割り当て", style = MaterialTheme.typography.titleLarge)
    if (!input.available) Text("このセッションでは Microgestures を利用できません。手追跡設定と権限を確認してください。")
    store.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Microgestures を使う")
        Switch(draft.enabled, { draft = draft.copy(enabled = it) }, enabled = !store.unavailable)
    }
    Text("変更は「適用」で保存します。キーボードは Microgestures がオフでも使えます。", style = MaterialTheme.typography.bodySmall)
    val profiles: List<String?> = listOf(null) + apps
    ShortcutMenu(app?.removePrefix("linux:") ?: "共通設定", profiles) { value ->
        if (value != app) {
            app = value
            input.setCapture(null)
        }
    }
    val fixed = draft.manualProfile
    val mode = when (fixed) {
        null -> "入力中のアプリに追従"
        SpatialInputBindings.COMMON -> "共通設定を固定"
        else -> "${fixed.removePrefix("linux:")} の設定を固定"
    }
    Text("使用するプロファイル · $mode")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ draft = draft.copy(manualProfile = app ?: SpatialInputBindings.COMMON) }) {
            Text("表示中のプロファイルを使う")
        }
        if (fixed != null) TextButton({ draft = draft.copy(manualProfile = null) }) { Text("入力先に追従") }
    }
    if (app == SpatialInputBindings.FOOT) {
        FilterChip(draft.footPreset, { draft = draft.copy(footPreset = !draft.footPreset) },
            label = { Text("foot の推奨を使う") })
    }
    OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), label = { Text("操作・入力・割り当て元を検索") },
        singleLine = true)
    FilterChip(changedOnly, { changedOnly = !changedOnly }, label = { Text("変更済みのみ") })
    val overrides = if (app == null) draft.common else draft.apps[app].orEmpty()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("操作", Modifier.weight(1.15f), style = MaterialTheme.typography.titleMedium)
        Text("ジェスチャー", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Text("キーボード", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
    }
    for (action in SpatialInputAction.entries) {
        val gestures = MicroGesture.entries.filter { draft.resolve(it, app).action == action }
        val chord = draft.keyFor(action, app)
        val keyChanged = action.keyboardId in overrides
        val source = when {
            app != null && overrides[action.keyboardId] == SpatialInputBindings.DISABLED -> "このアプリでは無効"
            app != null && !keyChanged -> "共通設定を継承"
            keyChanged -> if (app == null) "ユーザー共通" else "アプリ別"
            else -> ""
        }
        val changed = keyChanged || MicroGesture.entries.any { item -> item.id in overrides &&
            (item in gestures || draft.assign(app, item, null).resolve(item, app).action == action) }
        if (changedOnly && !changed) continue
        val inputs = gestures.joinToString("、") { "${it.label}（${draft.resolve(it, app).source}）" }
        val fixed = commonKeyboardShortcuts.firstOrNull { it.action == action }
        if (search.isNotBlank() && !"${action.label} $inputs ${chord.orEmpty()} ${fixed?.chord.orEmpty()} $source"
                .contains(search.trim(), ignoreCase = true)) continue
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(action.label, Modifier.weight(1.15f))
            Column(Modifier.weight(1f)) {
                ShortcutMenu(gestures.joinToString("、") { it.label }.ifEmpty { "ジェスチャーを割り当てる" },
                    MicroGesture.entries, describe = { "${it.label} · ${draft.resolve(it, app).label}" }) { item ->
                    draft = draft.assign(app, item, action.id)
                    gesture = item
                }
                if (gestures.isNotEmpty()) Text(gestures.map { draft.resolve(it, app).source }.distinct().joinToString("、"),
                    style = MaterialTheme.typography.bodySmall)
            }
            Column(Modifier.weight(1f)) {
                if (action.supportsKeyboard) {
                    TextButton({ editingKey = if (editingKey == action) null else action }) { Text(chord ?: "キーを設定") }
                    if (fixed != null) Text("固定 · ${fixed.chord}", style = MaterialTheme.typography.bodySmall)
                    if (source.isNotEmpty()) Text(source, style = MaterialTheme.typography.bodySmall)
                } else Text("窓をビームで指す操作です", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (editingKey == action) key(app, action) {
            KeyboardShortcutEditor(draft, app, action, terminalBindings, { value ->
                draft = draft.assignKey(app, action, value)
                editingKey = null
            }, { editingKey = null })
        }
    }

    HorizontalDivider()
    Text("ジェスチャー別の詳細", style = MaterialTheme.typography.titleMedium)
    ShortcutMenu(gesture.label, MicroGesture.entries) { gesture = it }
    Text("適用後は ${current.label}（${current.source}）")
    val original = saved.resolve(gesture, app)
    if (current != original && original.action != null && current.id != original.id) {
        Text("適用すると「${original.label}」（${original.source}）から切り替わります。")
    }
    if (app != null) {
        TextButton({ draft = draft.assign(app, gesture, null) }) { Text("推奨を含む継承に戻す") }
        TextButton({ draft = draft.assign(app, gesture, SpatialInputBindings.COMMON) }) { Text("共通設定を使う") }
        TextButton({ draft = draft.assign(app, gesture, SpatialInputBindings.DISABLED) }) { Text("このアプリでは無効") }
    } else {
        TextButton({ draft = draft.assign(null, gesture, null) }) { Text("この入力を製品既定に戻す") }
        TextButton({ draft = draft.assign(null, gesture, SpatialInputBindings.DISABLED) }) { Text("共通で無効にする") }
    }
    ShortcutMenu("操作を割り当てる", SpatialInputAction.entries) { action ->
        draft = draft.assign(app, gesture, action.id)
    }
    if (current.action in setOf(SpatialInputAction.SCROLL_BACK, SpatialInputAction.SCROLL_FORWARD)) {
        Text("入力先が foot のときに使えます。スクロールの挙動は foot の設定に依存します。")
    }
    TextButton({
        draft = app?.let { draft.copy(apps = draft.apps - it) } ?: draft.copy(common = emptyMap())
    }) { Text(if (app == null) "共通の割り当てをすべて初期化" else "このアプリの割り当てをすべて継承に戻す") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ store.save(draft); editingKey = null; input.setCapture(null) }, enabled = saved != draft && !store.unavailable) { Text("適用") }
        TextButton({ draft = saved; editingKey = null; input.setCapture(null) }, enabled = saved != draft) { Text("取消") }
        if (store.unavailable || reset) {
            TextButton({ store.save(SpatialInputBindings(enabled = false)); reset = false }) { Text("保存データを初期化") }
        }
    }
    if (!store.unavailable && !reset) TextButton({ reset = true }) { Text("設定全体を初期化…") }

    HorizontalDivider()
    Text("入力テストと登録", style = MaterialTheme.typography.titleMedium)
    Text("ここで試したジェスチャーは、設定の確認だけに使います。親指で短くタップするか、指に沿って小さくスワイプします。")
    if (running == null) {
        TextButton({ input.setCapture(MicrogestureInput.Capture.TEST, gesture) }, enabled = input.available) {
            Text("選択中の動きを１回試す")
        }
        TextButton({ input.setCapture(MicrogestureInput.Capture.TEST) }, enabled = input.available) {
            Text("通常入力中の誤認識を測る")
        }
        TextButton({ input.setCapture(MicrogestureInput.Capture.REGISTER) }, enabled = input.available) {
            Text("実際の動きから入力を選ぶ")
        }
    } else {
        Text(if (running == MicrogestureInput.Capture.TEST) "測定中" else "登録する手と方向を検出中")
        if (detected != null) Text("${detected.gesture.label} · ${detected.result}")
        Button({ if (running == MicrogestureInput.Capture.TEST) input.finishTest() else input.setCapture(null) }) {
            Text(if (running == MicrogestureInput.Capture.TEST) "測定を終了" else "入力を確定")
        }
        TextButton({ input.setCapture(null) }) { Text("取消") }
    }
    if (input.testResult.isNotEmpty()) Text(input.testResult)
}

@Composable
private fun <T> ShortcutMenu(label: String, values: List<T>, describe: ((T) -> String)? = null, select: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        TextButton({ expanded = true }) { Text(label) }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 360.dp)) {
            for (value in values) {
                val title = describe?.invoke(value) ?: when (value) {
                    is MicroGesture -> value.label
                    is SpatialInputAction -> "${value.category} · ${value.label}"
                    is String -> value.removePrefix("linux:")
                    else -> "共通設定"
                }
                DropdownMenuItem(text = { Text(title) }, onClick = { expanded = false; select(value) })
            }
        }
    }
}


@Composable
private fun KeyboardShortcutEditor(config: SpatialInputBindings, app: String?, action: SpatialInputAction,
                                   terminalBindings: Map<TerminalAction, String>, change: (String?) -> Unit, close: () -> Unit) {
    val saved = ShortcutChord.parse(config.keyFor(action, app))
    var selection by remember { mutableStateOf(saved ?: ShortcutChord("F1", emptySet())) }
    val conflict = config.keyConflict(action, app, selection.label)
    Text("「${action.label}」のキー", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        for (mod in ShortcutModifier.entries) {
            FilterChip(mod in selection.modifiers, {
                val mods = selection.modifiers
                selection = selection.copy(modifiers = if (mod in mods) mods - mod else mods + mod)
            }, label = { Text(mod.name) })
        }
        ShortcutMenu(selection.key, ShortcutChord.keys.values.toList()) { selection = selection.copy(key = it) }
    }
    val error = when {
        selection.reserved != null -> "「${selection.reserved?.label}」の固定キーです。"
        !selection.available -> "文字キーには Ctrl・Alt・Meta のいずれかを追加してください。F1〜F12 は単独でも使えます。"
        else -> conflict
    }
    if (app == null) terminalBindings.entries.firstOrNull { it.value == selection.label }?.let {
        Text("専用端末の本文では「${it.key.label}」がこのキーを優先して使います。")
    }
    if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ change(selection.label) }, enabled = error == null) { Text("${selection.label} を割り当てる") }
        TextButton({ change(if (app == null) null else SpatialInputBindings.DISABLED) }) { Text("キーを解除") }
        if (app != null) {
            val inheritedConflict = config.keyConflict(action, app, null)
            TextButton({ change(null) }, enabled = inheritedConflict == null) { Text("共通設定に戻す") }
        }
        TextButton(close) { Text("閉じる") }
    }
}
