package com.doxigo.tv30

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** Presses start UNDISPATCHED, as Main.immediate starts them from a click: up to their first wait before the next line. */
class LibraryTest {
    /** The watchlist 30nama holds, which it can only list and toggle. */
    private val server = mutableSetOf<Int>()
    private var toggles = 0

    @Before
    fun standInFor30nama() {
        Library.clear()
        Library.myLists = { JSONObject("""{"watchlist":{"post":$server}}""") }
        Library.toggle = { _, id -> flip(id) }
    }

    private fun flip(id: Int) {
        toggles++
        if (!server.remove(id)) server.add(id)
    }

    private fun has() = Library.has("watchlist", 7)
    private fun shows() = Library.shows("watchlist", 7)
    private suspend fun press(on: Boolean) = Library.setMembership("watchlist", 7, on)

    @Test
    fun addNeverRemovesATitleAddedOnThePhone() = runTest {
        Library.load()
        val changes = Library.changes
        server.add(7) // on the phone, after the app loaded its lists
        assertFalse(shows())
        press(on = true)
        assertEquals(0, toggles)
        assertEquals(setOf(7), server)
        assertTrue(has())
        assertEquals(changes + 1, Library.changes) // home and an open grid catch up
        press(on = true)
        assertEquals(changes + 1, Library.changes) // nothing new to them
        press(on = false)
        assertEquals(1, toggles)
        assertTrue(server.isEmpty())
        assertFalse(has())
    }

    @Test
    fun aPressShowsAtOnceAndGoesBackWhenRefused() = runTest {
        Library.load()
        val answer = CompletableDeferred<Unit>()
        Library.toggle = { _, _ -> answer.await() }
        val pressed = async(start = CoroutineStart.UNDISPATCHED) { runCatching { press(on = true) } }
        assertTrue(shows())
        assertFalse(has()) // not until 30nama says so
        answer.completeExceptionally(IOException("refused"))
        assertTrue(pressed.await().isFailure)
        assertFalse(shows())
    }

    @Test
    fun aLostReplyIsAskedAboutAndNeverSentAgain() = runTest {
        Library.load()
        Library.toggle = { _, id -> flip(id); throw IOException("reply lost") }
        assertTrue(runCatching { press(on = true) }.isFailure)
        assertEquals(1, toggles)
        assertTrue(has())
        assertTrue(shows())
    }

    @Test
    fun nothingIsToggledWhileTheListsCannotBeRead() = runTest {
        Library.load()
        Library.myLists = { throw IOException("offline") }
        assertTrue(runCatching { press(on = true) }.isFailure)
        assertEquals(0, toggles)
        assertFalse(shows())
    }

    @Test
    fun theLatestPressIsWhatShowsWhileAnEarlierOneIsAnswered() = runTest {
        Library.load()
        val answers = List(2) { CompletableDeferred<Unit>() }
        Library.toggle = { _, id ->
            answers[toggles].await()
            flip(id)
        }
        val on = launch(start = CoroutineStart.UNDISPATCHED) { press(on = true) }
        val off = launch(start = CoroutineStart.UNDISPATCHED) { press(on = false) }
        assertFalse(shows())
        answers[0].complete(Unit)
        on.join()
        assertTrue(has())
        assertFalse(shows()) // the first answer does not turn the icon back on
        answers[1].complete(Unit)
        off.join()
        assertFalse(has())
        assertFalse(shows())
        assertEquals(2, toggles)
        assertTrue(server.isEmpty())
    }
}
