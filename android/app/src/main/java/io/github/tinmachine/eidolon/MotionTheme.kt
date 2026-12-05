package io.github.tinmachine.eidolon

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class MotionDirection(val arrow: String, val angle: Int) {
    RIGHT("→", 0), DOWN_RIGHT("↘", -45), DOWN("↓", -90), DOWN_LEFT("↙", -135),
    LEFT("←", 180), UP_LEFT("↖", 135), UP("↑", 90), UP_RIGHT("↗", 45);

    val x = cos(angle * PI / 180).toFloat().let { if (kotlin.math.abs(it) < .00001f) 0f else it }
    val y = sin(angle * PI / 180).toFloat().let { if (kotlin.math.abs(it) < .00001f) 0f else it }

    companion object {
        fun parse(value: String) = entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

internal enum class MotionMotif {
    AUTUMN_LEAVES, SNOW, FEATHERS, CLOUDS, BUBBLES, WAVES, LIGHT_RIBBON, LIGHT_CURTAIN, WAGARA_RIBBONS
}

internal enum class RevealStrategy { SWEEP, STAGGERED_RIBBONS, BRUSH_TRAIL }

internal sealed interface MotionPreset {
    val id: String
    val title: String
    val direction: MotionDirection?
    val durationMs: Int
}

internal data class OpticalMotionTheme(
    override val id: String,
    override val title: String,
    val effect: OpticalEffect,
    override val durationMs: Int = effect.durationMs,
    override val direction: MotionDirection? = effect.direction,
) : MotionPreset

internal data class MotionTheme(
    override val id: String,
    override val title: String,
    val motif: MotionMotif,
    val strategy: RevealStrategy,
    override val direction: MotionDirection,
    override val durationMs: Int,
) : MotionPreset {
    companion object {
        val builtins = listOf(
            MotionTheme("autumn_leaves", "紅葉", MotionMotif.AUTUMN_LEAVES, RevealStrategy.SWEEP, MotionDirection.DOWN_RIGHT, 1050),
            MotionTheme("snow", "雪", MotionMotif.SNOW, RevealStrategy.SWEEP, MotionDirection.DOWN, 1150),
            MotionTheme("feathers", "羽根", MotionMotif.FEATHERS, RevealStrategy.SWEEP, MotionDirection.DOWN_RIGHT, 1250),
            MotionTheme("clouds", "雲", MotionMotif.CLOUDS, RevealStrategy.SWEEP, MotionDirection.RIGHT, 1250),
            MotionTheme("bubbles", "泡", MotionMotif.BUBBLES, RevealStrategy.SWEEP, MotionDirection.UP, 1100),
            MotionTheme("waves", "波", MotionMotif.WAVES, RevealStrategy.SWEEP, MotionDirection.RIGHT, 900),
            MotionTheme("light_ribbon", "光の帯", MotionMotif.LIGHT_RIBBON, RevealStrategy.BRUSH_TRAIL, MotionDirection.RIGHT, 1250),
            MotionTheme("light_curtain", "光のカーテン", MotionMotif.LIGHT_CURTAIN, RevealStrategy.SWEEP, MotionDirection.RIGHT, 1050),
            MotionTheme("wagara_ribbons", "和柄の帯", MotionMotif.WAGARA_RIBBONS, RevealStrategy.STAGGERED_RIBBONS, MotionDirection.RIGHT, 1000),
        )

        // The native manifest validator bounds the catalog and all values before this reaches Compose.
        fun imported(catalog: JSONObject?): List<MotionPreset> {
            val presets = catalog?.optJSONObject("presets") ?: return emptyList()
            val themeId = catalog.getString("id")
            return presets.keys().asSequence().sorted().map { key ->
                val entry = presets.getJSONObject(key)
                val id = "zip:$themeId:$key"
                val name = entry.getString("name")
                val duration = entry.getInt("duration_ms")
                val direction = MotionDirection.parse(entry.optString("direction"))
                if (entry.has("effect")) {
                    val effect = OpticalEffect.valueOf(entry.getString("effect").uppercase())
                    OpticalMotionTheme(id, name, effect, duration, direction ?: effect.direction)
                } else {
                    MotionTheme(id, name, MotionMotif.valueOf(entry.getString("motif").uppercase()),
                        RevealStrategy.valueOf(entry.getString("strategy").uppercase()),
                        checkNotNull(direction), duration)
                }
            }.toList()
        }
    }
}
