package io.github.tinmachine.eidolon

import android.content.Context
import android.media.AudioManager
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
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

internal data class MediaVolume(val current: Int, val maximum: Int) {
    val text get() = "$current / $maximum"
    val sweep get() = remainingHudArc(current.toDouble(), maximum.toDouble())
}

internal data class SoundLevel(val db: Int?, val moving: Boolean) {
    val strength get() = db?.let { ((it + 60) / 60f).coerceIn(0f, 1f) } ?: 0f
}

internal class SoundGate {
    private var lastSound: Long? = null
    fun sample(db: Int, now: Long): SoundLevel {
        val audible = db > -60
        if (audible) lastSound = now
        return SoundLevel(db.takeIf { audible }, lastSound?.let { now - it in 0 until 500L } == true)
    }
}

internal object QuestAudioHud {
    fun volume(context: Context): MediaVolume? {
        val audio = context.getSystemService(AudioManager::class.java) ?: return null
        return runCatching {
            MediaVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        }.getOrNull()
    }

    /** One private, short-lived listener per visible HUD. Only RMS bytes cross the loopback connection. */
    fun levels(context: Context) = flow {
        val token = UUID.randomUUID().toString()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 4_000
                if (TermuxStarter.startAudioMeter(context, token, server.localPort) != null) return@flow
                server.accept().use { peer ->
                    peer.soTimeout = 2_000
                    val input = DataInputStream(peer.getInputStream())
                    val proof = ByteArray(token.length)
                    input.readFully(proof)
                    if (!proof.contentEquals(token.toByteArray(Charsets.US_ASCII))) return@flow
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val code = input.read()
                        if (code !in 0..90) break
                        emit(code - 90)
                    }
                }
            }
        } catch (_: IOException) {
            // A stopped bridge or an older helper can still provide the existing status reading.
        } finally {
            TermuxStarter.cancel(token)
        }
    }.flowOn(Dispatchers.IO)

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
