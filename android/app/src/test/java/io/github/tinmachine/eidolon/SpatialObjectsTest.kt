package io.github.tinmachine.eidolon

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialObjectsTest {
    private fun requestJson(
        id: String = "0123456789abcdef0123456789abcdef",
        kind: String = "notify",
        text: String = "build done",
        createdAtMs: Long = 1_000_000L,
    ): JSONObject = JSONObject()
        .put("schema", 1)
        .put("id", id)
        .put("kind", kind)
        .put("text", text)
        .put("color", "violet")
        .put("ttl_seconds", 30)
        .put("created_at_ms", createdAtMs)
        .put("source", JSONObject().put("host", "termux"))

    @Test fun parsesAValidNotifyRequest() {
        val request = SpatialRequest.parse(requestJson())
        assertNotNull(request)
        assertEquals(SpatialKind.NOTIFY, request!!.kind)
        assertEquals(SpatialColor.VIOLET, request.color)
        assertEquals("termux", request.sourceHost)
        assertEquals(1_030_000L, request.expiresAtMs)
        assertFalse(request.isExpired(1_029_999L))
        assertTrue(request.isExpired(1_030_000L))
    }

    @Test fun pinWithoutTtlNeverExpires() {
        val json = requestJson(kind = "pin", text = "メモ").put("ttl_seconds", JSONObject.NULL)
        val request = SpatialRequest.parse(json)
        assertNotNull(request)
        assertNull(request!!.expiresAtMs)
        assertFalse(request.isExpired(Long.MAX_VALUE / 2))
    }

    @Test fun rejectsInvalidRequests() {
        assertNull(SpatialRequest.parse(requestJson().put("schema", 2)))
        assertNull(SpatialRequest.parse(requestJson(id = "not-an-id")))
        assertNull(SpatialRequest.parse(requestJson(kind = "chart")))
        assertNull(SpatialRequest.parse(requestJson(text = "  ")))
        assertNull(SpatialRequest.parse(requestJson(text = "x".repeat(2001))))
        assertNull(SpatialRequest.parse(requestJson(text = "bad\u0001text")))
        assertNull(SpatialRequest.parse(requestJson().put("color", "orange")))
        assertNull(SpatialRequest.parse(requestJson().put("ttl_seconds", 0)))
        assertNull(SpatialRequest.parse(requestJson().put("created_at_ms", 0)))
    }

    @Test fun storeDeduplicatesAndExpires() {
        val store = SpatialObjectStore()
        val request = SpatialRequest.parse(requestJson())!!
        assertTrue(store.offer(request, nowMs = 1_000_000L))
        assertFalse(store.offer(request, nowMs = 1_000_001L))
        assertEquals(1, store.snapshot(nowMs = 1_000_002L).size)
        assertEquals(0, store.snapshot(nowMs = 1_030_000L).size)
        assertFalse(store.offer(request, nowMs = 1_030_000L))
    }

    @Test fun storeEvictsOldestBeyondCapacity() {
        val store = SpatialObjectStore(maxEntries = 3)
        for (index in 0 until 5) {
            val json = requestJson(
                id = "%032x".format(index),
                text = "notice $index",
                createdAtMs = 1_000_000L + index,
            ).put("ttl_seconds", JSONObject.NULL)
            assertTrue(store.offer(SpatialRequest.parse(json)!!, nowMs = 1_000_000L))
        }
        assertEquals(
            listOf("notice 2", "notice 3", "notice 4"),
            store.snapshot(nowMs = 1_000_000L).map { it.text },
        )
    }

    @Test fun storeRemoveAndClear() {
        val store = SpatialObjectStore()
        val first = SpatialRequest.parse(requestJson())!!
        val second = SpatialRequest.parse(
            requestJson(id = "fedcba9876543210fedcba9876543210", text = "second"),
        )!!
        store.offer(first, nowMs = 1_000_000L)
        store.offer(second, nowMs = 1_000_000L)
        assertTrue(store.remove(first.id))
        assertFalse(store.remove(first.id))
        assertEquals(1, store.clear())
        assertEquals(0, store.snapshot(nowMs = 1_000_000L).size)
    }
}
