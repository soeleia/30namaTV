package com.doxigo.tv30

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in measurements on a disposable emulator. See docs/performance.md for the workloads. */
internal object TimingChecks {
    fun run(test: Instrumentation, home: Boolean) = with(test) {
        val language = Api.language
        val locale = Locale.getDefault()
        val report = StringBuilder()
        var code = Activity.RESULT_OK
        try {
            check(!Api.loggedIn) { "Run on a disposable guest emulator" }
            @Suppress("DEPRECATION")
            setInTouchMode(false)
            Api.language = "fa"
            val fixture = JSONObject(context.assets.open("logos/home-fa.json").bufferedReader().use { it.readText() })
            val posts = listOf("hero_header", "suggested").flatMap { fixture.getJSONObject(it).getJSONArray("posts").objects() }
            val titles = List(96) { JSONObject(posts[it % posts.size].toString()).put("id", it + 1) }
            if (home) {
                check(Build.VERSION.SDK_INT >= 24) { "FrameMetrics needs API 24" }
                timeHome(titles, report)
            } else {
                Locale.setDefault(Locale.forLanguageTag("fa"))
                timePosters(titles, report)
                timeEpisodes(report)
            }
        } catch (error: Throwable) {
            code = Activity.RESULT_CANCELED
            report.append(error.stackTraceToString())
        } finally {
            Api.language = language
            Locale.setDefault(locale)
        }
        val status = if (code == Activity.RESULT_OK) "PASS" else "FAIL"
        finish(code, Bundle().apply { putString("stream", "$status: $report") })
    }

    private fun Instrumentation.timePosters(titles: List<JSONObject>, report: StringBuilder) {
        val config = Configuration(targetContext.resources.configuration).apply { setLocale(Locale.getDefault()) }
        val app = targetContext.createConfigurationContext(config)
        fun bytes() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
        repeat(11) { round ->
            val before = bytes()
            val start = System.nanoTime()
            val cards = titles.map { title -> title.toCard(app) { app.openDetails(title) } }
            for (i in 0 until 7) check(!cards[i].facts.isNullOrBlank())
            check(!cards[0].subtitle.isNullOrBlank() && !cards[0].plot.isNullOrBlank())
            val visible = (System.nanoTime() - start) / 1000
            val allocated = before?.let { bytes()?.minus(it) }
            for (card in cards) check(!card.facts.isNullOrBlank() && !card.subtitle.isNullOrBlank())
            val all = (System.nanoTime() - start) / 1000
            if (round >= 4) report.appendLine("cards_us visible=$visible bytes=$allocated all=$all")
        }
    }

    private fun Instrumentation.timeEpisodes(report: StringBuilder) {
        val files = JSONArray()
        for (n in 1..1100) files.put(JSONObject("""{"info":{"file_id":"bench-$n","season":1,"episode_number":$n,
            "episode_name":"Episode $n"},"file":{"m3u8":"https://fixture.invalid/silent.m3u8"},"options":{"end":"00:23:00"}}"""))
        val wasPrivate = Settings.privateViewing
        var player: PlayerActivity? = null
        try {
            runOnMainSync {
                Settings.privateViewing = true
                Api.keepStream(81420, true, JSONObject().put("hls", files))
            }
            val intent = PlayerActivity.intent(targetContext, 81420, true, "bench-1003").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            player = startActivitySync(intent) as PlayerActivity
            val host = player
            val fragment = host.supportFragmentManager.findFragmentById(android.R.id.content) as PlayerFragment
            val open = fragment.javaClass.getDeclaredMethod("openEpisodes").apply { isAccessible = true }
            val expected = host.getString(R.string.episode_numbered, "1003".localDigits())
            SystemClock.sleep(1000)
            repeat(11) { round ->
                var start = 0L
                var opened = 0L
                runOnMainSync {
                    start = System.nanoTime()
                    open.invoke(fragment)
                    opened = System.nanoTime()
                }
                var focused = false
                while (!focused && System.nanoTime() - start < 3_000_000_000L) {
                    runOnMainSync { focused = host.currentFocus?.contentDescription?.startsWith(expected) == true }
                    if (!focused) SystemClock.sleep(2)
                }
                check(focused) { "No focus on $expected" }
                val focus = (System.nanoTime() - start) / 1000
                if (round >= 4) report.appendLine("episodes_us open=${(opened - start) / 1000} focus=$focus")
                sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                SystemClock.sleep(320)
            }
        } finally {
            runOnMainSync { player?.finish() }
            waitForIdleSync()
            Settings.privateViewing = wasPrivate
        }
    }

    @RequiresApi(24)
    private fun Instrumentation.timeHome(titles: List<JSONObject>, report: StringBuilder) {
        val home = JSONObject()
        titles.forEach { it.remove("image") }
        listOf("suggested", "movies", "series", "anime").forEachIndexed { i, key ->
            home.put(key, JSONObject().put("posts", JSONArray(titles.subList(i * 24, (i + 1) * 24))))
        }
        val dir = targetContext.filesDir.resolve("home")
        val saved = listOf(HomeCache.HOME, HomeCache.MENU).map { dir.resolve("$it.json") }
            .associateWith { it.takeIf { it.exists() }?.readBytes() }
        val oldIntro = Intro.shown
        val oldClient = Api.http
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val hold = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.pathSegments.last() != "test") hold.await(120, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":{}}""".toResponseBody()).build()
        }.build()
        val app = targetContext.applicationContext as Application
        val draws = FirstPosterDraw()
        try {
            dir.resolve("${HomeCache.MENU}.json").delete()
            HomeCache.write(dir, checkNotNull(HomeCache.key(false, null, "fa")), HomeCache.HOME, home.toString())
            app.registerActivityLifecycleCallbacks(draws)
            runOnMainSync {
                Intro.shown = true
                clientField.set(Api, client)
            }
            repeat(9) { round ->
                val intent = Intent(targetContext, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_GUEST, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val start = System.nanoTime()
                val activity = startActivitySync(intent) as MainActivity
                try {
                    var focused = 0L
                    val deadline = SystemClock.elapsedRealtime() + 4000
                    while (focused == 0L && SystemClock.elapsedRealtime() < deadline) {
                        runOnMainSync {
                            val fragment = activity.supportFragmentManager.findFragmentById(R.id.browse_host) as? HomeFragment
                            if (fragment?.adapter?.size() == 4) focused = draws.times[activity] ?: 0L
                        }
                        if (focused == 0L) SystemClock.sleep(2)
                    }
                    check(focused >= start && focused != 0L) { "No focused poster on cached Home" }
                    SystemClock.sleep(550)
                    val frames = navigation(activity)
                    if (round > 0) report.appendLine("round=$round focus_us=${(focused - start) / 1000} $frames")
                } finally {
                    runOnMainSync { activity.finish() }
                    waitForIdleSync()
                    SystemClock.sleep(300)
                }
            }
        } finally {
            app.unregisterActivityLifecycleCallbacks(draws)
            hold.countDown()
            client.dispatcher.cancelAll()
            runOnMainSync {
                Intro.shown = oldIntro
                clientField.set(Api, oldClient)
            }
            for ((file, bytes) in saved) {
                if (bytes == null) file.delete() else file.writeBytes(bytes)
            }
        }
    }

    // startActivitySync can return after the first draw. Record it inside each activity.
    private class FirstPosterDraw : Application.ActivityLifecycleCallbacks {
        val times = mutableMapOf<Activity, Long>()

        override fun onActivityResumed(activity: Activity) {
            if (activity !is MainActivity) return
            activity.window.decorView.viewTreeObserver.addOnDrawListener {
                if (activity !in times && !activity.isFinishing &&
                    activity.currentFocus?.findViewById<View>(androidx.leanback.R.id.main_image) != null &&
                    activity.findViewById<View>(androidx.leanback.R.id.browse_container_dock)?.alpha?.let { it > 0f } == true
                ) times[activity] = System.nanoTime()
            }
        }

        override fun onActivityDestroyed(activity: Activity) { times.remove(activity) }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    }

    @RequiresApi(24)
    private fun Instrumentation.navigation(activity: MainActivity): String {
        val frames = mutableListOf<Long>()
        lateinit var sample: List<Long>
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1000)
        }
        runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper())) }
        try {
            repeat(16) {
                sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
                SystemClock.sleep(110)
            }
            SystemClock.sleep(450)
        } finally {
            runOnMainSync {
                activity.window.removeOnFrameMetricsAvailableListener(listener)
                sample = frames.toList()
            }
        }
        check(sample.isNotEmpty()) { "No navigation frames" }
        val sorted = sample.sorted()
        return "frames=${sorted.size} p50=${sorted[sorted.size / 2]} p95=${sorted[sorted.size * 95 / 100]}"
    }
}
