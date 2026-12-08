package com.doxigo.tv30

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpNextTest {
    /** Three episodes, their credits at 43, 44 and 45 minutes. */
    private val ends = listOf(2_580L, 2_640L, 2_700L)

    @Test
    fun midEpisode() {
        assertEquals(1 to 1_200L, upNext(ends, 1, 1_200))
        assertEquals(1 to 2_639L, upNext(ends, 1, 2_639)) // a second short of the credits
    }

    @Test
    fun pastCreditsWithNext() {
        assertEquals(2 to 0L, upNext(ends, 1, 2_640)) // on the mark
        assertEquals(1 to 0L, upNext(ends, 0, 2_900)) // 91% in
    }

    @Test
    fun pastCreditsAtFinale() {
        assertEquals(2 to 0L, upNext(ends, 2, 2_750)) // starts over
        assertEquals(0 to 0L, upNext(listOf(6_900L), 0, 7_000)) // a film
    }

    @Test
    fun noEndMark() {
        assertEquals(0 to 2_900L, upNext(listOf(null, 2_640L), 0, 2_900))
        assertEquals(-1 to 300L, upNext(ends, -1, 300)) // a saved file the list no longer has
    }

    @Test
    fun nextAfterAFinishedEpisode() {
        assertEquals(2, nextFile(1 to 2_640L, ends)) // past the credits: the next one
        assertEquals(2, nextFile(0 to 2_600L, ends) { it == 1 }) // the one after already seen: on to the first that isn't
        assertNull(nextFile(1 to 1_200L, ends)) // still being watched
        assertNull(nextFile(2 to 2_750L, ends)) // a finale starts over: nothing next
        assertNull(nextFile(0 to 7_000L, listOf(6_900L))) // a film
        assertNull(nextFile(0 to 2_900L, listOf(null, 2_640L))) // no mark and no length: not known to be seen
        assertNull(nextFile(null, ends))
    }

    @Test
    fun nextByWhereThisTvLeftIt() {
        // The server's point lags, back at the start of the episode; this TV left it in the credits.
        val ids = listOf("a", "b", "c")
        val saved = JSONObject("""{"file_id":"b","time":30}""")
        assertEquals(2, nextFile(Watched.resumePoint(ids, saved, "b 2650"), ends))
        assertNull(nextFile(Watched.resumePoint(ids, saved, null), ends))
        // Watched further on another device since: its next, not this TV's.
        assertNull(nextFile(Watched.resumePoint(ids, JSONObject("""{"file_id":"c","time":900}"""), "b 2650"), ends))
    }

    @Test
    fun autoplayCountdown() {
        val none = Long.MAX_VALUE
        assertEquals(10, autoplayIn(10_000, none, 1f)) // the countdown starts: 10
        assertEquals(10, autoplayIn(9_001, none, 1f))
        assertEquals(9, autoplayIn(9_000, none, 1f))
        assertEquals(1, autoplayIn(1, none, 1f)) // the last moment still says 1
        assertEquals(0, autoplayIn(0, none, 1f)) // due: nothing left to say
        assertEquals(3, autoplayIn(8_000, 3_000, 1f)) // the file ends first, and plays the next then
        assertEquals(3, autoplayIn(none, 5_000, 2f)) // a key stopped the countdown; the end at double speed
        assertEquals(0, autoplayIn(none, 25_000, 1f)) // more than ten seconds off
        assertEquals(0, autoplayIn(none, none, 1f)) // neither
    }

    @Test
    fun marks() {
        assertEquals(2_580L, seconds("00:43:00"))
        assertEquals(95L, seconds("1:35"))
        assertNull(seconds("43m"))
    }
}
