package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Make Persian subtitles with no network: the stream and its English subtitle from a fixture, and
 * the provider the player picks (a fixture Gemini key, or the developer's own built in ahead of it)
 * answered by a fake in that provider's shape. Fail after the first part, then reopen and resume.
 */
object TranslateChecks {
    private const val CUES = 250

    fun run(instrumentation: Instrumentation) = with(instrumentation) {
        val result = Bundle()
        var resultCode = Activity.RESULT_OK
        val originalClient = Api.http
        val originalUser = Api.user
        val originalLanguage = Api.language
        val originalLocale = Locale.getDefault()
        val originalTranslator = Translator.client
        val originalKey = Settings.savedKey(Translator.GEMINI.id)
        val originalModel = Settings.translatorModel
        val originalModels = Settings.translatorModels
        val prefs = targetContext.getSharedPreferences("player", android.content.Context.MODE_PRIVATE)
        val originalSubtitle = prefs.getString("subtitle", null)
        val originalSecond = prefs.getString("subtitle2", null)
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val fixture = SystemClock.elapsedRealtime()
        val english = (1..CUES).joinToString("") { "$it\n${time(it * 2_000L)} --> ${time(it * 2_000L + 1_500)}\nLine $it (fixture $fixture).\n\n" }
        val stream = """{"success":true,"result":{"info":{"title":{"english":"Night Shift 2024"}},"hls":[{"info":{"file_id":"translate"},"file":{"m3u8":"https://fixture.invalid/silent.m3u8","subtitle":{"en":"https://fixture.test/en.srt"}}}]}}"""
        val api = silentPlayerClient().addInterceptor { chain ->
            val body = if (chain.request().url.pathSegments.last() == "stream") stream else english
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        var failRemaining = CountDownLatch(1)
        val firstBatchCalls = AtomicInteger()
        val models = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val sent = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            val prompt = when (request.url.host) {
                "generativelanguage.googleapis.com" -> sent.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
                "api.anthropic.com" -> sent.getJSONArray("messages").getJSONObject(0).getString("content")
                else -> sent.getString("input")
            }
            val ids = Regex("(?m)^#(\\d+)$").findAll(prompt.substringAfter("Translate:").substringBefore("\nAfter:")).map { it.groupValues[1].toInt() }.toList()
            val refused = if (ids.first() == 1) {
                firstBatchCalls.incrementAndGet()
                false
            } else if (failRemaining.count != 0L) {
                check(failRemaining.await(20, TimeUnit.SECONDS))
                true
            } else false
            val line = if ("Spanish" in sent.toString()) "Línea" else "سطر"
            val text = JSONObject().put("text", ids.joinToString("\n") { "#$it\n$line $it?" })
            val (code, body) = if (refused) 401 to """{"error":{"message":"invalid key"}}""" else 200 to when (request.url.host) {
                "generativelanguage.googleapis.com" -> JSONObject().put("candidates", org.json.JSONArray().put(JSONObject().put("content", JSONObject().put("parts", org.json.JSONArray().put(text)))))
                "api.anthropic.com" -> JSONObject().put("stop_reason", "end_turn").put("content", org.json.JSONArray().put(text.put("type", "text")))
                else -> JSONObject().put("output", org.json.JSONArray().put(JSONObject().put("type", "message").put("content", org.json.JSONArray().put(text.put("type", "output_text")))))
            }.toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val made = File(targetContext.filesDir, "translations")
        lateinit var provider: Translator.Provider
        fun forget() = made.listFiles().orEmpty().filter { it.name.startsWith("${provider.id}-") }.forEach(File::delete)
        try {
            setInTouchMode(false)
            for (language in listOf("fa", "en")) {
                failRemaining = CountDownLatch(1)
                firstBatchCalls.set(0)
                runOnMainSync {
                    clientField.set(Api, api)
                    Translator.client = models
                    Settings.saveKey(Translator.GEMINI.id, "fixture-key")
                    // In English, one only Gemini's own list knows: its price is not known, and the player says so.
                    Settings.translatorModels = """[{"provider":"Gemini","id":"gemini-xenon","name":"Gemini Xenon"}]"""
                    Settings.translatorModel = if (language == "en") "gemini-xenon" else ""
                    provider = checkNotNull(Translator.model).provider
                    Api.user = null
                    Api.language = language
                    prefs.edit().putString("subtitle", "fa").putString("subtitle2", "es").apply()
                }
                forget()
                var fragment = open(language)
                val label = fragment.getString(R.string.subtitle_translate, Locale.forLanguageTag("fa").getDisplayLanguage(Locale.getDefault()))
                runOnMainSync { invoke(fragment, "openPanel", field(fragment, "subtitlesPage")) }
                await("Make Persian subtitles was not offered") { row(fragment, label) != null }
                settle()
                capture("translate-offer-$language")
                runOnMainSync { checkNotNull(row(fragment, label)).performClick() }
                val start = fragment.getString(R.string.translation_confirm)
                await("Translation has no confirmation") { row(fragment, start) != null }
                check(firstBatchCalls.get() == 0) { "A request was made before confirmation" }
                if (language == "en") check(text(fragment).contains(fragment.getString(R.string.translation_confirm_unknown, "Gemini Xenon", provider.id))) { "An unknown price was not admitted" }
                settle()
                capture("translate-confirm-$language")
                runOnMainSync { checkNotNull(row(fragment, start)).performClick() }
                val forty = if (language == "fa") "۴۰٪" else "40%"
                val watch = fragment.getString(R.string.subtitle_translate_watch)
                await("The page did not count up") { text(fragment).contains(forty) && row(fragment, watch)?.hasFocus() == true }
                settle()
                capture("translate-progress-$language")
                if (language == "en") {
                    val stop = fragment.getString(R.string.translation_stop)
                    runOnMainSync { checkNotNull(row(fragment, stop)).performClick() }
                    await("Cancellation did not return to subtitles") { row(fragment, label) != null }
                    failRemaining.countDown()
                } else {
                    failRemaining.countDown()
                    val rejected = fragment.getString(R.string.subtitle_translate_key, provider.id)
                    await("A refused key did not say so") { text(fragment).contains(rejected) && row(fragment, fragment.getString(R.string.subtitle_translate_again)) != null }
                    settle()
                    capture("translate-refused-$language")
                }
                runOnMainSync { activity?.finish() }
                await("Player did not close") { activity?.isDestroyed != false }

                fragment = open(language)
                runOnMainSync { invoke(fragment, "openPanel", field(fragment, "subtitlesPage")) }
                await("Make Persian subtitles was not offered after restart") { row(fragment, label) != null }
                runOnMainSync { checkNotNull(row(fragment, label)).performClick() }
                await("Translation has no confirmation") { row(fragment, start) != null }
                check(firstBatchCalls.get() == 1) { "The saved first batch was lost" }
                runOnMainSync { checkNotNull(row(fragment, start)).performClick() }
                val found = fragment.getString(R.string.subtitle_found, Locale.forLanguageTag("fa").getDisplayLanguage(Locale.getDefault()), provider.id)
                await("The Persian was not added and checked") { row(fragment, found)?.isSelected == true && row(fragment, label) == null }
                settle()
                capture("translate-done-$language")
                runOnMainSync {
                    val srt = made.listFiles().orEmpty().single { it.name.startsWith("${provider.id}-") && it.extension == "srt" }.readText()
                    check(srt.startsWith("1\n00:00:02,000 --> 00:00:03,500\nسطر 1؟\n\n")) { "Made SubRip: ${srt.take(80)}" }
                    check("\n$CUES\n${time(CUES * 2_000L)} --> ${time(CUES * 2_000L + 1_500)}\nسطر $CUES؟\n" in srt) { "The last part is missing" }
                    activity?.finish()
                }
                await("Player did not close") { activity?.isDestroyed != false }

                check(firstBatchCalls.get() == 1) { "The completed batch was sent again after reopening playback" }

                // The second line's, from its own page: in its language, under the Persian and not in its place.
                fragment = open(language)
                val spanish = Locale.forLanguageTag("es").getDisplayLanguage(Locale.getDefault())
                val make = fragment.getString(R.string.subtitle_translate, spanish)
                runOnMainSync { invoke(fragment, "openPanel", field(fragment, "secondPage")) }
                await("Make Spanish subtitles was not offered") { row(fragment, make) != null }
                settle()
                capture("translate-second-offer-$language")
                runOnMainSync { checkNotNull(row(fragment, make)).performClick() }
                await("The second's translation has no confirmation") { row(fragment, start) != null }
                runOnMainSync { checkNotNull(row(fragment, start)).performClick() }
                val below = fragment.getString(R.string.subtitle_found, spanish, provider.id)
                await("The Spanish was not added to the second line and checked") { row(fragment, below)?.isSelected == true && row(fragment, make) == null }
                settle()
                capture("translate-second-done-$language")
                runOnMainSync {
                    val all = made.listFiles().orEmpty().filter { it.name.startsWith("${provider.id}-") && it.extension == "srt" }.map { it.readText() }
                    check(all.size == 2 && all.count { "\nLínea $CUES?\n" in it } == 1) { "Made ${all.map { it.take(80) }}" }
                    activity?.finish()
                }
                await("Player did not close") { activity?.isDestroyed != false }
            }
            result.putString("stream", "PASS: confirmation, cancellation, progress and refused-key feedback, completed batch reused after reopening playback, Persian SubRip selected, Spanish made for the second line\n")
        } catch (error: Throwable) {
            var page = ""
            runOnMainSync {
                val fragment = activity?.supportFragmentManager?.findFragmentById(android.R.id.content) as? PlayerFragment
                if (fragment != null) page = "Panel: ${text(fragment)}; focus: ${fragment.view?.findFocus()?.contentDescription}"
            }
            result.putString("stream", "$page\n${error.stackTraceToString()}")
            resultCode = Activity.RESULT_CANCELED
        } finally {
            failRemaining.countDown()
            runOnMainSync { activity?.finish() }
            await("Player did not close") { activity?.isDestroyed != false }
            runCatching { forget() }
            runOnMainSync {
                prefs.edit().putString("subtitle", originalSubtitle).putString("subtitle2", originalSecond).apply()
                Settings.saveKey(Translator.GEMINI.id, originalKey)
                Settings.translatorModel = originalModel
                Settings.translatorModels = originalModels
                Translator.client = originalTranslator
                Api.user = originalUser
                Api.language = originalLanguage
                Locale.setDefault(originalLocale)
                clientField.set(Api, originalClient)
            }
            api.dispatcher.cancelAll()
            models.dispatcher.cancelAll()
        }
        finish(resultCode, result)
    }

    /** The player on the fixture, its controls up. */
    private fun Instrumentation.open(language: String): PlayerFragment {
        val host = startActivitySync(PlayerActivity.intent(targetContext, 1, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PlayerActivity
        activity = host
        var fragment: PlayerFragment? = null
        await("Player did not load ($language)") {
            fragment = host.supportFragmentManager.findFragmentById(android.R.id.content) as? PlayerFragment
            (fragment?.view as? ViewGroup)?.findViewById<View>(androidx.leanback.R.id.transport_row)?.height?.let { it > 0 } == true
        }
        return checkNotNull(fragment)
    }

    /** The player open now; null once it is gone. */
    private var activity: PlayerActivity? = null
        get() = field?.takeIf { !it.isDestroyed }

    /** The panel's row labelled [label]: the clickable parent of that text. */
    internal fun row(fragment: PlayerFragment, label: String) = row(fragment.view, label)

    internal fun row(root: View?, label: String): View? {
        var view: View? = texts(root).firstOrNull { it.isShown && it.text.toString() == label } ?: return null
        while (view != null && !view.isClickable) view = view.parent as? View
        return view
    }

    /** All the panel says now, the page's note included. */
    private fun text(fragment: PlayerFragment) = texts(fragment.view).filter { it.isShown }.joinToString("\n") { it.text }

    private fun texts(view: View?): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    /** The panel slides and cross-fades its pages: a screenshot waits for it to come to rest. */
    internal fun Instrumentation.settle() {
        waitForIdleSync()
        SystemClock.sleep(800)
    }

    private fun time(ms: Long) = String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    private fun field(instance: Any, name: String): Any? =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)

    internal fun invoke(instance: Any, name: String, vararg args: Any?) =
        instance.javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(instance, *args)

    private fun Instrumentation.await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        do {
            var passed = false
            runOnMainSync { passed = condition() }
            if (passed) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        error(message)
    }
}
