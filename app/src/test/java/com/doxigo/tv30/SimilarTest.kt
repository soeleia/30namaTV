package com.doxigo.tv30

import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SimilarTest {
    @Test
    fun leastRecentlyUsedRowsExpire() {
        val cache = Similar.Recommendations(limit = 2, ttl = 100)
        val title = listOf(JSONObject())
        cache.put("1/fa", title, 0)
        cache.put("1/en", emptyList(), 10)
        assertSame(title, cache.get("1/fa", 25))
        cache.put("2/fa", title, 50)
        assertNull(cache.get("1/en", 50))
        assertSame(title, cache.get("1/fa", 99))
        assertNull(cache.get("1/fa", 100))
        assertSame(title, cache.get("2/fa", 100))
    }
}
