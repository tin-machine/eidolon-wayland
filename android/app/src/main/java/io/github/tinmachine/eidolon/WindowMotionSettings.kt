package io.github.tinmachine.eidolon

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.meta.spatial.core.Pose

internal data class WindowMotionFootprint(val pose: Pose, val width: Float, val height: Float)

internal data class WindowMotionChoice(
    val id: String,
    val title: String,
    val opening: MotionPreviewEffect?,
    val closing: MotionPreviewEffect?,
    val theme: MotionPreset? = null,
) {
    fun effect(open: Boolean) = if (open) opening else closing
    fun defaultDirection(sakura: SakuraParameters) = theme?.direction ?: when (id) {
        "SAKURA" -> sakura.direction
        else -> null
    }

    companion object {
        val none = WindowMotionChoice("NONE", "なし", null, null)
        val builtins = listOf(
            none,
            WindowMotionChoice("FUSUMA", "襖", MotionPreviewEffect.FUSUMA_OPEN, MotionPreviewEffect.FUSUMA_CLOSE),
            WindowMotionChoice("SAKURA", "桜吹雪", MotionPreviewEffect.SAKURA_OPEN, MotionPreviewEffect.SAKURA_CLOSE),

        ) + listOf(
            OpticalMotionTheme("FADE", "フェード", OpticalEffect.FADE),
            OpticalMotionTheme("LINE", "光の線", OpticalEffect.LINE),
            OpticalMotionTheme("WIREFRAME", "輪郭", OpticalEffect.WIREFRAME),
            OpticalMotionTheme("PARTICLES", "粒子", OpticalEffect.PARTICLES),
            OpticalMotionTheme("SCANLINE", "走査線", OpticalEffect.SCANLINE),
        ).map(::fromTheme) + MotionTheme.builtins.map(::fromTheme)

        fun fromTheme(theme: MotionPreset) = when (theme) {
            is MotionTheme -> WindowMotionChoice(
                theme.id, theme.title, MotionPreviewEffect.MOTIF_OPEN, MotionPreviewEffect.MOTIF_CLOSE, theme,
            )
            is OpticalMotionTheme -> WindowMotionChoice(
                theme.id, theme.title, MotionPreviewEffect.OPTICAL_OPEN, MotionPreviewEffect.OPTICAL_CLOSE, theme,
            )
        }
    }
}

internal data class WindowMotionPlayback(
    val effect: MotionPreviewEffect,
    val sakura: SakuraParameters,
    val theme: MotionPreset?,
    val direction: MotionDirection,
)

internal class WindowMotionSettings(context: Context) {
    private val preferences = context.getSharedPreferences("window_motion", Context.MODE_PRIVATE)
    private val opening = mutableStateOf(preferences.all["opening"] as? String)
    private val closing = mutableStateOf(preferences.all["closing"] as? String)
    private val directions = mutableStateMapOf<String, MotionDirection>().apply {
        for ((key, value) in preferences.all) {
            if (key.startsWith("direction:") && value is String) MotionDirection.parse(value)?.let { put(key, it) }
        }
    }

    fun choices(open: Boolean, imported: List<MotionPreset>) =
        (WindowMotionChoice.builtins + imported.map(WindowMotionChoice::fromTheme))
            .filter { it == WindowMotionChoice.none || it.effect(open) != null }

    fun choice(open: Boolean, imported: List<MotionPreset>): WindowMotionChoice {
        val id = if (open) opening.value else closing.value
        return choices(open, imported).firstOrNull { it.id == id } ?: WindowMotionChoice.none
    }

    fun select(choice: WindowMotionChoice, open: Boolean) {
        if (choice != WindowMotionChoice.none && choice.effect(open) == null) return
        preferences.edit().putString(if (open) "opening" else "closing", choice.id).apply()
        (if (open) opening else closing).value = choice.id
    }

    private fun directionKey(choice: WindowMotionChoice, open: Boolean) =
        "direction:${if (open) "opening" else "closing"}:${choice.id}"

    fun direction(choice: WindowMotionChoice, open: Boolean) = directions[directionKey(choice, open)]

    fun setDirection(choice: WindowMotionChoice, open: Boolean, direction: MotionDirection?) {
        val key = directionKey(choice, open)
        if (direction == null) directions.remove(key) else directions[key] = direction
        preferences.edit().putString(key, direction?.name).apply()
    }

    fun playback(open: Boolean, imported: List<MotionPreset>, sakura: SakuraParameters): WindowMotionPlayback? {
        val choice = choice(open, imported)
        val effect = choice.effect(open) ?: return null
        val direction = direction(choice, open) ?: choice.defaultDirection(sakura) ?: MotionDirection.RIGHT
        return WindowMotionPlayback(effect, sakura.copy(direction = direction), choice.theme, direction)
    }
}

@Composable
internal fun WindowMotionControls(
    settings: WindowMotionSettings,
    theme: NativeSessionHost.ThemeUi,
    preview: (WindowMotionPlayback) -> Unit,
) {
    var expanded by remember { mutableStateOf<String?>(null) }
    for (opening in listOf(true, false)) {
        val selected = settings.choice(opening, theme.motion)
        val playback = settings.playback(opening, theme.motion, theme.sakura)
        val defaultDirection = selected.defaultDirection(theme.sakura)
        val override = settings.direction(selected, opening)
        Text(if (opening) "窓を開くとき" else "窓を閉じるとき", color = Color.White)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val choiceMenu = "choice:$opening"
            val directionMenu = "direction:$opening"
            OutlinedButton(onClick = { expanded = if (expanded == choiceMenu) null else choiceMenu }) {
                Text(selected.title)
            }
            if (defaultDirection != null) {
                OutlinedButton(onClick = { expanded = if (expanded == directionMenu) null else directionMenu }) {
                    Text(override?.let { "方向 ${it.arrow}" } ?: "方向 テーマに従う ${defaultDirection.arrow}")
                }
            }
            OutlinedButton(enabled = playback != null && !theme.reduced, onClick = { playback?.let(preview) }) {
                Text(if (opening) "開く演出を試す" else "閉じる演出を試す")
            }
        }
        when (expanded) {
            "choice:$opening" -> MotionChoices(settings.choices(opening, theme.motion), selected, { it.title }) { choice ->
                settings.select(choice, opening)
                expanded = null
            }
            "direction:$opening" -> if (defaultDirection != null) {
                FilterChip(override == null, {
                    settings.setDirection(selected, opening, null)
                    expanded = null
                }, label = { Text("テーマに従う ${defaultDirection.arrow}") })
                MotionChoices(MotionDirection.entries, override, { it.arrow }, 4) { direction ->
                    settings.setDirection(selected, opening, direction)
                    expanded = null
                }
            }
        }
    }
    if (theme.reduced) Text("動きを抑える設定が有効です", color = Color.White)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> MotionChoices(
    choices: List<T>,
    selected: T?,
    label: (T) -> String,
    columns: Int = 3,
    select: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), maxItemsInEachRow = columns) {
        for (choice in choices) FilterChip(choice == selected, { select(choice) }, label = { Text(label(choice)) })
    }
}
