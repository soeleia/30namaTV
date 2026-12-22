package com.doxigo.tv30

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.EmptyCoroutineContext

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ApiTest {
    @Test
    fun fastPlayWaitsOnlyForTheMatchingPageAndTakesItsAnswerOnce() = runTest {
        val answer = JSONObject("""{"hls":[{}]}""")
        val request = Api.beginStream(42, true)
        val player = async {
            Api.awaitStream(42, true)
            Api.takeStream(42, true, now = 100)
        }
        runCurrent()
        assertFalse(player.isCompleted)
        Api.awaitStream(42, false)
        Api.awaitStream(41, true)
        Api.finishStream(request, answer, now = 99)
        assertSame(answer, player.await())
        assertNull(Api.takeStream(42, true, now = 101))
    }

    @Test
    fun latePageCannotOverwriteTheNewOneAndFailureReleasesThePlayer() = runTest {
        val old = Api.beginStream(42, false)
        val current = Api.beginStream(40, true)
        val player = async { Api.awaitStream(40, true) }
        runCurrent()
        Api.finishStream(old, JSONObject("""{"hls":[{}]}"""), now = 10)
        assertNull(Api.takeStream(42, false, now = 11))
        assertFalse(player.isCompleted)
        Api.finishStream(current, null, now = 12)
        player.await()
        assertNull(Api.takeStream(40, true, now = 13))
    }

    @Test
    fun aJsonErrorMustNotConfirmAnAccountChange() {
        for (code in listOf(401, 403, 503)) {
            for (json in listOf("""{"error":"unavailable"}""", """{"success":true}""", "")) {
                assertThrows(IOException::class.java) { Api.parseAnswer(code, null, json, "user_list") }
            }
        }
        assertTrue(Api.sessionEnded(Api.parseAnswer(401, null, """{"success":false,"msg":"login required"}""", "user")))
        assertTrue(Api.parseAnswer(204, null, "", "observer").getBoolean("success"))
        assertThrows(Api.Throttled::class.java) { Api.parseAnswer(429, "2", "{}", "user_list") }
    }

    @Test
    fun onlyPlayableVariantsAreOffered() {
        val missing = JSONObject("""{"file":{"m3u8":[{"default":" "},{"default":"bad"}]}}""")
        assertFalse(Playlists.playable(missing))
        val mixed = JSONObject("""{"file":{"m3u8":[{"label":"1080p"},{"label":"720p","default":"bad","2ch":"https://example.test/720.m3u8"}]}}""")
        assertTrue(Playlists.playable(mixed))
        val candidate = Playlists.variants(mixed).single()
        assertEquals("720p", candidate.str("label"))
        assertEquals("https://example.test/720.m3u8", Playlists.url(mixed, candidate, "6ch"))
        assertTrue(Playlists.playable(JSONObject("""{"file":{"m3u8":"https://example.test/film.m3u8"}}""")))
    }

    private fun words(msg: String?, language: String = "fa", loggedIn: Boolean = true) =
        Api.refusalText(msg, language, loggedIn) { id ->
            when (id) {
                R.string.error_session -> "session"
                R.string.error_sign_in -> "sign in"
                R.string.error_server -> "server"
                R.string.error_no_video -> "no video"
                else -> error("unexpected string $id")
            }
        }

    @Test
    fun theTitlePagesStreamAnswerIsHandedOverOnce() {
        val answer = JSONObject("""{"hls":[{"info":{"file_id":"a"}}]}""")
        Api.keepStream(42, true, answer, now = 0)
        assertSame(answer, Api.takeStream(42, true, now = 1_000))
        assertNull(Api.takeStream(42, true, now = 1_000)) // once
        Api.keepStream(42, true, answer, now = 0)
        assertNull(Api.takeStream(43, true, now = 1_000)) // another title's player
        assertNull(Api.takeStream(42, true, now = 1_000)) // and it is gone all the same
        Api.keepStream(42, true, answer, now = 0)
        assertNull(Api.takeStream(42, false, now = 1_000)) // asked for as a subscriber's
        Api.keepStream(42, true, answer, now = 0)
        assertNull(Api.takeStream(42, true, now = 5 * 60_000)) // its signatures may have died
        Api.keepStream(42, true, JSONObject("""{"hls":[]}"""), now = 0)
        assertNull(Api.takeStream(42, true, now = 1_000)) // no files: the player asks, and says why itself
        Api.keepStream(42, true, answer, now = 0)
        Api.keepStream(42, true, null, now = 0) // the page asking again
        assertNull(Api.takeStream(42, true, now = 1_000))
    }

    @Test
    fun onlyARefusedSessionEndsIt() {
        fun ended(json: String) = Api.sessionEnded(JSONObject(json))
        assertTrue(ended("""{"success":false,"msg":"login required"}"""))
        assertTrue(ended("""{"success":false,"message":"Login Required"}"""))
        // 30nama failing in its own words must not sign the viewer out and take their watched episodes.
        assertFalse(ended("""{"success":false,"msg":"internal error"}"""))
        assertFalse(ended("""{"success":false}"""))
        assertFalse(ended("""{"success":false,"msg":null}"""))
        assertFalse(ended("""{"success":true,"result":{}}"""))
    }

    @Test
    fun userAgentIsAHeaderOkHttpTakes() {
        assertEquals("Mozilla/5.0 (Linux; Android 11; BRAVIA 4K)", Api.headerSafe("Mozilla/5.0 (Linux; Android 11; BRAVIA 4K)"))
        // A model named outside ASCII: OkHttp throws on such a header, which failed every call.
        assertEquals("Mozilla/5.0 (Linux; Android 9; TV )", Api.headerSafe("Mozilla/5.0 (Linux; Android 9; 电视TV 盒子)"))
        assertEquals("Mozilla/5.0", Api.headerSafe("电视"))
        okhttp3.Request.Builder().url("https://example.com").header("user-agent", Api.headerSafe("Mozilla/5.0 (Linux; Android 9; 电视\tTV\n)")).build()
    }

    @Test
    fun refusalsNeverShowCodesOrActions() {
        assertEquals("server", words(null))
        assertEquals("server", words("CODE_NOT_USED"))
        assertEquals("server", words("qrlogin_code failed"))
        assertEquals("session", words("Login Required"))
        assertEquals("sign in", words("login required", loggedIn = false))
        assertEquals("اشتراک شما به پایان رسیده است.", words("اشتراک شما به پایان رسیده است."))
        assertEquals("server", words("اشتراک شما به پایان رسیده است.", language = "en")) // Persian on an English screen
        assertEquals("no video", words("فایل M3U8 پیدا نشد")) // Black Clover's stream, 2026-11
        assertEquals("no video", words("فایل M3U8 پیدا نشد", language = "en"))
    }

    @Test
    fun readOnlyGuardCoversEveryAccountWrite() {
        fun write(action: String, vararg params: Pair<String, Any?>) = Api.isWrite(action, params)
        assertTrue(write("observer"))
        assertTrue(write("continue_watching_dismiss", "id" to 1))
        assertTrue(write("logout"))
        assertTrue(write("user_list", "action" to "add", "group" to "favorite", "post_id" to 1))
        assertTrue(write("user_list", "action" to "remove", "group" to "favorite", "post_id" to 1))
        assertTrue(write("user_list", "group" to "favorite")) // no action: assume the worst
        assertFalse(write("user_list", "action" to "list", "group" to "favorite"))
        assertFalse(write("home_stream"))
        assertFalse(write("qrlogin_code"))
    }

    @Test
    fun progressGoesOutOnTheMarks() {
        assertEquals(0L, Api.progressMark(-1)) // nothing reported yet
        assertEquals(0L, Api.progressMark(14)) // not sent: the old first report, which never landed
        assertEquals(15L, Api.progressMark(15))
        assertEquals(15L, Api.progressMark(29))
        assertEquals(2010L, Api.progressMark(2024)) // a pause between marks
    }

    @Test
    fun rateLimitsAreWaitedOutAndNothingElseIs() {
        fun failure(code: Int, text: String, retryAfter: String? = null) = Api.notJson(code, retryAfter, text, "home_stream")
        val page = "<html><title>Access denied</title><span class=\"cf-error-code\">1015</span><h2>You are being rate limited</h2></html>"

        val tooMany = failure(429, "<html>Too Many Requests</html>", retryAfter = "4")
        assertTrue(tooMany is Api.Throttled)
        assertEquals(4_000L, (tooMany as Api.Throttled).wait)
        assertEquals(10_000L, (failure(429, "", retryAfter = "120") as Api.Throttled).wait) // capped
        assertEquals(0L, (failure(429, "", retryAfter = "Wed, 21 Oct 2026 07:28:00 GMT") as Api.Throttled).wait)
        assertTrue(failure(429, "{\"success\":false}") is Api.Throttled)
        assertTrue(failure(403, "error code: 1015") is Api.Throttled) // the plain page API clients get
        assertTrue(failure(200, page) is Api.Throttled)

        val challenge = failure(403, "<html><title>Just a moment...</title></html>")
        val badGateway = failure(502, "<html>502 Bad Gateway</html>")
        val down = failure(503, "")
        for (e in listOf(challenge, badGateway, down)) {
            assertFalse(e is Api.Throttled)
            assertTrue(Api.movesHost(e))
        }
        assertTrue(Api.movesHost(SocketTimeoutException()))
        assertTrue(Api.movesHost(IOException("Cloudflare challenged host")))
        assertFalse(Api.movesHost(tooMany))
        assertFalse(Api.movesHost(Api.ApiError("login required")))
    }

    @Test
    fun writesAndSignInsGoOutOnce() {
        fun once(action: String, vararg params: Pair<String, Any?>) = Api.sendsOnce(action, params)
        assertTrue(once("observer"))
        assertTrue(once("logout"))
        assertTrue(once("qrlogin_login", "auth_code" to "x"))
        assertTrue(once("user_list", "action" to "add", "group" to "favorite", "post_id" to 1))
        assertFalse(once("user_list", "action" to "list", "group" to "favorite"))
        assertFalse(once("home_stream"))
        assertFalse(once("search", "query" to "x"))
    }

    @Test
    fun sessionDestinations() {
        val world = "https://world.hana-api.com/api/v2"
        val regional = "https://ir.kazem-api.com/api/v2"
        assertEquals(regional, Api.trustedEndpoint(regional))
        for (value in listOf(null, "https://example.org/api/v2", regional.replace("https:", "http:"), "$regional/other")) {
            assertEquals(world, Api.trustedEndpoint(value))
        }
        assertTrue(Api.sameOrigin(world.toHttpUrl(), "$world/action/test".toHttpUrl()))
        assertFalse(Api.sameOrigin(world.toHttpUrl(), regional.toHttpUrl()))
        assertFalse(Api.sameOrigin(world.toHttpUrl(), world.replace(".com/", ".com:8443/").toHttpUrl()))
    }

    @Test
    fun transportSendsOneListToggleEvenWhenAFollowUpIsRequested() {
        val received = AtomicInteger()
        val lost = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/lost") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            lost.incrementAndGet()
            exchange.close()
        }
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (received.incrementAndGet() == 1) {
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(503, -1)
            } else exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        val client = OkHttpClient()
        try {
            val body = Api.actionBody("user_list", arrayOf("action" to "add"))
            val request = Request.Builder().url("http://127.0.0.1:${server.address.port}/").post(body).build()
            client.newCall(request).execute().use { assertEquals(503, it.code) }
            assertEquals(1, received.get())
            val noReply = request.newBuilder().url(request.url.resolve("/lost")!!).build()
            assertThrows(IOException::class.java) { client.newCall(noReply).execute().close() }
            assertEquals(1, lost.get())
        } finally {
            client.connectionPool.evictAll()
            server.stop(0)
        }
    }

    @Test
    fun onlyWhatNeverReachedThirtyNamaGoesAgain() {
        assertTrue(Api.unsent(Api.Challenged("https://h")))
        assertTrue(Api.unsent(java.net.ConnectException()))
        assertTrue(Api.unsent(java.net.UnknownHostException()))
        assertFalse(Api.unsent(SocketTimeoutException())) // a read timeout may come after it landed
        assertFalse(Api.unsent(IOException("unexpected end of stream")))
        assertTrue(Api.movesHost(Api.Challenged("https://h")))
    }

    @Test
    fun screenCallsGoFirstTwoAtATimeAndSpacedOut() = runTest {
        val gate = Gate(slots = 2, backgroundSlots = 2, spacing = 100, now = { testScheduler.currentTime }, context = EmptyCoroutineContext)
        val started = mutableListOf<Pair<String, Long>>()
        fun call(name: String, background: Boolean) = launch {
            gate.pass(background) { started += name to currentTime; delay(1_000) }
        }
        call("search 1", background = true)
        call("search 2", background = true)
        call("search 3", background = true)
        call("single", background = false)
        call("stream", background = false)
        advanceUntilIdle()
        assertEquals(
            listOf("search 1" to 0L, "search 2" to 100L, "single" to 1_000L, "stream" to 1_100L, "search 3" to 2_000L),
            started,
        )
    }

    @Test
    fun backgroundCallsKeepToTwoAndGiveWayToAScreen() = runTest {
        val gate = Gate(slots = 4, backgroundSlots = 2, spacing = 100, now = { testScheduler.currentTime }, context = EmptyCoroutineContext)
        val started = mutableListOf<Pair<String, Long>>()
        fun call(name: String, background: Boolean) = launch {
            gate.pass(background) { started += name to currentTime; delay(1_000) }
        }
        call("search 1", background = true)
        call("search 2", background = true)
        call("search 3", background = true)
        call("single", background = false)
        call("stream", background = false)
        advanceUntilIdle()
        // The third search waits until fewer than two calls of any kind are in flight.
        assertEquals(
            listOf("search 1" to 0L, "search 2" to 100L, "single" to 200L, "stream" to 300L, "search 3" to 1_200L),
            started,
        )
    }

    @Test
    fun aRateLimitHoldsEveryStart() = runTest {
        val gate = Gate(slots = 2, backgroundSlots = 2, spacing = 100, now = { testScheduler.currentTime }, context = EmptyCoroutineContext)
        val started = mutableListOf<Long>()
        gate.pause(3_000)
        repeat(2) { launch { gate.pass(background = false) { started += currentTime } } }
        advanceUntilIdle()
        assertEquals(listOf(3_000L, 3_100L), started)
    }

    @Test
    fun callsGivenUpInLineLeaveNoSlotTaken() = runTest {
        val gate = Gate(slots = 1, backgroundSlots = 1, spacing = 0, now = { testScheduler.currentTime }, context = EmptyCoroutineContext)
        val ran = mutableListOf<String>()
        lateinit var handed: Job
        launch {
            gate.pass(background = false) { delay(1_000) }
            handed.cancel() // given the slot just now, gone before it could use it
        }
        handed = launch { gate.pass(background = false) { ran += "handed" } }
        launch { gate.pass(background = false) { ran += "queued" } }
        val dropped = launch { gate.pass(background = true) { ran += "dropped" } }
        advanceTimeBy(500)
        dropped.cancel() // still in line
        launch { gate.pass(background = true) { ran += "last" } }
        advanceUntilIdle()
        assertEquals(listOf("queued", "last"), ran)
    }

    @Test
    fun callsThatFailTogetherShareOneSearchForAHost() = runTest {
        for (found in listOf(true, false)) {
            val discovery = Discovery(now = { testScheduler.currentTime })
            var searches = 0
            suspend fun ask(force: Boolean = false) = discovery.find(force, moved = { false }) { searches++; delay(1_000); found }
            // The page's own Retry among them: a search that ended while it waited is as good as its own.
            val together = List(3) { async { ask() } } + async { ask(force = true) }
            assertEquals(List(4) { found }, together.awaitAll())
            assertEquals(found, ask()) // one that failed just after them
            assertEquals(1, searches)
            assertEquals(found, ask(force = true)) // a Retry pressed since searches again
            assertEquals(2, searches)
            delay(29_999)
            ask()
            assertEquals(2, searches)
            delay(1)
            ask()
            assertEquals(3, searches)
        }
    }

    @Test
    fun aSearchLeftHalfWayHoldsNobodyBack() = runTest {
        val discovery = Discovery(now = { testScheduler.currentTime })
        var searches = 0
        var host = "failed"
        suspend fun ask() = discovery.find(force = false, moved = { host != "failed" }) { searches++; delay(1_000); host = "other"; true }
        val left = launch { ask() }
        val waiting = async { ask() }
        advanceTimeBy(500)
        left.cancel() // its page was left
        assertTrue(waiting.await())
        assertEquals(2, searches)
        delay(60_000)
        assertTrue(ask()) // failed on the old host long ago: only follows
        assertEquals(2, searches)
    }

    @Test
    fun aQueryTurnedAwayAsShortIsNoResults() {
        assertTrue(Api.tooShort(Api.ApiError("server", "search cannot be empty")))
        assertTrue(Api.tooShort(Api.ApiError("server", "Search cannot be empty.")))
        assertFalse(Api.tooShort(Api.ApiError("session", "login required")))
        assertFalse(Api.tooShort(Api.ApiError("server")))
        assertFalse(Api.tooShort(java.io.IOException("search cannot be empty"))) // only the server's refusal
    }

    @Test
    fun aSignInCodeIsAskedAboutOnlyWhileItLives() {
        assertFalse(QrCode.alive(null, 0, 0)) // none yet, or dropped
        assertTrue(QrCode.alive("abc", 1_000, 1_000))
        assertTrue(QrCode.alive("abc", 1_000, 1_000 + QrCode.LIFETIME - 1))
        assertFalse(QrCode.alive("abc", 1_000, 1_000 + QrCode.LIFETIME))
    }

    @Test
    fun anUnscannedCodeIsNotADeadOne() {
        assertFalse(QrCode.expired(JSONObject("""{"success":false,"msg":"CODE_NOT_USED"}""")))
        assertFalse(QrCode.expired(JSONObject("""{"success":true,"result":{"token":"t"}}""")))
        assertFalse(QrCode.expired(JSONObject()))
    }

    @Test
    fun theSignInAsksQuicklyThenSlowlyThenRests() {
        assertEquals(QrCode.FAST, QrCode.pause(0)) // just appeared, or a key
        assertEquals(QrCode.FAST, QrCode.pause(QrCode.FAST_FOR - 1))
        assertEquals(QrCode.SLOW, QrCode.pause(QrCode.FAST_FOR))
        assertEquals(QrCode.SLOW, QrCode.pause(QrCode.REST_AFTER - 1))
        assertEquals(null, QrCode.pause(QrCode.REST_AFTER))
        // A TV left on the page asks a bounded number of times before it rests.
        var idle = 0L
        var asks = 0
        while (true) {
            idle += QrCode.pause(idle) ?: break
            asks++
        }
        assertTrue("asked $asks times", asks in 30..60)
    }

    @Test
    fun aReplacedCodeIsStillAskedAboutForOneMoreLife() {
        assertEquals(listOf("new", "old"), QrCode.asked("new", "old", 1_000, 1_000)) // the plate's first
        assertEquals(listOf("new", "old"), QrCode.asked("new", "old", 1_000, 1_000 + QrCode.LIFETIME - 1))
        assertEquals(listOf("new"), QrCode.asked("new", "old", 1_000, 1_000 + QrCode.LIFETIME))
        assertEquals(listOf("new"), QrCode.asked("new", null, 1_000, 1_000)) // the first code, or the last expired
        assertEquals(listOf("old"), QrCode.asked(null, "old", 1_000, 1_000)) // the new one called expired
    }

    @Test
    fun aCodeNeverOutstaysItsLifeInAPause() {
        assertEquals(QrCode.SLOW, QrCode.within(QrCode.SLOW, "abc", 1_000, 1_000))
        assertEquals(3_000L, QrCode.within(QrCode.SLOW, "abc", 1_000, 1_000 + QrCode.LIFETIME - 3_000))
        assertEquals(0L, QrCode.within(QrCode.SLOW, "abc", 1_000, 1_000 + QrCode.LIFETIME + 5_000)) // already dead
        assertEquals(QrCode.SLOW, QrCode.within(QrCode.SLOW, null, 1_000, 1_000 + QrCode.LIFETIME)) // none to outstay
    }
}
