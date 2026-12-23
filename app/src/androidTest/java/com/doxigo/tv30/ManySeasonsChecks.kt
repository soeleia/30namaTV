package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.leanback.app.RowsSupportFragment
import androidx.leanback.widget.ListRow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Run the existing instrumentation runner with -e check manyseasons. A ten-season series, walked with
 * the remote in Persian and English: its seasons are chips, the newest first and all ten in view, over
 * one row of tiles. Nothing begun, the newest season shows; with season 4's episode 7 left part-way
 * Down lands on it, Up on its season's chip, and from there any season is a few presses away, its
 * first episode one Down more and the cast one Down after that. A look at other seasons keeps the
 * place in the one left, and the page keeps it too on coming back. A held key passes over the
 * seasons between. Then a long season among short ones (its stretches of fifty on a second line),
 * one long season alone, and a single short one, which keeps its plain title and no chips.
 */
object ManySeasonsChecks {
    fun run(instrumentation: Instrumentation) = with(instrumentation) {
        val result = Bundle()
        var code = Activity.RESULT_OK
        var activity: DetailsActivity? = null
        val originalClient = Api.http
        val originalToken = Api.token
        val originalUser = Api.user
        val originalLanguage = Api.language
        val originalLocale = Locale.getDefault()
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val art = File(targetContext.cacheDir, "manyseasons-cover.jpg").also(::scene)
        val run = System.currentTimeMillis() // fresh ids, so nothing a run before left in the history counts
        // Season number to how many episodes, in the order 30nama sends them: the first season first.
        fun files(seasons: Map<Int, Int>) = seasons.flatMap { (season, count) ->
            (1..count).map { """{"info":{"file_id":"$run-s${season}e$it","season":$season,"episode_number":$it},"file":{},"options":{"end":"00:22:00"}}""" }
        }.joinToString(",")
        fun title(id: Int, name: String, local: String, seasons: Int) = """{"id":$id,"title":{"english":"$name","local":"$local"},"options":{"title_type":"series","free_stream":true},
            "info":{"year":"1994","seasons":$seasons},"score":{"imdb":{"score":8.9}},"genre":[{"name":"کمدی"},{"name":"عاشقانه"}],"image":{"cover":{"jpg":"${art.absolutePath}"}},
            "plot":{"english":"Six friends in their twenties and thirties share coffee, rent and bad decisions in Manhattan.","local":"شش دوست در نیویورک، قهوه و اجاره‌خانه و تصمیم‌های اشتباهشان را با هم قسمت می‌کنند."},
            "cast":[{"name":"Jennifer Aniston","as":"Rachel"},{"name":"Courteney Cox","as":"Monica"},{"name":"Lisa Kudrow","as":"Phoebe"}]}"""
        val friends = title(51, "Ten Seasons", "ده فصل", 10)
        val tens = linkedMapOf(1 to 24, 2 to 24, 3 to 25, 4 to 24, 5 to 24, 6 to 25, 7 to 24, 8 to 24, 9 to 24, 10 to 18)
        var page = friends
        var hls = files(tens)
        var saved = "null"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if ("/action/" !in request.url.encodedPath) null else when (request.url.pathSegments.last()) {
                "single" -> """{"success":true,"result":$page}"""
                "stream" -> """{"success":true,"result":{"continue_watching":$saved,"hls":[$hls]}}"""
                else -> """{"success":true,"result":{}}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (body == null) 404 else 200).message("-").body((body ?: "").toResponseBody()).build()
        }.build()

        fun open(language: String): DetailsActivity {
            runOnMainSync {
                clientField.set(Api, client)
                Api.language = language
                Api.token = null
                Api.user = null
            }
            val opened = startActivitySync(DetailsActivity.intent(targetContext, JSONObject(page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DetailsActivity
            activity = opened
            await("The tiles did not land ($language)") { tiles(opened).any { it.width > 0 } && (field(opened, "watch") as Button).isFocused }
            SystemClock.sleep(800) // the page settles: actions, scrims, art
            return opened
        }

        fun DetailsActivity.close() {
            runOnMainSync { finish() }
            await("Details did not close") { isDestroyed }
            activity = null
        }

        fun press(key: Int, times: Int = 1) = repeat(times) {
            sendKeyDownUpSync(key)
            SystemClock.sleep(260) // a press at a time, not a held key (Motion.fast)
        }

        /** The remote is on [episode] of the season whose chip is lit. */
        fun DetailsActivity.on(season: Int?, episode: Int) =
            tiles(this).firstOrNull { it.isFocused }?.let(::number) == episode && (season == null || lit(this) == getString(R.string.season_n, season))

        try {
            setInTouchMode(false) // a remote's window, as on a TV
            for (language in listOf("fa", "en")) {
                // Toward older seasons: the way the interface reads.
                val on = if (language == "fa") KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                val back = if (language == "fa") KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                page = friends
                hls = files(tens)

                // ---- Nothing begun: the newest season first, and shown. ----
                saved = "null"
                var details = open(language)
                fun season(n: Int) = details.getString(R.string.season_n, n)
                looking {
                    val names = chips(details).map { it.contentDescription.toString() }
                    check(names == (10 downTo 1).map(::season)) { "The seasons are not newest first ($language): $names" }
                    check(lit(details) == season(10)) { "A series not begun does not open on its newest season ($language): ${lit(details)}" }
                    check(chips(details).all { it.getGlobalVisibleRect(android.graphics.Rect()) && it.isShown && onScreen(it) }) { "Not all ten seasons are in view ($language)" }
                }
                capture("manyseasons-new-$language")
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not land on the newest season's first episode ($language)") { details.on(10, 1) }
                details.close()

                // ---- Season 4's episode 7 left part-way: Play and Down lead there. ----
                saved = """{"file_id":"$run-s4e7","time":600,"progress":45}"""
                details = open(language)
                looking {
                    val play = (field(details, "watch") as Button).text.toString()
                    check(play == details.getString(R.string.resume) + "  " + details.getString(R.string.season_episode, 4, 7)) { "Play does not resume season 4: $play" }
                }
                capture("manyseasons-rest-$language")
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not land on the episode Play resumes ($language): ${lit(details)}") { details.on(4, 7) }
                SystemClock.sleep(600)
                capture("manyseasons-resume-$language")

                // ---- Up to its chip, three on to season 1, and down into it. ----
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up from the tiles did not reach season 4's chip ($language)") { details.currentFocus?.contentDescription == season(4) }
                SystemClock.sleep(300)
                capture("manyseasons-chips-$language")
                press(on, 3)
                await("Three presses did not reach season 1 ($language)") { details.currentFocus?.contentDescription == season(1) && lit(details) == season(1) }
                press(on) // the last one: the remote stays
                await("The remote left the seasons past the last ($language)") { details.currentFocus?.contentDescription == season(1) }
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not go into season 1 ($language)") { details.on(1, 1) }
                SystemClock.sleep(400)
                capture("manyseasons-first-$language")

                // ---- The cast is one press below any season, and Up from it comes back to the tile. ----
                press(on, 2)
                SystemClock.sleep(600) // Leanback drops Down while a row still scrolls sideways, in every row of the app
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("The cast is not one press below the episodes ($language)") { rows(details).selectedPosition == 1 && tiles(details).none { it.isFocused } }
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up from the cast did not come back to episode 3 ($language)") { details.on(1, 3) }

                // ---- A look at season 4 finds its place as it was, and so does coming back. ----
                press(KeyEvent.KEYCODE_DPAD_UP)
                press(back, 3)
                press(KeyEvent.KEYCODE_DPAD_CENTER) // OK goes in as Down does
                await("Season 4 lost its place ($language)") { details.on(4, 7) }
                press(KeyEvent.KEYCODE_DPAD_UP)
                press(on, 3)
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Season 1 lost its place ($language)") { details.on(1, 3) }
                saved = """{"file_id":"$run-s4e8","time":60,"progress":4}"""
                runOnMainSync { callActivityOnRestart(details) }
                await("Play did not follow the point on coming back ($language)") {
                    (field(details, "watch") as Button).text.endsWith(details.getString(R.string.season_episode, 4, 8))
                }
                looking { check(details.on(1, 3)) { "Coming back moved the remote off season 1's episode 3 ($language): ${lit(details)}" } }

                // ---- Up through the chips to Play, whose episode Down then leads to again. ----
                press(KeyEvent.KEYCODE_DPAD_UP, 2)
                await("Up from the seasons did not reach Play ($language)") { (field(details, "watch") as Button).isFocused }
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not lead to the episode Play moved on to ($language)") { details.on(4, 8) }

                // ---- Held across the seasons: only the one it stops on shows, and Down right after goes into it. ----
                press(KeyEvent.KEYCODE_DPAD_UP)
                repeat(6) { sendKeyDownUpSync(back) }
                sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                await("A held key did not end on season 10 ($language): ${lit(details)}") { details.on(10, 1) }
                details.close()

                // ---- One long season among short ones: its stretches on a line of their own. ----
                page = title(52, "Long Among Short", "بلند میان کوتاه", 3)
                hls = files(linkedMapOf(1 to 12, 2 to 170, 3 to 24))
                saved = """{"file_id":"$run-s2e120","time":600,"progress":45}"""
                details = open(language)
                capture("manyseasons-mixed-rest-$language")
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not land on episode 120 ($language)") { details.on(null, 120) }
                fun stretch(from: Int, to: Int) = details.getString(R.string.episode_range, "$from".localDigits(), "$to".localDigits())
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up did not reach the stretch it is in ($language)") { details.currentFocus?.contentDescription == stretch(101, 150) }
                press(on)
                await("The next stretch did not show ($language)") { details.currentFocus?.contentDescription == stretch(151, 170) && tiles(details).any { number(it) == 151 } }
                SystemClock.sleep(400)
                capture("manyseasons-mixed-$language")
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up from the stretches did not reach season 2 ($language)") { details.currentFocus?.contentDescription == season(2) }
                looking { check(tiles(details).any { number(it) == 151 }) { "Going up a line changed the stretch ($language)" } }
                press(on)
                await("Season 1 did not show ($language)") { tiles(details).any { number(it) == 1 } && chips(details).last().contentDescription == stretch(1, 12) }
                press(KeyEvent.KEYCODE_DPAD_DOWN, 2)
                await("Down did not go through the stretch into season 1 ($language)") { details.on(null, 1) }
                details.close()

                // ---- One long season alone. ----
                page = title(53, "One Long Season", "یک فصل بلند", 1)
                hls = files(linkedMapOf(1 to 1100))
                saved = """{"file_id":"$run-s1e873","time":600,"progress":45}"""
                details = open(language)
                capture("manyseasons-long-rest-$language")
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not land on episode 873 ($language)") { details.on(null, 873) }
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up did not reach its stretch, in view ($language)") {
                    details.currentFocus?.let { it.contentDescription == stretch(851, 900) && onScreen(it) } == true
                }
                looking {
                    val tight = chips(details).filter { (it as TextView).run { width - paint.measureText("$text") < 16 * resources.displayMetrics.density } }
                    check(tight.isEmpty()) { "The stretches run into each other ($language): ${tight.map { (it as TextView).text }}" }
                }
                SystemClock.sleep(400)
                capture("manyseasons-long-$language")
                details.close()

                // ---- One short season: the title alone, as before, and Up goes straight to Play. ----
                page = title(54, "One Season", "یک فصل", 1)
                hls = files(linkedMapOf(1 to 8))
                saved = "null"
                details = open(language)
                looking {
                    check(chips(details).isEmpty()) { "One season has chips ($language)" }
                    check((rows(details).adapter.get(0) as ListRow).headerItem.name == season(1)) { "One season lost its title ($language)" }
                }
                capture("manyseasons-single-rest-$language")
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("Down did not land on episode 1 ($language)") { details.on(null, 1) }
                SystemClock.sleep(400)
                capture("manyseasons-single-$language")
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("Up from one season did not reach Play ($language)") { (field(details, "watch") as Button).isFocused }
                details.close()
            }
            result.putString("stream", "PASS: ten seasons newest first and all in view, any reached from its chip, the cast one press below, places kept, a held key passing over seasons, long seasons' stretches, a lone season's plain title, in Persian and English\n")
        } catch (error: Throwable) {
            capture("manyseasons-failed")
            code = Activity.RESULT_CANCELED
            result.putString("stream", error.stackTraceToString())
        } finally {
            runOnMainSync { activity?.finish() }
            await("Details did not close") { activity?.isDestroyed != false }
            runOnMainSync {
                clientField.set(Api, originalClient)
                Api.token = originalToken
                Api.user = originalUser
                Api.language = originalLanguage
                Locale.setDefault(originalLocale)
            }
            client.dispatcher.cancelAll()
            art.delete()
        }
        finish(code, result)
    }

    private fun rows(page: DetailsActivity) = page.supportFragmentManager.findFragmentById(R.id.rows) as RowsSupportFragment

    private fun all(root: View?): List<View> =
        listOfNotNull(root) + ((root as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { all(group.getChildAt(it)) } }.orEmpty())

    /** The chips on show: the texts of the episodes' row the remote can reach. */
    private fun chips(page: DetailsActivity) = all(rows(page).view).filter { it is TextView && it !is Button && it.isFocusable && it.isShown }

    /** The season shown, by its lit chip. */
    private fun lit(page: DetailsActivity) = chips(page).firstOrNull { it.isSelected }?.contentDescription?.toString()

    private fun tiles(page: DetailsActivity) = all(rows(page).view).filter { it.javaClass.simpleName == "EpisodeView" && it.isShown && it.contentDescription != null }

    private fun number(tile: View) = tile.contentDescription.toString().substringBefore('،').substringBefore(',')
        .mapNotNull(Char::digitToIntOrNull).fold(0) { n, digit -> n * 10 + digit }

    private fun onScreen(view: View): Boolean {
        val seen = android.graphics.Rect()
        return view.getGlobalVisibleRect(seen) && seen.width() == view.width
    }

    /** A bright room, the hard case for words over art. */
    private fun scene(out: File) {
        val bitmap = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 1280f, 720f, 0xFFF6E7C8.toInt(), 0xFFE9A15B.toInt(), Shader.TileMode.CLAMP) })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 0 until 6) {
            paint.color = intArrayOf(0xFF7A3E9D.toInt(), 0xFF2D6A8E.toInt(), 0xFFB8452F.toInt(), 0xFF3F7D4F.toInt(), 0xFFD9A441.toInt(), 0xFF41424C.toInt())[i]
            canvas.drawCircle(190f + i * 180, 330f + (i % 2) * 40, 62f, paint)
            canvas.drawRoundRect(110f + i * 180, 410f + (i % 2) * 40, 270f + i * 180, 760f, 60f, 60f, paint)
        }
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
    }

    private fun field(instance: Any, name: String): Any? =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)

    /** [look] on the main thread, its failure thrown here: thrown there, it took the process and its message with it. */
    private fun Instrumentation.looking(look: () -> Unit) {
        var failed: Throwable? = null
        runOnMainSync { failed = runCatching(look).exceptionOrNull() }
        failed?.let { throw it }
    }

    private fun Instrumentation.await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 7_000
        do {
            var passed = false
            runOnMainSync { passed = condition() }
            if (passed) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error(message)
    }
}
