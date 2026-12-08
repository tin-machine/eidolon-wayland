package io.github.tinmachine.eidolon

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

internal enum class MicroGesture(val id: String, val label: String, val left: Boolean) {
    LEFT_TAP("micro.left.tap", "左手 · 親指タップ", true),
    LEFT_LEFT("micro.left.left", "左手 · 左へ", true),
    LEFT_RIGHT("micro.left.right", "左手 · 右へ", true),
    LEFT_BACK("micro.left.back", "左手 · 手前へ", true),
    LEFT_FORWARD("micro.left.forward", "左手 · 奥へ", true),
    RIGHT_TAP("micro.right.tap", "右手 · 親指タップ", false),
    RIGHT_LEFT("micro.right.left", "右手 · 左へ", false),
    RIGHT_RIGHT("micro.right.right", "右手 · 右へ", false),
    RIGHT_BACK("micro.right.back", "右手 · 手前へ", false),
    RIGHT_FORWARD("micro.right.forward", "右手 · 奥へ", false),
}

internal enum class SpatialInputAction(val id: String, val label: String, val category: String) {
    HUD("hud.toggle", "HUD の表示設定を切り替える", "HUD"),
    PREVIOUS("window.focus.previous", "前の窓に文字入力を移す", "窓"),
    NEXT("window.focus.next", "次の窓に文字入力を移す", "窓"),
    SUMMON("window.summon", "指した窓を手前に呼び寄せる", "窓"),
    RETURN("window.return", "呼び寄せた窓を元の配置に戻す", "窓"),
    WORK("workspace.work", "「作業」セットへ切り替える", "窓"),
    MONITOR("workspace.monitor", "「監視」セットへ切り替える", "窓"),
    LAUNCHER("launcher.open", "アプリランチャーを開く", "ランチャー"),
    SCROLL_BACK("foot.scrollback.previous", "foot の履歴を過去へ（Shift+PageUp）", "アプリ内"),
    SCROLL_FORWARD("foot.scrollback.next", "foot の履歴を現在方向へ（Shift+PageDown）", "アプリ内");

    val supportsKeyboard get() = this != SUMMON
    val keyboardId get() = "keyboard.$id"

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id }
    }
}

internal data class ResolvedSpatialInput(val id: String?, val source: String) {
    val action get() = SpatialInputAction.fromId(id)
    val label get() = action?.label ?: if (id == null) "未割り当て" else "未対応の操作（$id）"
}

internal data class SpatialInputBindings(
    val enabled: Boolean = false,
    val footPreset: Boolean = false,
    val common: Map<String, String> = emptyMap(),
    val apps: Map<String, Map<String, String>> = emptyMap(),
    val manualProfile: String? = null,
) {
    fun activeProfile(focusedApp: String?): String? =
        if (manualProfile == COMMON) null else manualProfile ?: focusedApp

    fun resolve(gesture: MicroGesture, app: String?): ResolvedSpatialInput {
        val key = gesture.id
        val override = apps[app]?.get(key)
        if (override == DISABLED) return ResolvedSpatialInput(null, "このアプリでは無効")
        if (override != null && override != COMMON) return ResolvedSpatialInput(override, "アプリ別")
        if (key in common) {
            val id = common.getValue(key)
            return ResolvedSpatialInput(id.takeUnless { it == DISABLED }, "ユーザー共通")
        }
        if (override != COMMON && app == FOOT && footPreset) {
            footDefaults[gesture]?.let { return ResolvedSpatialInput(it.id, "foot の推奨") }
        }
        return ResolvedSpatialInput(defaults[gesture]?.id, "製品共通既定")
    }

    fun assign(app: String?, gesture: MicroGesture, value: String?): SpatialInputBindings {
        return assignInput(app, gesture.id, value)
    }

    fun assignKey(app: String?, action: SpatialInputAction, chord: String?): SpatialInputBindings =
        assignInput(app, action.keyboardId, chord)

    fun keyFor(action: SpatialInputAction, app: String?): String? {
        if (!action.supportsKeyboard) return null
        val value = apps[app]?.get(action.keyboardId) ?: common[action.keyboardId]
        return value?.takeUnless { it == DISABLED }
    }

    fun keyConflict(action: SpatialInputAction, app: String?, chord: String?): String? {
        val next = assignKey(app, action, chord)
        val profiles = if (app != null) listOf(app) else listOf(null) + apps.keys
        for (profile in profiles) {
            val effective = next.keyFor(action, profile) ?: continue
            val other = SpatialInputAction.entries.firstOrNull { it != action && next.keyFor(it, profile) == effective }
            if (other != null) return "${profile?.removePrefix("linux:") ?: "共通"}の「${other.label}」で使用中です。"
        }
        return null
    }

    val keyboardChords: Set<String> by lazy {
        (sequenceOf(common) + apps.values.asSequence()).flatMap { it.asSequence() }
            .filter { (id, value) -> id.startsWith("keyboard.") && value != DISABLED }.map { it.value }.toSet()
    }

    fun keyAction(app: String?, chord: ShortcutChord): SpatialInputAction? =
        if (!chord.available) null else SpatialInputAction.entries.singleOrNull { keyFor(it, app) == chord.label }

    private fun assignInput(app: String?, key: String, value: String?): SpatialInputBindings {
        val bindings = (if (app == null) common else apps[app].orEmpty()).toMutableMap()
        if (value == null) bindings.remove(key) else bindings[key] = value
        return if (app == null) copy(common = bindings) else copy(apps = apps + (app to bindings))
    }

    companion object {
        const val COMMON = "use_common"
        const val DISABLED = "disabled"
        const val FOOT = "linux:foot"
        private val defaults = mapOf(
            MicroGesture.LEFT_TAP to SpatialInputAction.HUD,
            MicroGesture.LEFT_LEFT to SpatialInputAction.PREVIOUS,
            MicroGesture.LEFT_RIGHT to SpatialInputAction.NEXT,
            MicroGesture.LEFT_BACK to SpatialInputAction.SUMMON,
            MicroGesture.LEFT_FORWARD to SpatialInputAction.RETURN,
        )
        private val footDefaults = mapOf(
            MicroGesture.RIGHT_BACK to SpatialInputAction.SCROLL_BACK,
            MicroGesture.RIGHT_FORWARD to SpatialInputAction.SCROLL_FORWARD,
        )

        fun appKey(waylandId: String): String? {
            val id = waylandId.trim().removeSuffix(".desktop")
            return id.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }?.let { "linux:$it" }
        }
    }
}

internal class SpatialInputStore(context: Context) {
    private val preferences = context.getSharedPreferences("spatial_input_bindings", Context.MODE_PRIVATE)
    private val loaded = runCatching {
        preferences.getString("bindings", null)?.let(::decode) ?: SpatialInputBindings()
    }
    var bindings by mutableStateOf(loaded.getOrElse { SpatialInputBindings(enabled = false) })
        private set
    var problem by mutableStateOf(if (loaded.isFailure) "保存データを読み込めません。初期化で復旧できます。" else null)
        private set
    var unavailable by mutableStateOf(loaded.isFailure)
        private set

    fun save(next: SpatialInputBindings) {
        if (!preferences.edit().putString("bindings", encode(next).toString()).commit()) {
            problem = "ショートカットの保存に失敗しました。"
            return
        }
        bindings = next
        problem = null
        unavailable = false
    }

    companion object {
        internal fun decode(text: String): SpatialInputBindings {
            val json = JSONObject(text)
            require(json.getInt("schemaVersion") == 1 && json.getInt("defaultsVersion") == 1)
            val apps = json.getJSONObject("apps")
            return SpatialInputBindings(json.getBoolean("enabled"), json.getBoolean("footPreset"),
                decodeMap(json.getJSONObject("common")), apps.keys().asSequence().associateWith { decodeMap(apps.getJSONObject(it)) },
                json.opt("manualProfile") as? String)
        }

        private fun decodeMap(json: JSONObject): Map<String, String> =
            json.keys().asSequence().associateWith { json.get(it) as String }

        internal fun encode(value: SpatialInputBindings): JSONObject = JSONObject()
            .put("schemaVersion", 1).put("defaultsVersion", 1)
            .put("enabled", value.enabled).put("footPreset", value.footPreset)
            .put("common", JSONObject(value.common))
            .put("apps", JSONObject(value.apps.mapValues { JSONObject(it.value) }))
            .put("manualProfile", value.manualProfile ?: JSONObject.NULL)
    }
}
