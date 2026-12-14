package io.github.tinmachine.eidolon

/** Stable app identity. Catalog labels, icons and per-session launch tokens may change. */
internal sealed interface AppRef {
    fun key(): String

    data class BuiltIn(val route: String) : AppRef {
        override fun key() = "eidolon:$route"
    }

    data class Hosted(val connection: String, val app: String) : AppRef {
        override fun key() = "$connection:$app"
    }

    companion object {
        fun forEntry(source: LauncherSource, entry: LauncherEntry, connection: String = launcherSourceKey(source)): AppRef =
            if (source == LauncherSource.EIDOLON) BuiltIn(entry.id)
            else Hosted(connection, entry.desktopId ?: entry.id)
    }
}

internal enum class SettingsRoute(val id: String, val label: String) {
    TOP("settings", "設定"),
    CONNECTIONS("settings.connections", "接続先"),
    HAND_TAP("settings.hand-tap", "手のタップランチャー"),
    WRIST("settings.wrist", "手首・棚"),
    HUD("settings.hud", "HUD"),
    SHORTCUTS("settings.shortcuts", "共通ショートカット"),
    KEYBOARD("settings.keyboard", "キーボード"),
    APPEARANCE("settings.appearance", "テーマ・外観"),
    LAYOUT("settings.layout", "窓の配置"),
    TERMUX("settings.termux", "Termux"),
    DIAGNOSTICS("settings.diagnostics", "診断");

    fun entry() = LauncherEntry(id, if (this == TOP) label else "設定 › $label", "builtin:settings", true, null)
}

internal enum class TerminalLauncher(val id: String, val label: String) {
    TERMUX("terminal.termux", "専用端末 · Termux"),
    OUTLINE("terminal.outline", "文字輪郭 PoC");

    fun entry() = LauncherEntry(id, label, "builtin:terminal", true, null)
    companion object {
        fun available(debug: Boolean) = entries.filter { it != OUTLINE || debug }
    }
}
