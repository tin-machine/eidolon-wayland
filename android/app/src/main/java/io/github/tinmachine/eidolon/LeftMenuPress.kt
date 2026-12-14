package io.github.tinmachine.eidolon

/** A tracked release after a short, observed press. Tracking must begin at neutral. */
internal class LeftMenuPress {
    private var neutral = false
    private var downAt: Long? = null

    fun reset() {
        neutral = false
        downAt = null
    }

    fun sample(down: Boolean?, now: Long): Boolean {
        if (down == null) { reset(); return false }
        if (down) {
            if (neutral && downAt == null) downAt = now
            return false
        }
        neutral = true
        val start = downAt ?: return false
        downAt = null
        return now - start in 1..450
    }
}
