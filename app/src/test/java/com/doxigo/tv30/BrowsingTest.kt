package com.doxigo.tv30

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowsingTest {
    @Test
    fun allNotifyPagesReachEpisodeChecksInOrder() = runTest {
        val requests = mutableListOf<Int>()
        val followed = notifyTitles { page ->
            requests += page
            JSONObject("""{"page":$page,"pages":3,"posts":[{"id":$page},{"id":${page + 1}}]}""")
        }
        assertEquals(listOf(1, 2, 3), requests)
        assertEquals(listOf(1, 2, 3, 4), followed?.map { it.titleId })
        assertEquals(emptyList<JSONObject>(), notifyTitles { JSONObject("""{"pages":0,"posts":[]}""") })
    }

    @Test
    fun failedOrRepeatedNotifyPageCannotEraseOlderAlerts() = runTest {
        val first = JSONObject("""{"page":1,"pages":2,"posts":[{"id":15}]}""")
        assertNull(notifyTitles { if (it == 1) first else null })
        assertNull(notifyTitles { first })
        assertNull(notifyTitles { JSONObject("""{"pages":2,"posts":[{"id":15}]}""") })
        assertNull(notifyTitles { if (it == 1) first else JSONObject("""{"pages":1,"posts":[]}""") })
        assertNull(notifyTitles { if (it == 1) first else JSONObject() })
    }

    @Test
    fun savedFilterValuesSurviveLanguageSwitchesAndDuplicates() {
        val full = Filter("comedy", "FR", "fa", 7.5, 2010)
        val score = Filter(score = 8.0)
        val encoded = SavedFilters.encode(listOf(full, score, Filter(), full))
        assertEquals(listOf(full, score), SavedFilters.decode(encoded))
        assertEquals(emptyList<Filter>(), SavedFilters.decode(null))
        assertEquals(emptyList<Filter>(), SavedFilters.decode("incomplete"))
        assertEquals(emptyList<Filter>(), SavedFilters.decode("""[{"score":-5,"decade":1},{}]"""))
    }
}
