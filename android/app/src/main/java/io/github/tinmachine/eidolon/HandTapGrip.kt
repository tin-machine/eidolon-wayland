package io.github.tinmachine.eidolon

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize

internal class HandTapGrip(
    private val assign: (HandTapSlot, HandTapAssignment) -> Unit,
    private val claim: (Long) -> Unit,
    private val release: (Long) -> Unit,
) {
    data class Drag(
        val side: WristSide,
        val source: Long,
        val app: HandTapAssignment,
        val target: HandTapSlot? = null,
    )

    private data class Sample(val source: Long, val pressed: Boolean)

    val apps = mutableSetOf<() -> Pair<Rect, HandTapAssignment>?>()
    val targets = mutableSetOf<() -> Pair<Rect, HandTapSlot>?>()
    var panelSize = IntSize.Zero
    var drag by mutableStateOf<Drag?>(null)
        private set
    private val previous = mutableMapOf<WristSide, Sample>()

    fun sample(side: WristSide, source: Long, pressed: Boolean, available: Boolean, hit: () -> Offset?) {
        val last = previous.put(side, Sample(source, pressed))
        val held = drag
        if (held != null) {
            if (held.side != side) return
            if (held.source != source || !available) {
                finish()
                return
            }
            val target = point(hit())?.let { targetAt(targets, it) }
            if (pressed) {
                if (target != held.target) drag = held.copy(target = target)
            } else {
                finish()
                if (target != null) assign(target, held.app)
            }
        } else if (available && pressed && last?.source == source && !last.pressed) {
            val point = point(hit()) ?: return
            val app = targetAt(apps, point) ?: return
            drag = Drag(side, source, app)
            claim(source)
        }
    }

    fun lose(side: WristSide) {
        previous.remove(side)
        if (drag?.side == side) finish()
    }

    fun cancel() {
        previous.clear()
        finish()
    }

    fun closePanel() {
        cancel()
        panelSize = IntSize.Zero
        apps.clear()
        targets.clear()
    }

    private fun <T> targetAt(areas: Set<() -> Pair<Rect, T>?>, point: Offset): T? =
        areas.asSequence().mapNotNull { it() }.singleOrNull { point in it.first }?.second

    private fun point(uv: Offset?): Offset? = uv?.takeIf {
        it.x in 0f..1f && it.y in 0f..1f && panelSize.width > 0 && panelSize.height > 0
    }?.let { Offset(it.x * panelSize.width, it.y * panelSize.height) }

    private fun finish() {
        val held = drag ?: return
        drag = null
        release(held.source)
    }
}
