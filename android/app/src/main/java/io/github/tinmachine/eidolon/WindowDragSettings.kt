package io.github.tinmachine.eidolon

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One preference for app-window motion and MR launcher placement across all active panels. */
internal object WindowDragSettings {
    const val DEFAULT = 10
    val range = 1..20
    private const val KEY = "depth_multiplier"
    private val current = MutableStateFlow(DEFAULT)
    val multiplier = current.asStateFlow()
    private var preferences: SharedPreferences? = null

    @Synchronized fun initialize(context: Context) {
        if (preferences != null) return
        val prefs = context.getSharedPreferences("window_drag", Context.MODE_PRIVATE)
        current.value = (prefs.all[KEY] as? Int)?.takeIf { it in range } ?: DEFAULT
        preferences = prefs
    }

    @Synchronized fun setMultiplier(value: Int) {
        if (value !in range || value == current.value) return
        preferences?.edit()?.putInt(KEY, value)?.apply()
        current.value = value
    }
}
