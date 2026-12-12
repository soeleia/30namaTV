package com.doxigo.tv30

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RangesTest {
    @Test
    fun longSeriesPreparesLandingAndFirstRangeBeforeBuildingOtherCardsOnDemand() {
        val built = mutableListOf<Int>()
        val items = (1..1100).map { number ->
            EpisodeItem(JSONObject()) {
                built += number
                Card(number.toString()) {}
            }
        }
        val rows = items.chunked(50)
        prepareEpisodeCards(rows, 20)
        assertEquals((1001..1050).toList() + (1..50), built)
        val jump = rows[15][13]
        assertEquals("764", jump.card.title)
        assertSame(jump.card, jump.card)
        assertEquals(101, built.size)

        built.clear()
        prepareEpisodeCards(rows, null)
        assertEquals(emptyList<Int>(), built)
        prepareEpisodeCards(rows.take(3), null)
        assertEquals((51..150).toList(), built)
    }

    @Test
    fun jumpUsesActualNumbersAndSkipsMissingEpisodes() {
        val files = (51..1151).filterNot { it == 95 }.map { JSONObject().put("info", JSONObject().put("episode_number", it)) }
        assertEquals(0 to 0, episodePosition(files, 51))
        assertNull(episodePosition(files, 95))
        assertEquals(0 to 49, episodePosition(files, 101))
        assertEquals(1 to 0, episodePosition(files, 102))
        assertEquals(21 to 49, episodePosition(files, 1151))
        assertEquals(0 to 3, episodePosition(files.take(5), 54))
        assertNull(episodePosition(files.take(5), 56))
    }

    @Test
    fun stretches() {
        for (count in listOf(0, 1, 12, 49, 50)) assertEquals(emptyList<IntRange>(), ranges(count)) // fits in one: unchanged
        assertEquals(listOf(0..49, 50..50), ranges(51)) // a remainder of one
        assertEquals(listOf(0..49, 50..99), ranges(100)) // an exact multiple
        assertEquals(listOf(0..49, 50..99, 100..149, 150..169), ranges(170)) // Black Clover
        assertEquals(22, ranges(1100).size) // One Piece-long
        assertEquals(1050..1099, ranges(1100).last())
        assertEquals(listOf(0..2, 3..4), ranges(5, size = 3))
    }
}
