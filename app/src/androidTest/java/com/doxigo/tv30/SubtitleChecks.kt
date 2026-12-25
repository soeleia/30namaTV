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
import com.doxigo.tv30.TranslateChecks.invoke
import com.doxigo.tv30.TranslateChecks.row
import com.doxigo.tv30.TranslateChecks.settle
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.Locale
import kotlin.math.abs

object SubtitleChecks {
    /** One subtitle; or, [two], the second one, in the player and in Settings; or the pill's [offer] to make it: runs of their own, as all in one outlast the script's limit on a slow machine. */
    fun run(instrumentation: Instrumentation, two: Boolean = false, offer: Boolean = false) = with(instrumentation) {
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
                if (offer) {
                    offer(language, prefs, clientField)
                    continue
                }
                if (two) {
                    pairs(language, prefs, clientField)
                    settings(language, prefs)
                    continue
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
            }
            result.putString("stream", if (offer) "PASS: a second subtitle nobody has offered from a model, with a key only, never by auto-skip, asking before it starts, and gone once taken or sought past\n"
                else if (two) "PASS: two subtitles at once with the main one on top (30nama's, found by itself, picked in Find, none found, off), Settings' second subtitle with its list, preview and gap row, and its rows clear of a large sample\n"
                else "PASS: centered resting/visible-controls subtitles, RTL/LTR punctuation, Latin names, numbers, bidi controls, stacked cues, and LTR- and RTL-typed Persian files' letters and closing marks, Latin lines' included\n")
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

    /** What the fixture's stream holds; [sites] outlives a case, as Subtitles keeps the first client it is given. */
    @Volatile private var stream = ""

    /** A film 30nama has in Persian and English. */
    private const val TWO = """{"success":true,"result":{"info":{"title":{"english":"Two subtitles"}},"hls":[{"info":{"file_id":"two"},"file":{"m3u8":"https://fixture.invalid/silent.m3u8","subtitle":{"fa":"https://fixture.invalid/fa.srt","en":"https://fixture.invalid/en.srt"}}}]}}"""

    /** 30nama and SubSource, which has the title in Spanish twice (the first for the hearing impaired) and in English. */
    private val sites by lazy {
        silentPlayerClient().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            fun srt(text: String) = "1\n00:00:00,000 --> 00:04:00,000\n$text\n"
            fun listed(id: Int, language: String, deaf: Int) =
                """{"id":$id,"language":"$language","release_info":"Two.Subtitles.$id.WEB","hearing_impaired":$deaf,"link":"two/$language/$id"}"""
            val body = when {
                path.endsWith("/stream") -> stream
                path.endsWith("/en.srt") -> srt("Where did you go?")
                path.endsWith("/fa.srt") -> srt("کجا رفتی؟")
                path.endsWith("/movie/search") -> """{"results":[{"type":"movie","title":"Two subtitles","link":"/subtitles/two"}]}"""
                path.endsWith("/subtitles/two") -> """{"subtitles":[${listed(1, "spanish", 1)},${listed(2, "spanish_latin_america", 0)},${listed(3, "english", 0)}]}"""
                "/subtitle/two/" in path -> """{"subtitle":{"download_token":"${path.substringAfterLast('/')}"}}"""
                path.endsWith("/subtitle/download/1") -> srt("¿Adónde fuiste?")
                path.endsWith("/subtitle/download/2") -> srt("¿Dónde te metiste?")
                else -> "{}"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
    }

    /** A viewing of the fixture with [main] over [second] in Settings, its controls up. */
    private fun Instrumentation.watch(id: Int, main: String, second: String?, prefs: android.content.SharedPreferences, gap: Int = 0, check: Instrumentation.(PlayerFragment, CueView) -> Unit) {
        runOnMainSync {
            // The step a check moves a subtitle by is kept with the title: forget the last run's.
            prefs.edit().putString("subtitle", main).putString("subtitle2", second).putInt("sub_gap", gap).remove("timing.$id.fa").apply()
        }
        val host = startActivitySync(PlayerActivity.intent(targetContext, id, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PlayerActivity
        try {
            var fragment: PlayerFragment? = null
            await("$main over $second: the player did not load") {
                fragment = host.supportFragmentManager.findFragmentById(android.R.id.content) as? PlayerFragment
                (fragment?.view as? ViewGroup)?.findViewById<View>(androidx.leanback.R.id.transport_row)?.height?.let { it > 0 } == true
            }
            check(checkNotNull(fragment), field(checkNotNull(fragment), "cues") as CueView)
        } finally {
            runOnMainSync { host.finish() }
            await("Player did not close") { host.isDestroyed }
        }
    }

    /**
     * Two subtitles at once, each read and followed for real, the main one on top: off, nothing in
     * the player says there is such a thing; 30nama's pair; one of a language it has not, from the
     * subtitle sites by itself, by Find, and none; no second line at all where nobody has one.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun Instrumentation.pairs(language: String, prefs: android.content.SharedPreferences, clientField: java.lang.reflect.Field) {
        val fa = "\u2067کجا رفتی؟\u2069"
        val en = "\u2066Where did you go?\u2069"
        val es = "\u2066¿Dónde te metiste?\u2069"
        val title = "pairs $language".hashCode()
        fun open(fragment: PlayerFragment, page: String) = runOnMainSync { invoke(fragment, "openPanel", field(fragment, page)) }
        fun press(fragment: PlayerFragment, label: String) = runOnMainSync { checkNotNull(row(fragment, label)) { "No row «$label»" }.performClick() }
        fun name(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
        PlayerActivity.testMediaSource = {
            androidx.media3.exoplayer.source.SilenceMediaSource.Factory().setDurationUs(300_000_000).createMediaSource()
        }
        stream = TWO
        try {
            runOnMainSync { clientField.set(Api, sites) }
            watch(title, "fa", null, prefs) { fragment, _ ->
                open(fragment, "subtitlesPage")
                settle()
                runOnMainSync {
                    check(row(fragment, fragment.getString(R.string.subtitle_find)) != null) { "The subtitles page did not open" }
                    check(row(fragment, fragment.getString(R.string.subtitle_second)) == null) { "The player offers a second subtitle nobody turned on" }
                    check(field(fragment, "timingFor") == null) { "One subtitle left ExoPlayer's drawing" }
                    check((field(fragment, "finds") as Any).let { field(it, "filling") } == null) { "One subtitle looked for a second" }
                }
                capture("subtitles-one-menu-$language")
            }
            watch(title, "fa", "en", prefs) { fragment, cues ->
                await("Persian did not sit over English") { cues.text.toString() == "$fa\n$en" }
                runOnMainSync { fragment.hideControlsOverlay(false) }
                await("Two subtitles did not rest centered") { !fragment.isControlsOverlayVisible && centered(fragment, cues) }
                settle()
                capture("subtitles-fa-en-$language")
                runOnMainSync { fragment.showControlsOverlay(false) }
                await("Two subtitles did not rise over the controls") { centered(fragment, cues) && aboveControls(fragment, cues) }
                settle()
                capture("subtitles-fa-en-controls-$language")
                open(fragment, "subtitlesPage")
                await("The player does not offer the second subtitle") { row(fragment, fragment.getString(R.string.subtitle_second)) != null }
                settle()
                capture("subtitles-two-menu-$language")
                open(fragment, "secondPage")
                await("English is not the second's choice") { row(fragment, name("en"))?.isSelected == true }
                // Moved a step, the first alone is still drawn from here (the fixture gives ExoPlayer none).
                runOnMainSync { invoke(fragment, "nudge", -250L, false) }
                press(fragment, fragment.getString(R.string.subtitle_second_off))
                await("Turning the second off left it") { cues.text.toString() == "کجا رفتی؟" }
                press(fragment, name("en"))
                await("The second did not come back") { cues.text.toString() == "$fa\n$en" }
                runOnMainSync { check(Settings.subtitleSecond == "en") { "The player changed Settings' second" } }
            }
            // The other way up, for who reads English and learns Persian.
            watch(title, "en", "fa", prefs) { _, cues ->
                await("English did not sit over Persian") { cues.text.toString() == "$en\n$fa" }
                settle()
                capture("subtitles-en-fa-$language")
            }
            // Not one of 30nama's: found by itself, the one for the hearing impaired last.
            watch(title, "fa", "es", prefs) { fragment, cues ->
                await("Spanish was not found for the second line") { cues.text.toString() == "$fa\n$es" }
                runOnMainSync { fragment.hideControlsOverlay(false) }
                settle()
                runOnMainSync { check(field(fragment, "offered") == 0) { "The pill offers to make a subtitle that was found" } }
                capture("subtitles-fa-es-$language")
                open(fragment, "secondPage")
                val found = fragment.getString(R.string.subtitle_found, name("es"), Subtitles.SUBSOURCE)
                await("The Spanish is not checked") { row(fragment, found)?.isSelected == true }
                settle()
                capture("subtitles-second-menu-$language")
                press(fragment, fragment.getString(R.string.subtitle_find_language, name("es")))
                val other = "Two.Subtitles.1.WEB".replace(".", ".\u200B")
                await("Find did not list the other Spanish one") { row(fragment, other) != null && row(fragment, other.replace("1", "2"))?.isSelected == true }
                runOnMainSync { check(row(fragment, other.replace("1", "3")) == null) { "Find listed another language for the second line" } }
                settle()
                capture("subtitles-second-find-$language")
                press(fragment, other)
                await("The one picked in Find did not show") {
                    cues.text.toString() == "$fa\n\u2066¿Adónde fuiste?\u2069" && row(fragment, "$found ${"2".localDigits()}")?.isSelected == true
                }
            }
            watch(title, "en", "es", prefs, gap = 2) { fragment, cues ->
                await("Spanish did not come under English, a gap between them") { cues.text.toString() == "$en\n \n$es" }
                runOnMainSync { fragment.hideControlsOverlay(false) }
                await("The gap did not stay one short line") { cues.layout?.lineCount == 3 && centered(fragment, cues) }
                settle()
                capture("subtitles-en-es-gap-$language")
            }
            // Nobody has it: one subtitle, drawn as with the second off.
            watch(title, "fa", "ja", prefs) { fragment, _ ->
                await("The lookup did not end") { (field(field(fragment, "finds")!!, "filling") as? kotlinx.coroutines.Job)?.isCompleted == true }
                runOnMainSync {
                    check(field(fragment, "timingFor") == null) { "One subtitle left ExoPlayer's drawing" }
                    invoke(fragment, "nudge", -250L, false)
                }
                await("Persian did not show alone") { (field(fragment, "cues") as CueView).text.toString() == "کجا رفتی؟" }
                open(fragment, "secondPage")
                await("The second is not off") { row(fragment, fragment.getString(R.string.subtitle_second_off))?.isSelected == true }
                settle()
                capture("subtitles-second-none-$language")
            }
        } finally {
            PlayerActivity.testMediaSource = null
        }
    }

    /**
     * A second subtitle nobody has: with a model's key in, the pill offers to make it, auto-skip never
     * takes it, OK only opens the page that says the cost, and it goes for good, taken or sought past.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun Instrumentation.offer(language: String, prefs: android.content.SharedPreferences, clientField: java.lang.reflect.Field) {
        val key = Settings.savedKey(Translator.GEMINI.id)
        val autoSkip = Settings.autoSkip
        PlayerActivity.testMediaSource = {
            androidx.media3.exoplayer.source.SilenceMediaSource.Factory().setDurationUs(300_000_000).createMediaSource()
        }
        stream = TWO
        setInTouchMode(false) // a remote's window, as on a TV
        try {
            runOnMainSync {
                clientField.set(Api, sites)
                Settings.saveKey(Translator.GEMINI.id, "")
                Settings.autoSkip = true
            }
            watch("offer $language".hashCode(), "fa", "ja", prefs) { fragment, _ ->
                await("The lookup did not end") { (field(field(fragment, "finds")!!, "filling") as? kotlinx.coroutines.Job)?.isCompleted == true }
                fun panel() = field(fragment, "panel") as PlayerPanel
                fun making() = field(field(field(fragment, "finds")!!, "lower")!!, "job")
                settle()
                settle() // past a tick of the player's clock, and auto-skip's sweep below
                // A developer's build may have a key of its own in it.
                runOnMainSync { check(Translator.model != null || field(fragment, "offered") == 0) { "The pill offers a model nobody has a key to" } }
                runOnMainSync {
                    Settings.saveKey(Translator.GEMINI.id, "fixture-key")
                    fragment.hideControlsOverlay(false)
                }
                await("The pill does not offer to make the second subtitle") {
                    field(fragment, "offered") == R.string.subtitle_make_ai && (field(fragment, "skip") as TextView).run {
                        isShown && text.startsWith(fragment.getString(R.string.subtitle_make_ai)) && text.endsWith(fragment.getString(R.string.subtitle_none_language, Locale.forLanguageTag("ja").getDisplayLanguage(Locale.getDefault())))
                    }
                }
                repeat(3) { settle() }
                runOnMainSync { check(field(fragment, "offered") == R.string.subtitle_make_ai && !panel().isOpen) { "Auto-skip took the offer to make a subtitle" } }
                capture("subtitles-second-make-$language")
                if (language == "fa") {
                    // Taken, it only asks; not now, and it is gone.
                    sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_CENTER)
                    val cancel = fragment.getString(R.string.sheet_cancel)
                    await("The pill did not open the page that says the cost") {
                        row(fragment, fragment.getString(R.string.translation_confirm)) != null && row(fragment, cancel)?.hasFocus() == true
                    }
                    settle()
                    capture("subtitles-second-make-confirm-$language")
                    runOnMainSync { check(making() == null) { "A translation started before it was confirmed" } }
                    runOnMainSync { checkNotNull(row(fragment, cancel)).performClick() }
                } else {
                    // Its seconds over, or sought past.
                    runOnMainSync { (field(fragment, "player") as androidx.media3.common.Player).run { seekTo(currentPosition + 60_000) } }
                }
                await("The offer did not go") { field(fragment, "offered") == 0 && !panel().isOpen }
                settle()
                settle()
                runOnMainSync { check(field(fragment, "offered") == 0 && making() == null) { "The offer came back" } }
            }
        } finally {
            runOnMainSync {
                Settings.saveKey(Translator.GEMINI.id, key)
                Settings.autoSkip = autoSkip
            }
            PlayerActivity.testMediaSource = null
        }
    }

    /** Settings' subtitle section: off, one row more than before; a language picked from its list adds the gap row and the preview's second line. */
    private fun Instrumentation.settings(language: String, prefs: android.content.SharedPreferences) {
        runOnMainSync { prefs.edit().putString("subtitle", "fa").remove("subtitle2").remove("sub_gap").apply() }
        val host = subtitleSettings()
        val sample = host.findViewById<TextView>(R.id.settings_sample)
        fun gapRow() = settingsRow(host, R.string.settings_subtitle_gap)
        fun mainRow() = settingsRow(host, R.string.settings_subtitle_language)
        fun secondRow() = settingsRow(host, R.string.subtitle_second)
        fun value(row: View) = row.findViewById<TextView>(R.id.settings_value).text.toString()
        fun name(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
        fun sheet() = host.findViewById<ViewGroup>(android.R.id.content).run { getChildAt(childCount - 1) }
        await("With no second subtitle, Settings shows more than its row") {
            sample.isShown && !gapRow().isShown && sample.layout?.lineCount == 1 && value(secondRow()) == host.getString(R.string.settings_off)
        }
        runOnMainSync { check(secondRow().requestFocus()) }
        settle()
        capture("settings-second-off-$language")
        runOnMainSync { check(secondRow().performClick()) }
        await("The second's languages did not open") { row(sheet(), name("es")) != null }
        runOnMainSync {
            for (code in Subtitles.CODES) check((row(sheet(), name(code)) == null) == (code == "fa")) { "$code is wrongly in or out of the list" }
        }
        settle()
        capture("settings-second-list-$language")
        runOnMainSync { checkNotNull(row(sheet(), name("es"))).performClick() }
        await("Spanish did not add the gap row and the preview's second line") {
            prefs.getString("subtitle", null) == "fa" && prefs.getString("subtitle2", null) == "es" && value(secondRow()) == name("es") &&
                gapRow().isShown && sample.layout?.lineCount == 2 && host.currentFocus === secondRow()
        }
        settle()
        capture("settings-second-$language")
        runOnMainSync { check(gapRow().requestFocus()) }
        repeat(2) { runOnMainSync { check(gapRow().performClick()) } }
        await("The preview did not take the gap") { prefs.getInt("sub_gap", 0) == 2 && sample.layout?.lineCount == 3 }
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
        settle()
        capture("settings-gap-$language")
        // The main one stepped onto the second's language leaves the second the other of the two.
        runOnMainSync {
            Settings.subtitleSecond = "en"
            check(mainRow().requestFocus())
            check(mainRow().performClick())
        }
        await("English as the main one did not leave Persian the second") {
            Settings.subtitle == "en" && Settings.subtitleSecond == "fa" && value(mainRow()) == name("en") && value(secondRow()) == name("fa")
        }
        runOnMainSync { check(mainRow().performClick()) }
        await("With no subtitle, the second's row, the gap's or the preview's second line stayed") {
            Settings.subtitle == "off" && !secondRow().isShown && !gapRow().isShown && sample.layout?.lineCount == 1
        }
        runOnMainSync {
            val position = settingsRow(host, R.string.settings_subtitle_position)
            check(position.requestFocus())
            check(position.nextFocusDownId == position.id) { "Down left the list past its new last row" }
        }
        sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_DOWN)
        await("Down moved off the last row") { host.currentFocus === settingsRow(host, R.string.settings_subtitle_position) }
        runOnMainSync { host.finish() }
        await("Settings did not close") { host.isDestroyed }
        large(language)
    }

    /** One subtitle at its largest and highest still leaves every row in the clear. */
    private fun Instrumentation.large(language: String) {
        val size = Settings.subtitleSize
        val position = Settings.subtitlePosition
        runOnMainSync {
            Settings.subtitle = "fa"
            Settings.subtitleSecond = null
            Settings.subtitleSize = 4
            Settings.subtitlePosition = 3
        }
        val host = subtitleSettings()
        try {
            val sample = host.findViewById<TextView>(R.id.settings_sample)
            val last = settingsRow(host, R.string.settings_subtitle_position)
            runOnMainSync { check(last.requestFocus()) }
            fun top(view: View) = IntArray(2).also(view::getLocationOnScreen)[1]
            await("A large subtitle covered the last row") { sample.isShown && last.isFocused && top(last) + last.height <= top(sample) }
            settle()
            capture("settings-large-$language")
        } finally {
            runOnMainSync {
                Settings.subtitleSize = size
                Settings.subtitlePosition = position
                host.finish()
            }
            await("Settings did not close") { host.isDestroyed }
        }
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
