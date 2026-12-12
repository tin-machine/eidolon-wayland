package io.github.tinmachine.eidolon

import android.os.SystemClock
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Completed 6° sectors, newest first at the fixed recording head. A partial sector
 * emerges from the head while the remainder of the oldest sector is still visible. */
internal class AudioRibbonHistory {
    companion object {
        const val SLOTS = 60
        const val MAX_STEP = 19
        private const val SAMPLE_MS = 100L
    }

    private val steps = IntArray(SLOTS)
    private var next = 0
    private var samples = 0
    private var lastSampleAt = 0L
    private var peak = 0

    fun record(strength: Float, now: Long) {
        if (samples == 2) {
            steps[next] = peak
            next = (next + 1) % SLOTS
            samples = 0
        }
        val t = strength.coerceIn(0f, 1f)
        val step = (MAX_STEP * t * t * (3f - 2f * t)).roundToInt()
        peak = if (samples == 0) step else maxOf(peak, step)
        samples++
        lastSampleAt = now
    }

    /** -1 is the sector being written, 0 the most recent completed sector. */
    fun stepAtAge(age: Int): Int = if (age == -1) peak else steps[(next + SLOTS - 1 - age) % SLOTS]

    /** Interpolate travel between RMS observations without synthesizing extra samples. */
    fun fraction(now: Long, running: Boolean): Float {
        if (samples == 0) return 0f
        val travel = if (running) (now - lastSampleAt).coerceIn(0L, SAMPLE_MS).toFloat() / SAMPLE_MS else 1f
        return (samples - 1 + travel) / 2f
    }
}

/** Both edges follow the same ellipse. Only their vertical offset depends on the sound level. */
internal fun audioRibbonEdge(size: Size, maxHeight: Float, step: Int, lower: Boolean): Rect {
    val height = maxHeight * (.09f + .91f * step / AudioRibbonHistory.MAX_STEP)
    val top = (maxHeight + if (lower) height else -height) / 2f
    return Rect(0f, top, size.width, top + size.height - maxHeight)
}

@Composable
internal fun AudioRibbon(modifier: Modifier, color: Color, history: AudioRibbonHistory, running: Boolean) {
    val frame = remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(running) {
        if (running) {
            while (true) {
                frame.longValue = SystemClock.elapsedRealtime()
                delay(40)
            }
        }
    }
    Spacer(modifier.drawWithCache {
        val maxHeight = minOf(18.dp.toPx(), size.minDimension * .42f)
        val upper = Array(AudioRibbonHistory.MAX_STEP + 1) { audioRibbonEdge(size, maxHeight, it, lower = false) }
        val lower = Array(upper.size) { audioRibbonEdge(size, maxHeight, it, lower = true) }
        val path = Path()
        val front = color.copy(alpha = color.alpha * .78f)
        val back = front.copy(alpha = front.alpha * .65f)
        onDrawBehind {
            val travel = history.fraction(frame.longValue, running)
            // Distance is measured from the near center. The far face spans 90°..270° of travel.
            drawAudioSectors(path, history, travel, 15, 45, upper, lower, back)
            drawAudioSectors(path, history, travel, 45, 60, upper, lower, front)
            drawAudioSectors(path, history, travel, 0, 15, upper, lower, front)
            drawAudioSectors(path, history, travel, 59, 60, upper, lower, color)
            drawAudioSectors(path, history, travel, 0, 1, upper, lower, color)
        }
    })
}

private fun DrawScope.drawAudioSectors(path: Path, history: AudioRibbonHistory, travel: Float,
                                       start: Int, end: Int, upper: Array<Rect>, lower: Array<Rect>, color: Color) {
    val first = floor(start - travel).toInt()
    val last = ceil(end - travel).toInt() - 1
    fun trace(rims: Array<Rect>, reverse: Boolean) {
        val direction = if (reverse) -1 else 1
        val stop = if (reverse) first else last
        var age = if (reverse) last else first
        while (true) {
            val step = history.stepAtAge(age)
            val begin = age
            while (age != stop && history.stepAtAge(age + direction) == step) age += direction
            val from = maxOf(start.toFloat(), travel + minOf(begin, age))
            val to = minOf(end.toFloat(), travel + maxOf(begin, age) + 1f)
            val angle = 90f + 6f * (if (reverse) to else from)
            path.arcTo(rims[step], angle, (to - from) * 6f * direction, !reverse && begin == first)
            if (age == stop) break
            age += direction
        }
    }
    path.reset()
    trace(upper, false)
    trace(lower, true)
    path.close()
    drawPath(path, color)
}
