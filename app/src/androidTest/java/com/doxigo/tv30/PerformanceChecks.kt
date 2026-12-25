package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.View
import androidx.leanback.widget.ArrayObjectAdapter
import androidx.leanback.widget.ListRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator

/** Run with adb shell am instrument -w com.doxigo.tv30.test/com.doxigo.tv30.PerformanceChecks. */
class PerformanceChecks : Instrumentation() {
    private var requestedCheck: String? = null
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        requestedCheck = arguments?.getString("check")
        start()
    }

    /**
     * The checks swap the session, language and settings out and back with apply(), and the
     * process dies as the run ends: an unwritten restore once signed a real emulator out. A
     * commit on each file waits for every write before it.
     */
    override fun finish(resultCode: Int, results: Bundle?) {
        targetContext.filesDir.resolve("home").deleteRecursively() // no fixture stays behind as a kept page
        File(targetContext.applicationInfo.dataDir, "shared_prefs").list().orEmpty().forEach {
            targetContext.getSharedPreferences(it.removeSuffix(".xml"), Context.MODE_PRIVATE).edit().commit()
        }
        super.finish(resultCode, results)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onStart() {
        waitForIdleSync()
        targetContext.filesDir.resolve("home").deleteRecursively() // nor does a kept page answer for a fixture
        if (requestedCheck in setOf("controls", "title", "subtitles", "secondsubtitle", "subtitleoffer", "translate", "skip", "playback", "watched", "cards")) {
            PlayerActivity.testMediaSource = {
                androidx.media3.exoplayer.source.SilenceMediaSource.Factory().setDurationUs(300_000_000).createMediaSource()
            }
        }
        when (requestedCheck) {
            "streamfar", "streamheld", "streampinned", "streamnarrow", "streamnear", "streamoff", "streamdisk", "streamnext", "streamback", "streamrefused", "streamsilent", "streamquiet", "streamopen" -> return StreamTiming.run(this, checkNotNull(requestedCheck))
            "cards", "hometiming" -> return TimingChecks.run(this, home = requestedCheck == "hometiming")
            "intro" -> return IntroChecks.run(this)
            "controls" -> return ControlsChecks.run(this)
            "alignment" -> return AlignmentChecks.run(this)
            "trailer" -> return TrailerChecks.run(this)
            "subtitles" -> return SubtitleChecks.run(this)
            "secondsubtitle" -> return SubtitleChecks.run(this, two = true)
            "subtitleoffer" -> return SubtitleChecks.run(this, offer = true)
            "translate" -> return TranslateChecks.run(this)
            "skip" -> return SkipChecks.run(this)
            "playback" -> return PlaybackChecks.run(this)
            "title" -> return TitleChecks.run(this)
            "lists" -> return ListsChecks.run(this)
            "search" -> return SearchGridChecks.run(this)
            "genres" -> return GenresChecks.run(this)
            "updates" -> return UpdatesChecks.run(this)
            "watched" -> return WatchedChecks.run(this)
            "resume" -> return ResumeChecks.run(this)
            "filters" -> return FiltersChecks.run(this)
            "captions" -> return CaptionChecks.run(this)
            "dismiss" -> return DismissChecks.run(this)
            "preview" -> return SeekPreviewChecks.run(this)
            "logos" -> return LogoChecks.run(this)
            "episodes" -> return EpisodeChecks.run(this)
            "seasons" -> return SeasonsChecks.run(this)
            "manyseasons" -> return ManySeasonsChecks.run(this)
            "playernotice" -> return PlayerNoticeChecks.run(this)
            "offline" -> return OfflineChecks.run(this)
            "gridnote" -> return GridNoteChecks.run(this)
            "homenote" -> return HomeNoteChecks.run(this)
            "searchnote" -> return SearchNoteChecks.run(this)
            "performance", null -> Unit // below
            // A name the runner knows and this does not must not pass as the performance suite.
            else -> return finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "FAIL: unknown check $requestedCheck\n") })
        }
        val result = Bundle()
        try {
            runBlocking {
                pagerCancelsReplacedRequests()
                listRemovalWhilePaging()
                pagesTogetherLandInOrder()
                homeDoesNotWaitForExtras(signedIn = false)
                homeDoesNotWaitForExtras(signedIn = true)
            }
            brokenKeyIsReplaced()
            result.putString("stream", "PASS: pager reset/cancel, list removal while paging, two pages at once landing in order, guest and signed-in startup with blocked extras, late row order, broken storage key replaced\n")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun pagerCancelsReplacedRequests() = withContext(Dispatchers.Main) {
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val cancelled = mutableListOf<Int>()
        val started = List(3) { CompletableDeferred<Unit>() }
        val stopped = List(3) { CompletableDeferred<Unit>() }
        var requests = 0
        var errors = 0
        val pager = Pager(scope, ArrayObjectAdapter(), { error("No response expected") }, onError = { errors++ }) {
            val request = ++requests
            started[request - 1].complete(Unit)
            try { awaitCancellation() } finally {
                cancelled += request
                stopped[request - 1].complete(Unit)
            }
        }
        try {
            pager.reset()
            withTimeout(5_000) { started[0].await() }
            check(requests == 1)
            pager.reset()
            withTimeout(5_000) { stopped[0].await(); started[1].await() }
            check(requests == 2 && cancelled == listOf(1)) { "Reset left the old request running" }
            pager.cancel()
            withTimeout(5_000) { stopped[1].await() }
            check(cancelled == listOf(1, 2) && errors == 0) { "Search cancellation leaked work or showed an error" }
            pager.reset()
            withTimeout(5_000) { started[2].await() }
            check(requests == 3) { "Pager did not restart after cancellation" }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun listRemovalWhilePaging() = withContext(Dispatchers.Main) {
        withTimeout(5_000) {
            val items = ArrayObjectAdapter()
            val oldPage = CompletableDeferred<Unit>()
            var cancelled = false
            var empty = false
            var removed = false
            val pager = Pager(this, items, { Card(it.titleId.toString(), source = it) {} }, onEmpty = { empty = true }) { page ->
                if (!removed && page == 2) {
                    oldPage.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                }
                val start = (page - 1) * 2 + if (removed) 2 else 1
                org.json.JSONObject("""{"page":$page,"pages":2,"posts":[{"id":$start},{"id":${start + 1}}]}""")
            }
            pager.reset()
            while (items.size() < 2) delay(10)
            val kept = items[1]
            pager.onSelected(kept)
            oldPage.await()
            removed = true
            pager.removeFromList(setOf(1))
            while (items.size() < 4) delay(10)
            check(cancelled && items[0] === kept)
            check((0 until items.size()).map { (items[it] as Card).title } == listOf("2", "3", "4", "5"))
            pager.removeFromList(setOf(2, 3, 4, 5))
            check(empty && items.size() == 0)
        }
    }

    /** At the end of a page: two pages at once, never three; the second waits for the first, and a failure asks for both again. */
    private suspend fun pagesTogetherLandInOrder() = withContext(Dispatchers.Main) {
        withTimeout(10_000) {
            val items = ArrayObjectAdapter()
            val calls = mutableListOf<Int>()
            val answers = List(8) { CompletableDeferred<Boolean>() } // by call: whether it succeeds
            var errors = 0
            val pager = Pager(this, items, { Card(it.titleId.toString(), source = it) {} }, onError = { errors++ }) { page ->
                val call = calls.size.also { calls += page }
                if (!answers[call].await()) throw java.io.IOException("Fixture")
                val posts = (1..24).joinToString(",") { """{"id":${(page - 1) * 24 + it}}""" }
                org.json.JSONObject("""{"page":$page,"pages":6,"posts":[$posts]}""")
            }
            suspend fun until(what: String, condition: () -> Boolean) {
                repeat(200) { if (condition()) return; delay(10) }
                error("$what: calls=$calls cards=${items.size()} errors=$errors")
            }
            pager.reset()
            until("First page not asked for") { calls == listOf(1) }
            answers[0].complete(true)
            until("First page did not land") { items.size() == 24 }
            check(calls == listOf(1)) { "An unvisited grid went past its first page: $calls" }
            pager.onSelected(items[0])
            delay(100)
            check(calls == listOf(1, 2)) { "At the top only the next page is near: $calls" }
            pager.onSelected(items[23])
            delay(100)
            check(calls == listOf(1, 2, 3)) { "At the end two pages load together, not three: $calls" }
            answers[2].complete(true) // page 3 before page 2
            delay(100)
            check(items.size() == 24) { "Page 3 landed before page 2" }
            answers[1].complete(true)
            until("Pages 2 and 3 did not land") { items.size() == 72 }
            check((0 until 72).all { (items[it] as Card).title == "${it + 1}" }) { "Pages landed out of order" }
            pager.onSelected(items[71])
            until("Pages 4 and 5 not asked for") { calls == listOf(1, 2, 3, 4, 5) }
            answers[4].complete(true)
            answers[3].complete(false)
            until("The failed page was not reported once") { errors == 1 }
            check(items.size() == 72) { "Page 5 landed without page 4" }
            pager.onSelected(items[71])
            until("The failed page was not asked for again") { calls == listOf(1, 2, 3, 4, 5, 4, 5) }
            pager.cancel()
        }
    }

    private suspend fun homeDoesNotWaitForExtras(signedIn: Boolean) {
        val releaseMenu = CountDownLatch(1)
        val menuStarted = CompletableDeferred<Unit>()
        val originalClient = Api.http
        val originalToken = Api.token
        val originalUser = Api.user
        val originalIntro = Intro.shown
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        var activity: MainActivity? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val action = chain.request().url.pathSegments.last()
            if (action == "test") check(chain.request().header("c-token") == null) { "Discovery sent a session token" }
            val body = when (action) {
                "test" -> "{}"
                "home_stream" -> """{"movies":{"posts":[{"id":1,"title":{"english":"Performance test"},"options":{"title_type":"movie"}}]}}"""
                else -> {
                    if (action == "menu") menuStarted.complete(Unit)
                    if (!releaseMenu.await(15, TimeUnit.SECONDS)) throw java.io.IOException("Menu was never released")
                    when (action) {
                        "menu" -> """{"categories":[{"name":"Test category","slug":"movies"}]}"""
                        "user" -> """{"user_id":42}"""
                        "user_mylist" -> """{"watchlist":{"post":[1]}}"""
                        "user_list" -> """{"posts":[]}"""
                        "continue_watching" -> """{"posts":[{"id":2,"title":{"english":"Continue test"},"options":{"title_type":"movie"}}]}"""
                        else -> error("Unexpected request: $action")
                    }
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":$body}""".toResponseBody()).build()
        }.build()
        try {
            withContext(Dispatchers.Main) {
                clientField.set(Api, client)
                Api.token = if (signedIn) "performance-test" else null
                Intro.shown = true
                // Home kept from an earlier run would be up before the blocked extras are; this checks the fetch.
                targetContext.filesDir.resolve("home").deleteRecursively()
            }
            activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_GUEST, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withTimeout(5_000) { menuStarted.await() }
            val started = SystemClock.elapsedRealtime()
            withTimeout(5_000) {
                while (!withContext(Dispatchers.Main) {
                    val home = activity.supportFragmentManager.findFragmentById(R.id.browse_host) as? HomeFragment
                    home?.adapter?.size() == (if (signedIn) 2 else 1) && home.view?.findViewById<View>(androidx.leanback.R.id.browse_container_dock)?.alpha == 1f
                }) delay(20)
            }
            check(releaseMenu.count == 1L) { "Menu completed before the catalogue was visible" }
            sendStatus(0, Bundle().apply { putString("stream", "Home visible, signedIn=$signedIn, extras blocked: ${SystemClock.elapsedRealtime() - started} ms\n") })
            releaseMenu.countDown()
            withTimeout(5_000) {
                while (!withContext(Dispatchers.Main) {
                    val home = activity.supportFragmentManager.findFragmentById(R.id.browse_host) as? HomeFragment
                    home?.adapter?.size() == (if (signedIn) 4 else 2)
                }) delay(20)
            }
            withContext(Dispatchers.Main) {
                val home = activity.supportFragmentManager.findFragmentById(R.id.browse_host) as HomeFragment
                val ids = (0 until home.adapter.size()).map { (home.adapter[it] as ListRow).id }
                check(ids == ids.sorted()) { "Late rows changed the catalogue order" }
                if (signedIn) {
                    val isolated = object : ContextWrapper(targetContext) {
                        override fun getApplicationContext(): Context = this
                        override fun getFilesDir() = baseContext.cacheDir.resolve("session-test")
                        override fun getSharedPreferences(name: String, mode: Int) = baseContext.getSharedPreferences("session-test-$name", mode)
                        override fun getContentResolver(): ContentResolver = throw UnsupportedOperationException("No launcher provider in this fixture")
                    }
                    withTimeout(5_000) {
                        while (Api.accountId != "42") delay(10)
                        Library.ensureLoaded()
                        Library.setMembership("watchlist", 1, true)
                        check(Library.has("watchlist", 1)) { "Add removed an already saved title" }
                    }
                    val testKey = "performance-fixture"
                    check(Settings.saveKey(testKey, "dummy-value"))
                    val prefs = targetContext.getSharedPreferences("player", Context.MODE_PRIVATE)
                    check(prefs.all.values.none { it == "dummy-value" })
                    prefs.edit().putString("key_legacy-fixture", "legacy-value").apply()
                    Settings.migrateKeys()
                    check(!prefs.contains("key_legacy-fixture"))
                    check(Settings.savedKey("legacy-fixture") == "legacy-value")
                    check(Settings.saveKey("legacy-fixture", ""))
                    Settings.forgetDecrypted()
                    check(Settings.savedKey(testKey) == "dummy-value")
                    Api.keepStream(1, false, org.json.JSONObject("""{"hls":[{}]}"""))
                    Recents.add(isolated, "previous account")
                    forgetSession(isolated)
                    check(Settings.savedKey(testKey).isEmpty())
                    Api.token = "another-test-account"
                    Api.user = org.json.JSONObject("""{"user_id":43}""")
                    check(Settings.savedKey(testKey).isEmpty())
                    check(Api.takeStream(1, false) == null)
                    check(!Library.ready)
                    val previousPage = Api.beginStream(1, false)
                    Api.token = "performance-test"
                    Api.finishStream(previousPage, org.json.JSONObject("""{"hls":[{}]}"""))
                    check(Api.takeStream(1, false) == null)
                    Api.user = org.json.JSONObject("""{"user_id":42}""")
                    check(Settings.savedKey(testKey) == "dummy-value")
                    check(Settings.saveKey(testKey, ""))
                    check(Recents.read(isolated).isEmpty()) { "The next account inherited a search" }
                }
            }
        } finally {
            releaseMenu.countDown()
            withContext(Dispatchers.Main) {
                activity?.finish()
                Api.token = originalToken
                Api.user = originalUser
                Intro.shown = originalIntro
                clientField.set(Api, originalClient)
                targetContext.filesDir.resolve("home").deleteRecursively()
            }
            client.dispatcher.cancelAll()
        }
    }

    /**
     * A Keystore key that stops working must not refuse every sign-in from then on. The whole app
     * seals with this one, so what it holds for real (the session, the viewer's service keys) is read
     * first and sealed again after, or the suites that follow would find the emulator signed out.
     */
    private fun brokenKeyIsReplaced() {
        val alias = "tv30.credentials.v1"
        val kept = listOf("api", "player").flatMap { file ->
            val prefs = targetContext.getSharedPreferences(file, Context.MODE_PRIVATE)
            val store = SecretStore(prefs)
            prefs.all.keys.filter { it.startsWith("sealed.") }.map { it.removePrefix("sealed.") }
                .mapNotNull { name -> store.read(name)?.let { Triple(store, name, it) } }
        }
        val prefs = targetContext.getSharedPreferences("secret-store-test", Context.MODE_PRIVATE)
        prefs.edit().clear().putString("old", "old-value").apply()
        try {
            // Takes the alias with a key that can neither encrypt nor do GCM.
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_CBC)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_PKCS7)
                    .build())
                generateKey()
            }
            val store = SecretStore(prefs)
            store.migrate("old")
            // Also the proof that the key is broken: a working one would have sealed it.
            check(prefs.getString("old", null) == "old-value" && !prefs.contains("sealed.old")) { "The move at app start replaced the key, or the key still works" }
            check(store.save("new", "new-value")) { "A broken key refused a save" }
            check(SecretStore(prefs).read("new") == "new-value") { "A value saved with the new key did not read back" }
            store.migrate("old")
            check(!prefs.contains("old") && SecretStore(prefs).read("old") == "old-value") { "The old value was not moved once the key worked" }
        } finally {
            prefs.edit().clear().apply()
            // Gone whether or not the save above replaced it, so that a failed check leaves a working key too.
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            val restored = kept.map { (store, name, value) -> store.save(name, value) }
            check(restored.all { it }) { "The saved session and keys were not sealed again" }
        }
    }
}

/** Silent playback has no video frames for SeekPreview or next-episode preloading. */
internal fun silentPlayerClient() = OkHttpClient.Builder().addInterceptor { chain ->
    val request = chain.request()
    if (request.url.host == "fixture.invalid" && request.url.encodedPath == "/silent.m3u8") {
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(404).message("No video")
            .body("".toResponseBody()).build()
    } else chain.proceed(request)
}

internal fun Instrumentation.capture(name: String) {
    val screenshot = checkNotNull(uiAutomation.takeScreenshot())
    File(targetContext.filesDir, "$name.png").outputStream().use {
        screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
    }
    screenshot.recycle()
}
