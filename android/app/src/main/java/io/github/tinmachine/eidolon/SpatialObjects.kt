package io.github.tinmachine.eidolon

import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject

/**
 * 空間CLI（#201）の依頼モデルと受け側ストア。
 *
 * `scripts/termux/eidolon-spatial` が書く schema 1 の依頼JSONを、
 * 転送経路によらず同じ形で受け取るための境界。spoolは信頼境界の外に
 * あるため、CLI側と同じ上限をここでも再検証する。
 * 描画は [SpatialObjectsPanel]、転送は後続作業で接続する。
 */
internal enum class SpatialKind { NOTIFY, PIN }

internal enum class SpatialColor { TEAL, VIOLET, YELLOW, PINK, GREEN, GRAY }

internal data class SpatialRequest(
    val id: String,
    val kind: SpatialKind,
    val text: String,
    val title: String?,
    val color: SpatialColor,
    val ttlSeconds: Int?,
    val createdAtMs: Long,
    val sourceHost: String,
) {
    val expiresAtMs: Long? get() = ttlSeconds?.let { createdAtMs + it * 1000L }

    fun isExpired(nowMs: Long): Boolean = expiresAtMs?.let { nowMs >= it } ?: false

    companion object {
        const val SCHEMA = 1
        const val NOTIFY_TEXT_LIMIT = 2000
        const val PIN_TEXT_LIMIT = 16000
        const val MAX_TTL_SECONDS = 86400

        private val ID_PATTERN = Regex("[0-9a-f]{32}")

        fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)

        /** 検証を通らない依頼は null。未知の kind・schema違いもここで落とす。 */
        fun parse(json: JSONObject): SpatialRequest? {
            if (json.optInt("schema", -1) != SCHEMA) return null
            val id = json.optString("id")
            if (!ID_PATTERN.matches(id)) return null
            val kind = when (json.optString("kind")) {
                "notify" -> SpatialKind.NOTIFY
                "pin" -> SpatialKind.PIN
                else -> return null
            }
            val text = json.optString("text")
            val limit = if (kind == SpatialKind.NOTIFY) NOTIFY_TEXT_LIMIT else PIN_TEXT_LIMIT
            if (text.isBlank() || text.length > limit) return null
            if (text.any { it.code < 0x20 && it != '\n' && it != '\t' }) return null
            val color = when (json.optString("color", "teal")) {
                "teal" -> SpatialColor.TEAL
                "violet" -> SpatialColor.VIOLET
                "yellow" -> SpatialColor.YELLOW
                "pink" -> SpatialColor.PINK
                "green" -> SpatialColor.GREEN
                "gray" -> SpatialColor.GRAY
                else -> return null
            }
            val ttl = if (json.isNull("ttl_seconds")) null else json.optInt("ttl_seconds", -1)
            if (ttl != null && ttl !in 1..MAX_TTL_SECONDS) return null
            val createdAtMs = json.optLong("created_at_ms", -1L)
            if (createdAtMs <= 0L) return null
            val title = json.optString("title").takeIf { it.isNotBlank() && it.length <= 255 }
            val sourceHost = json.optJSONObject("source")?.optString("host")
                ?.takeIf { it.isNotBlank() && it.length <= 255 } ?: "unknown"
            return SpatialRequest(id, kind, text, title, color, ttl, createdAtMs, sourceHost)
        }
    }
}

/**
 * 空間に置かれているオブジェクトの保持。件数上限と期限切れで
 * 空間が埋まらないことを、描画側ではなくここで保証する。
 */
internal class SpatialObjectStore(private val maxEntries: Int = MAX_ENTRIES) {
    private val requests = LinkedHashMap<String, SpatialRequest>()

    /** 受け入れたら true。同じIDの再送と、到着時点で期限切れの依頼は受けない。 */
    fun offer(request: SpatialRequest, nowMs: Long): Boolean {
        pruneExpired(nowMs)
        if (request.isExpired(nowMs) || requests.containsKey(request.id)) return false
        requests[request.id] = request
        while (requests.size > maxEntries) {
            requests.remove(requests.keys.first())
        }
        return true
    }

    fun remove(id: String): Boolean = requests.remove(id) != null

    fun clear(): Int {
        val removed = requests.size
        requests.clear()
        return removed
    }

    /** 期限切れを落としたうえで、古い順の一覧を返す。 */
    fun snapshot(nowMs: Long): List<SpatialRequest> {
        pruneExpired(nowMs)
        return requests.values.sortedBy { it.createdAtMs }
    }

    private fun pruneExpired(nowMs: Long) {
        requests.values.removeAll { it.isExpired(nowMs) }
    }

    companion object {
        const val MAX_ENTRIES = 64
    }
}

/** 転送経路（後続作業）と描画パネルをつなぐ共有状態。 */
internal object SpatialObjects {
    val store = SpatialObjectStore()

    /** 変更のたびに増える。パネルはこれを見て再描画する。 */
    val version = mutableStateOf(0)

    /** 依頼JSONを1件受け取る。検証・重複・期限切れで落ちたら false。 */
    fun offer(json: JSONObject, nowMs: Long = System.currentTimeMillis()): Boolean {
        val request = SpatialRequest.parse(json) ?: return false
        if (!store.offer(request, nowMs)) return false
        version.value++
        return true
    }

    /**
     * 転送バッチをまとめて受け取り、ackすべき依頼IDを返す。
     * 検証落ち・重複・期限切れの依頼も、IDが正しければack対象に含める。
     * そうしないとspoolに残り続けて後続の依頼を塞ぐ（at-least-once）。
     */
    fun offerBatch(requests: JSONArray, nowMs: Long = System.currentTimeMillis()): List<String> {
        val ackIds = LinkedHashSet<String>()
        for (index in 0 until minOf(requests.length(), MAX_BATCH)) {
            val json = requests.optJSONObject(index) ?: continue
            val id = json.optString("id")
            if (SpatialRequest.isValidId(id)) ackIds.add(id)
            offer(json, nowMs)
        }
        return ackIds.toList()
    }

    /** 1バッチの上限。Rust側の取得上限（16件）と一致させる。 */
    const val MAX_BATCH = 16

    fun remove(id: String) {
        if (store.remove(id)) version.value++
    }

    fun clear() {
        if (store.clear() > 0) version.value++
    }
}
