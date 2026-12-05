package io.github.tinmachine.eidolon

import java.net.URI

internal class YouTubeLink private constructor(val videoId: String?) {
    val watchUrl: String get() = videoId?.let { "https://www.youtube.com/watch?v=$it" } ?: "https://www.youtube.com/"

    companion object {
        private val idPattern = Regex("[A-Za-z0-9_-]{11}")
        private val sharedUrls = Regex("""(?:^|\s)(https://\S+)""", RegexOption.IGNORE_CASE)

        fun parseShared(text: CharSequence?): YouTubeLink? {
            if (text == null || text.length > 8192) return null
            return sharedUrls.findAll(text)
                .mapNotNull { parse(it.groupValues[1]) }
                .filter { it.videoId != null }
                .distinctBy { it.videoId }
                .take(2)
                .toList()
                .singleOrNull()
        }

        fun parse(text: String): YouTubeLink? {
            val value = text.trim()
            if (value.isEmpty()) return YouTubeLink(null)
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in listOf(-1, 443)) return null
            val parts = uri.rawPath.orEmpty().trim('/').split('/')
            val id = when (uri.host?.lowercase()) {
                "youtu.be" -> parts.singleOrNull()
                "youtube.com", "www.youtube.com", "m.youtube.com" -> when {
                    parts == listOf("") -> return YouTubeLink(null)
                    parts == listOf("watch") -> uri.rawQuery.orEmpty().split('&').singleOrNull { it.startsWith("v=") }?.substring(2)
                    parts.size == 2 && parts.first() in setOf("shorts", "embed", "live") -> parts.last()
                    else -> null
                }
                else -> null
            }
            return id?.takeIf(idPattern::matches)?.let(::YouTubeLink)
        }
    }
}
