package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.FrameLayout
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.SubtitleParser
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.Locale
import kotlin.math.abs

object SubtitleChecks {
    fun run(instrumentation: Instrumentation) = with(instrumentation) {
        val result = Bundle()
        var resultCode = Activity.RESULT_OK
        var activity: PlayerActivity? = null
        val originalClient = Api.http
        val originalUser = Api.user
        val originalLanguage = Api.language
        val originalLocale = Locale.getDefault()
        val prefs = targetContext.getSharedPreferences("player", android.content.Context.MODE_PRIVATE)
        val originalSubtitle = prefs.getString("subtitle", null)
        val originalSecondSubtitle = prefs.getString("subtitle2", null)
        val originalGap = prefs.getInt("sub_gap", 0)
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val client = silentPlayerClient().addInterceptor { chain ->
            check(chain.request().url.pathSegments.last() == "stream")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":{"info":{"title":{"english":"A title that must never push the subtitles sideways"}},"hls":[{"info":{"file_id":"test"},"file":{"m3u8":"https://fixture.invalid/silent.m3u8"}}]}}""".toResponseBody()).build()
        }.build()
        try {
            for (language in listOf("fa", "en")) {
                runOnMainSync {
                    clientField.set(Api, client)
                    Api.user = null
                    Api.language = language
                    prefs.edit().putString("subtitle", "fa").remove("subtitle2").remove("sub_gap").apply()
                }
                activity = startActivitySync(PlayerActivity.intent(targetContext, 1, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PlayerActivity
                val host = checkNotNull(activity)
                lateinit var fragment: PlayerFragment
                lateinit var cues: CueView
                await("Player subtitles did not load") {
                    val found = host.supportFragmentManager.findFragmentById(android.R.id.content) as? PlayerFragment
                    val root = found?.view as? ViewGroup
                    if (root?.findViewById<View>(androidx.leanback.R.id.transport_row)?.height?.let { it > 0 } != true) false else {
                        fragment = checkNotNull(found)
                        cues = field(fragment, "cues") as CueView
                        true
                    }
                }
                val text = "سلام دنیا!\nNASA در سال ۲۰۲۶ برگشت!\nنسخه \u20661080p 123\u2069 آماده است؟"
                val styled = SpannableString(text).apply { setSpan(StyleSpan(Typeface.BOLD), 0, 4, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                runOnMainSync {
                    show(fragment, listOf(styled))
                    fragment.hideControlsOverlay(false)
                }
                await("Resting subtitles did not stay centered") { !fragment.isControlsOverlayVisible && centered(fragment, cues) }
                capture("subtitles-rest-$language")
                runOnMainSync {
                    check(cues.text.toString() == text) { "Cue joining lost text or bidi controls" }
                    check(cues.textDirection == View.TEXT_DIRECTION_RTL) { "Persian subtitles inherited the UI language" }
                    for (line in 0 until cues.layout.lineCount) check(cues.layout.getParagraphDirection(line) == -1)
                    val exclamation = text.indexOf('!')
                    check(cues.layout.getPrimaryHorizontal(exclamation) < cues.layout.getPrimaryHorizontal(0)) { "Trailing Persian punctuation moved to the sentence's start" }
                    check((cues.layoutParams as FrameLayout.LayoutParams).bottomMargin > 0)
                }
                // Both kinds of Persian file in circulation, through the parsers ExoPlayer is given.
                for ((kind, file, shown) in listOf(Triple("ltr", LTR_TYPED, LTR_SHOWN), Triple("rtl", RTL_TYPED, RTL_SHOWN))) {
                    val parsed = parse(file)
                    check(parsed.map { it.joinToString("\n") { cue -> cue.text.toString() } } == shown) { "A $kind-typed file came out as $parsed" }
                    runOnMainSync { show(fragment, parsed.last().mapNotNull { it.text }) }
                    SystemClock.sleep(300) // on screen, for the screenshot: both kinds must look alike
                    runOnMainSync { check(closesAtEnd(cues)) { "A $kind-typed file's closing marks left the end of their lines" } }
                    capture("subtitles-$kind-typed-$language")
                }
                runOnMainSync {
                    show(fragment, listOf(styled))
                    fragment.showControlsOverlay(false)
                }
                await("Controls pushed subtitles sideways") {
                    fragment.isControlsOverlayVisible && centered(fragment, cues) && aboveControls(fragment, cues)
                }
                capture("subtitles-controls-$language")
                runOnMainSync {
                    prefs.edit().putString("subtitle", "en").apply()
                    fragment.javaClass.getDeclaredMethod("applySubtitleStyle").apply { isAccessible = true }.invoke(fragment)
                    show(fragment, listOf("Hello, world!", "NASA 1080p, 2026."))
                }
                waitForIdleSync()
                runOnMainSync {
                    check(cues.text.toString() == "Hello, world!\nNASA 1080p, 2026.")
                    check(cues.textDirection == View.TEXT_DIRECTION_LTR)
                    for (line in 0 until cues.layout.lineCount) check(cues.layout.getParagraphDirection(line) == 1)
                    check(cues.layout.getPrimaryHorizontal(12) > cues.layout.getPrimaryHorizontal(0)) { "English punctuation changed direction" }
                    host.finish()
                }
                await("Player did not close") { host.isDestroyed }
                activity = null
                both(language, prefs, clientField)
                settings(language, prefs)
            }
            result.putString("stream", "PASS: centered resting/visible-controls subtitles, RTL/LTR punctuation, Latin names, numbers, bidi controls, stacked cues, two subtitles at once with Persian on top and a gap between them, Settings' Both with its preview and gap row, and LTR- and RTL-typed Persian files' letters and closing marks, Latin lines' included\n")
        } catch (error: Throwable) {
            result.putString("stream", error.stackTraceToString())
            resultCode = Activity.RESULT_CANCELED
        } finally {
            runOnMainSync { activity?.finish() }
            await("Player did not close") { activity?.isDestroyed != false }
            runOnMainSync {
                prefs.edit().putString("subtitle", originalSubtitle).putString("subtitle2", originalSecondSubtitle).putInt("sub_gap", originalGap).apply()
                Api.user = originalUser
                Api.language = originalLanguage
                Locale.setDefault(originalLocale)
                clientField.set(Api, originalClient)
            }
            client.dispatcher.cancelAll()
        }
        finish(resultCode, result)
    }

    /**
     * Both of a file's subtitles at once, each read and followed for real: Persian on top whichever is
     * first, over the controls as one; with the second off, or only one in the file, a single line.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun Instrumentation.both(language: String, prefs: android.content.SharedPreferences, clientField: java.lang.reflect.Field) {
        fun stream(subtitles: String) = """{"success":true,"result":{"info":{"title":{"english":"Two subtitles"}},"hls":[{"info":{"file_id":"two"},"file":{"m3u8":"https://fixture.invalid/silent.m3u8","subtitle":{$subtitles}}}]}}"""
        val en = "\"en\":\"https://fixture.invalid/en.srt\""
        val fa = "\"fa\":\"https://fixture.invalid/fa.srt\""
        PlayerActivity.testMediaSource = {
            androidx.media3.exoplayer.source.SilenceMediaSource.Factory().setDurationUs(300_000_000).createMediaSource()
        }
        try {
            for ((case, files) in listOf("both" to "$fa,$en", "english-only" to en)) {
                val client = silentPlayerClient().addInterceptor { chain ->
                    val path = chain.request().url.pathSegments.last()
                    val body = when (path) {
                        "en.srt" -> "1\n00:00:00,000 --> 00:04:00,000\nWhere did you go?\n"
                        "fa.srt" -> "1\n00:00:00,000 --> 00:04:00,000\nکجا رفتی؟\n"
                        else -> stream(files)
                    }
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
                }.build()
                runOnMainSync {
                    clientField.set(Api, client)
                    // The step this check moves Persian by is kept with the title: forget the last run's.
                    prefs.edit().putString("subtitle", "fa").putString("subtitle2", "en")
                        .remove("timing.${"$language $case".hashCode()}.fa").apply()
                }
                val host = startActivitySync(PlayerActivity.intent(targetContext, "$language $case".hashCode(), true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PlayerActivity
                lateinit var fragment: PlayerFragment
                lateinit var cues: CueView
                val english = "\u2066Where did you go?\u2069"
                await("$case: the second subtitle did not show") {
                    val found = host.supportFragmentManager.findFragmentById(android.R.id.content) as? PlayerFragment
                    val root = found?.view as? ViewGroup
                    if (root?.findViewById<View>(androidx.leanback.R.id.transport_row)?.height?.let { it > 0 } != true) false else {
                        fragment = checkNotNull(found)
                        cues = field(fragment, "cues") as CueView
                        cues.text.toString() == english
                    }
                }
                if (case == "both") {
                    // Moved a step, the first is drawn from its file too (the fixture gives ExoPlayer none).
                    runOnMainSync {
                        fragment.javaClass.getDeclaredMethod("nudge", Long::class.java, Boolean::class.java).apply { isAccessible = true }.invoke(fragment, -250L, false)
                    }
                    await("Persian did not sit over English") { cues.text.toString() == "\u2067کجا رفتی؟\u2069\n$english" }
                    runOnMainSync { fragment.hideControlsOverlay(false) }
                    await("Two subtitles did not rest centered") { !fragment.isControlsOverlayVisible && centered(fragment, cues) }
                    SystemClock.sleep(1500)
                    capture("subtitles-both-$language")
                    runOnMainSync { fragment.showControlsOverlay(false) }
                    await("Two subtitles did not rise over the controls") { centered(fragment, cues) && aboveControls(fragment, cues) }
                    SystemClock.sleep(1500)
                    capture("subtitles-both-controls-$language")
                    var lines = 0
                    runOnMainSync {
                        lines = cues.layout.lineCount
                        prefs.edit().putInt("sub_gap", 2).apply()
                        fragment.javaClass.getDeclaredMethod("drawCues").apply { isAccessible = true }.invoke(fragment)
                    }
                    await("The gap did not part the two subtitles") { cues.layout?.lineCount == lines + 1 && centered(fragment, cues) }
                    SystemClock.sleep(1500)
                    capture("subtitles-gap-$language")
                    runOnMainSync { prefs.edit().remove("sub_gap").apply() }
                    for ((page, name) in listOf("subtitlesPage" to "menu", "secondPage" to "second-menu")) {
                        runOnMainSync {
                            val open = fragment.javaClass.declaredMethods.first { it.name == "openPanel" }.apply { isAccessible = true }
                            open.invoke(fragment, field(fragment, page))
                        }
                        SystemClock.sleep(1500)
                        capture("subtitles-$name-$language")
                    }
                    runOnMainSync {
                        val apply = fragment.javaClass.declaredMethods.first { it.name == "applySecond" }.apply { isAccessible = true }
                        apply.invoke(fragment, null)
                        check(cues.text.toString() == "کجا رفتی؟") { "Turning the second off left ${cues.text}" }
                        check(!Settings.bothSubtitles) { "Settings still had both with the second off" }
                        val choices = fragment.javaClass.getDeclaredMethod("secondChoices").apply { isAccessible = true }
                        apply.invoke(fragment, (choices.invoke(fragment) as List<*>).single())
                        check(Settings.bothSubtitles) { "The player's second subtitle did not reach Settings" }
                    }
                }
                runOnMainSync { host.finish() }
                await("Player did not close") { host.isDestroyed }
                client.dispatcher.cancelAll()
                if (case == "both") {
                    val settings = subtitleSettings()
                    await("Settings did not show the player's two subtitles as Both") {
                        settingsRow(settings, R.string.settings_subtitle_language).findViewById<TextView>(R.id.settings_value).text.toString() ==
                            settings.getString(R.string.settings_subtitle_both) && settingsRow(settings, R.string.settings_subtitle_gap).isShown
                    }
                    runOnMainSync { settings.finish() }
                    await("Settings did not close") { settings.isDestroyed }
                }
            }
        } finally {
            PlayerActivity.testMediaSource = null
        }
    }

    /** Settings' subtitle section: OK steps the language to Both, which adds the gap row and a second line to the preview. */
    private fun Instrumentation.settings(language: String, prefs: android.content.SharedPreferences) {
        runOnMainSync { prefs.edit().putString("subtitle", "en").remove("subtitle2").remove("sub_gap").apply() }
        val host = subtitleSettings()
        val sample = host.findViewById<TextView>(R.id.settings_sample)
        fun gapRow() = settingsRow(host, R.string.settings_subtitle_gap)
        await("The gap row showed with one subtitle") { sample.isShown && !gapRow().isShown && sample.layout?.lineCount == 1 }
        runOnMainSync { check(checkNotNull(host.currentFocus).performClick()) }
        await("Both did not add the gap row and a second line") {
            prefs.getString("subtitle", null) == "fa" && prefs.getString("subtitle2", null) == "en" &&
                gapRow().isShown && sample.layout?.lineCount == 2
        }
        SystemClock.sleep(1500)
        capture("settings-both-$language")
        runOnMainSync { check(gapRow().requestFocus()) }
        repeat(2) { runOnMainSync { check(gapRow().performClick()) } }
        await("The preview did not take the gap") { prefs.getInt("sub_gap", 0) == 2 && sample.layout?.lineCount == 3 }
        SystemClock.sleep(1500)
        capture("settings-gap-$language")
        fun top(view: View) = IntArray(2).also(view::getLocationOnScreen)[1]
        runOnMainSync {
            val options = host.findViewById<ViewGroup>(R.id.settings_options)
            check(options.getChildAt(options.childCount - 1).requestFocus())
        }
        await("The gap is not the last row") { host.currentFocus === gapRow() && gapRow().nextFocusDownId == gapRow().id }
        await("Two preview lines covered the last row") {
            val row = checkNotNull(host.currentFocus)
            top(row) + row.height <= top(sample)
        }
        SystemClock.sleep(1500)
        capture("settings-last-row-$language")
        runOnMainSync {
            val row = settingsRow(host, R.string.settings_subtitle_language)
            check(row.requestFocus())
            check(row.performClick())
        }
        await("Leaving Both kept the second subtitle, its row or its preview line") {
            prefs.getString("subtitle", null) == "off" && prefs.getString("subtitle2", null) == null &&
                !gapRow().isShown && sample.layout?.lineCount == 1
        }
        runOnMainSync {
            val position = settingsRow(host, R.string.settings_subtitle_position)
            check(position.requestFocus())
            check(position.nextFocusDownId == position.id) { "Down left the list past its new last row" }
        }
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
        await("Down moved off the last row") { host.currentFocus === settingsRow(host, R.string.settings_subtitle_position) }
        SystemClock.sleep(1500)
        capture("settings-off-$language")
        runOnMainSync { host.finish() }
        await("Settings did not close") { host.isDestroyed }
    }

    private fun Instrumentation.subtitleSettings(): Activity {
        val host = startActivitySync(Intent(targetContext, SettingsActivity::class.java)
            .putExtra("section", 1).putExtra("row", 0).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        return host
    }

    private fun settingsRow(host: Activity, label: Int): View {
        val options = host.findViewById<ViewGroup>(R.id.settings_options)
        return (0 until options.childCount).map(options::getChildAt).first {
            it.findViewById<TextView>(R.id.settings_label)?.text?.toString() == host.getString(label)
        }
    }

    /**
     * Typed for players that lay every line out left to right, closing marks first, on an Arabic
     * keyboard (ي, ك). Both files end on a line typed the other way, as a second hand leaves one,
     * and a Latin-only line, as a song's name or a sign is given.
     */
    private const val LTR_TYPED = "1\n00:00:01,000 --> 00:00:03,000\n.سلام، حالت چطوره\n\n2\n00:00:03,000 --> 00:00:05,000\n!يه لحظه صبر كن\n...پس كجا رفتي\nباشه.\nHello, world.\n"
    private val LTR_SHOWN = listOf("\u2066.سلام، حالت چطوره\u2069", "\u2066!یه لحظه صبر کن\u2069\n\u2066...پس کجا رفتی\u2069\nباشه.\n\u2066Hello, world.\u2069")
    /** Written right: each closing mark closes its sentence. */
    private const val RTL_TYPED = "1\n00:00:01,000 --> 00:00:03,000\nسلام، حالت چطوره.\n\n2\n00:00:03,000 --> 00:00:05,000\nیه لحظه صبر کن!\nپس کجا رفتی...\n.باشه\nHello, world.\n"
    private val RTL_SHOWN = listOf("سلام، حالت چطوره.", "یه لحظه صبر کن!\nپس کجا رفتی...\n\u2066.باشه\u2069\n\u2066Hello, world.\u2069")

    /** [srt]'s cues as the player gets them, a list per cue. */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun parse(srt: String): List<List<Cue>> = buildList {
        Subtitles.Parsers().create(Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build())
            .parse(srt.toByteArray(), SubtitleParser.OutputOptions.allCues()) { add(it.cues) }
    }

    /**
     * Whether each line's first closing mark is drawn where its sentence ends: in its left half for
     * a Persian line, its right half for a Latin one. For a Persian line the secondary caret: in an
     * isolate it is the mark's own edge, where the primary one is the isolate's opening mark at the
     * line's far end. For a Latin line both carets: a mark cut off from its text, on its own run,
     * has one of them at that text's end.
     */
    private fun closesAtEnd(cues: CueView): Boolean {
        val layout = cues.layout ?: return false
        var start = 0
        return cues.text.toString().split('\n').all { line ->
            val mark = start + line.indexOfFirst { it in ".!" }
            start += line.length + 1
            val row = layout.getLineForOffset(mark)
            val middle = (layout.getLineLeft(row) + layout.getLineRight(row)) / 2
            if (line.any { it in '\u0600'..'\u06FF' }) layout.getSecondaryHorizontal(mark) < middle
            else minOf(layout.getPrimaryHorizontal(mark), layout.getSecondaryHorizontal(mark)) > middle
        }
    }

    private fun show(fragment: PlayerFragment, text: List<CharSequence>) {
        val method = fragment.javaClass.getDeclaredMethod("showCues", List::class.java).apply { isAccessible = true }
        method.invoke(fragment, text.map { Cue.Builder().setText(it).build() })
    }

    private fun centered(fragment: PlayerFragment, cues: CueView): Boolean {
        val root = fragment.view ?: return false
        if (cues.layout == null || cues.width == 0) return false
        return abs(cues.left + cues.width / 2f + cues.translationX - root.width / 2f) <= 1f &&
            (0 until cues.layout.lineCount).all {
                abs((cues.layout.getLineLeft(it) + cues.layout.getLineRight(it) - cues.layout.width) / 2f) <= 1f
            }
    }

    private fun aboveControls(fragment: PlayerFragment, cues: CueView): Boolean {
        val root = fragment.view ?: return false
        val position = IntArray(2)
        cues.getLocationOnScreen(position)
        val bottom = position[1] + cues.height
        return listOf(androidx.leanback.R.id.transport_row, androidx.leanback.R.id.lb_details_description_title,
            androidx.leanback.R.id.lb_details_description_subtitle).all { id ->
            val control = root.findViewById<View>(id)
            if (control == null || !control.isShown || control.height == 0) true else {
                control.getLocationOnScreen(position)
                bottom <= position[1] - (9 * root.resources.displayMetrics.density).toInt()
            }
        }
    }

    private fun field(instance: Any, name: String): Any? =
        instance.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(instance)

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
