package io.github.tinmachine.eidolon

import org.junit.Assert.*
import org.junit.Test

class YouTubeLinkTest {
    private val id = "aqz-KE-bpKQ"

    @Test fun normalizesSharedAndWatchLinks() {
        for (input in listOf("https://youtu.be/$id?si=example", "https://m.youtube.com/watch?t=4&v=$id",
            "https://www.youtube.com/shorts/$id", "https://www.youtube.com/live/$id", "https://www.youtube.com/embed/$id")) {
            assertEquals("https://www.youtube.com/watch?v=$id", YouTubeLink.parse(input)?.watchUrl)
        }
        assertEquals("https://www.youtube.com/", YouTubeLink.parse("  ")?.watchUrl)
    }

    @Test fun rejectsOtherDestinationsAndMalformedVideoIds() {
        for (input in listOf("https://youtube.com.example/watch?v=$id", "https://example@youtube.com/watch?v=$id",
            "http://youtu.be/$id", "https://youtu.be/$id/extra", "https://youtube.com/watch?v=x", "javascript:alert(1)",
            "https://youtube.com/watch?v=$id&v=$id", "https://youtu.be:8080/$id")) {
            assertNull(input, YouTubeLink.parse(input))
        }
    }

    @Test fun findsOneDistinctVideoInSharedText() {
        for (input in listOf("https://youtu.be/$id", "動画のタイトル\nhttps://www.youtube.com/watch?v=$id",
            "https://youtu.be/$id https://www.youtube.com/watch?v=$id")) {
            assertEquals(id, YouTubeLink.parseShared(input)?.videoId)
        }
    }

    @Test fun rejectsSharesWithoutAnUnambiguousVideo() {
        for (input in listOf(null, "", "https://youtube.com/", "https://example.com/https://youtu.be/$id",
            "https://youtu.be/$id https://youtu.be/dQw4w9WgXcQ", "a".repeat(8200) + " https://youtu.be/$id")) {
            assertNull(input, YouTubeLink.parseShared(input))
        }
    }
}
