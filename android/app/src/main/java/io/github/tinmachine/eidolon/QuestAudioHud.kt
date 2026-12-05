package io.github.tinmachine.eidolon

import android.content.Context
import android.media.AudioManager
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class TermuxAudioState(val wireValue: String, val label: String) {
    IDLE("idle", "待機"),
    PLAYING("playing", "再生中"),
    STOPPED("stopped", "停止");

    companion object {
        fun fromOutput(output: String?): TermuxAudioState? =
            entries.firstOrNull { output?.trim() == "eidolon-audio-v1 ${it.wireValue}" }
    }
}

internal object QuestAudioHud {
    fun volume(context: Context): String {
        val audio = context.getSystemService(AudioManager::class.java) ?: return "—"
        return runCatching {
            "${audio.getStreamVolume(AudioManager.STREAM_MUSIC)} / ${audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        }.getOrDefault("—")
    }

    suspend fun termuxState(context: Context): TermuxAudioState? {
        val token = UUID.randomUUID().toString()
        val response = CompletableDeferred<TermuxAudioState?>()
        try {
            if (TermuxStarter.readAudio(context, token) { response.complete(it) } != null) return null
            return withTimeoutOrNull(4_000) { response.await() }
        } finally {
            TermuxStarter.cancel(token)
        }
    }
}
