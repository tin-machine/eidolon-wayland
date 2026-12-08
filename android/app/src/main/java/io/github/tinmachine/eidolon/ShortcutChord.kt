package io.github.tinmachine.eidolon

import android.view.KeyEvent

internal data class ShortcutChord(val key: String, val modifiers: Set<ShortcutModifier>) {
    val label get() = (ShortcutModifier.entries.filter { it in modifiers }.map { it.name } + key).joinToString("+")
    val reserved get() = commonKeyboardShortcuts.firstOrNull { it.reserves(key, modifiers) }
    val available get() = key in keys.values && reserved == null &&
        (key in functionKeys || modifiers.any { it != ShortcutModifier.Shift } ||
            (modifiers.isNotEmpty() && key in navigation.values))

    companion object {
        private val navigation = mapOf(KeyEvent.KEYCODE_DPAD_LEFT to "Left", KeyEvent.KEYCODE_DPAD_RIGHT to "Right",
            KeyEvent.KEYCODE_DPAD_UP to "Up", KeyEvent.KEYCODE_DPAD_DOWN to "Down",
            KeyEvent.KEYCODE_PAGE_UP to "PageUp", KeyEvent.KEYCODE_PAGE_DOWN to "PageDown",
            KeyEvent.KEYCODE_MOVE_HOME to "Home", KeyEvent.KEYCODE_MOVE_END to "End")
        private val functionKeys = (1..12).map { "F$it" }
        val keys = buildMap {
            functionKeys.forEachIndexed { i, name -> put(KeyEvent.KEYCODE_F1 + i, name) }
            for (ch in 'A'..'Z') put(KeyEvent.KEYCODE_A + (ch - 'A'), ch.toString())
            for (i in 0..9) put(KeyEvent.KEYCODE_0 + i, i.toString())
            putAll(navigation)
            put(KeyEvent.KEYCODE_SPACE, "Space")
            put(KeyEvent.KEYCODE_TAB, "Tab")
        }

        fun fromEvent(event: KeyEvent): ShortcutChord? {
            val key = keys[event.keyCode] ?: return null
            val modifiers = buildSet {
                if (event.isCtrlPressed) add(ShortcutModifier.Ctrl)
                if (event.isAltPressed) add(ShortcutModifier.Alt)
                if (event.isShiftPressed) add(ShortcutModifier.Shift)
                if (event.isMetaPressed) add(ShortcutModifier.Meta)
            }
            return ShortcutChord(key, modifiers)
        }

        fun parse(label: String?): ShortcutChord? {
            if (label == null) return null
            val parts = label.split("+")
            val modifiers = parts.dropLast(1).map { name ->
                ShortcutModifier.entries.firstOrNull { it.name == name } ?: return null
            }
            return ShortcutChord(parts.last(), modifiers.toSet()).takeIf { it.label == label && it.available }
        }
    }
}

internal data class ShortcutKeyDispatch(val waitForModifiers: Boolean, val run: () -> Unit)

/** The terminal's synthetic Shift+Page key must follow the physical modifier releases on its input queue. */
internal class ShortcutKeyPresses {
    private val owned = mutableMapOf<Pair<Int, Int>, Long>()
    private val modifiers = mutableMapOf<Int, MutableMap<Int, Long>>()
    private val deferred = mutableMapOf<Int, () -> Unit>()

    fun reset() {
        modifiers.clear()
        deferred.clear()
    }

    fun removed(device: Int) {
        modifiers.remove(device)
        deferred.remove(device)
        owned.keys.removeAll { it.first == device }
    }

    fun down(device: Int, key: Int, time: Long, modifier: Boolean, resolve: () -> ShortcutKeyDispatch?): Boolean {
        val id = device to key
        if (owned[id] == time) return true
        deferred.remove(device)
        if (modifier) {
            modifiers.getOrPut(device) { mutableMapOf() }[key] = time
            return false
        }
        val dispatch = resolve() ?: return false
        if (dispatch.waitForModifiers && modifiers[device].isNullOrEmpty()) return false
        owned[id] = time
        if (dispatch.waitForModifiers) deferred[device] = dispatch.run else dispatch.run()
        return true
    }

    fun owns(device: Int, key: Int, time: Long) = owned[device to key] == time

    fun released(device: Int, key: Int, time: Long, cancelled: Boolean) {
        owned.remove(device to key, time)
        if (cancelled) deferred.remove(device)
        val held = modifiers[device] ?: return
        if (held.remove(key, time) && held.isEmpty()) {
            modifiers.remove(device)
            deferred.remove(device)?.invoke()
        }
    }
}
