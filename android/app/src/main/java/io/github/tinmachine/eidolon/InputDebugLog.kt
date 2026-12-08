package io.github.tinmachine.eidolon

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Callers supply event names, tracking states and error types only, never input text or profile values. */
internal object InputDebugLog {
    const val TAG = "EidolonInput"
    private var prefs: SharedPreferences? = null
    private val recent = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    var enabled by mutableStateOf(false)
        private set

    @Synchronized fun initialize(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences("input_diagnostics", Context.MODE_PRIVATE)
        enabled = prefs?.getBoolean("enabled", false) == true
    }

    @Synchronized fun enable(value: Boolean) {
        enabled = value
        prefs?.edit()?.putBoolean("enabled", value)?.apply()
        if (value) record { "recording_started" }
    }

    inline fun record(message: () -> String) {
        if (enabled) append(message())
    }

    @Synchronized internal fun append(message: String) {
        if (!enabled) return
        if (recent.size == 100) recent.removeFirst()
        recent.addLast("${time.format(Date())}  $message")
        Log.i(TAG, message)
    }

    @Synchronized fun entries() = recent.reversed()
}
