package com.doxigo.tv30

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color

/**
 * What the Settings page sets and the player starts from, kept in the player's own preference file
 * so both read the same keys (the subtitle ones are the player's, unchanged). Quality, speed and
 * audio are defaults: a choice made in the player holds for that viewing only.
 */
object Settings {
    private var app: Context? = null

    /**
     * The file, opened on first read: through the context [init] was given or, read before any
     * [init] (an instrumentation's own onCreate runs before App's), the process's Application,
     * which exists by then. Either way a read never finds it missing.
     */
    private val prefs: SharedPreferences by lazy {
        // ponytail: ActivityThread.currentApplication is a hidden API on the unsupported (still
        // open) list; if a release ever blocks it, a ContentProvider that calls init is the route.
        val context = app ?: Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context
        context.getSharedPreferences("player", Context.MODE_PRIVATE)
    }

    /** App, and anything that may run before it (the player after process death), hands over the application here. */
    fun init(context: Context) {
        if (app == null) app = context.applicationContext
    }

    /**
     * How far the disk read-ahead (Buffering.prefetch) runs, as a share of what is left of the
     * title. 25% by default: half an hour ahead in a two-hour film, or the disk's cap if smaller,
     * without spending a metered VPN on half a film nobody may finish.
     */
    val BUFFER_STEPS = listOf(0, 10, 25, 50, 100)
    var bufferPercent: Int
        get() = prefs.getInt("buffer", 25)
        set(v) = prefs.edit().putInt("buffer", v).apply()

    var adaptivePreload: Boolean
        get() = prefs.getBoolean("adaptive_preload", false)
        set(v) = prefs.edit().putBoolean("adaptive_preload", v).apply()

    /**
     * What one connection to the video server gets, in bits a second, as the last viewing measured it:
     * where Auto's first quality comes from until segments measure it. A TV's first viewing assumes
     * 6 Mbps. ExoPlayer's own guess, 1 Mbps (860 kbps for Iran), started Mux's test film at 480p and
     * held it 30 s on a 20 Mbps link; 6 Mbps every time instead stalled 10 s at the start on a 1.5 Mbps one.
     */
    var bandwidth: Long
        get() = prefs.getLong("bandwidth", 6_000_000L)
        set(v) = prefs.edit().putLong("bandwidth", v).apply()

    /** "Auto" or a height ("720p"); the player maps it onto a title's own labels with [pickQuality]. */
    val QUALITIES = listOf("Auto", "1080p", "720p", "480p")
    var quality: String
        get() = prefs.getString("quality", null) ?: "Auto"
        set(v) = prefs.edit().putString("quality", v).apply()

    /** In step with R.array.player_speeds. */
    val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.1f, 1.2f, 1.25f, 1.5f, 2f)
    var speed: Float
        get() = prefs.getFloat("speed", 1f)
        set(v) = prefs.edit().putFloat("speed", v).apply()

    /** What title [id] plays at: a series, of more [files] than one, keeps the speed last chosen for it. */
    fun speedOf(id: Int, files: Int) = if (files > 1) prefs.getFloat("speed.$id", speed) else speed

    /** A quality's audio variant, keyed as the stream API keys them: "default" (Auto), "6ch" (5.1), "2ch" (stereo). */
    val AUDIOS = listOf("default", "6ch", "2ch")
    var audio: String
        get() = prefs.getString("audio", null) ?: "default"
        set(v) = prefs.edit().putString("audio", v).apply()

    var autoplay: Boolean
        get() = prefs.getBoolean("autoplay", true)
        set(v) = prefs.edit().putBoolean("autoplay", v).apply()

    /** Skips intros and recaps where 30nama marks them, instead of offering the button. */
    var autoSkip: Boolean
        get() = prefs.getBoolean("auto_skip", false)
        set(v) = prefs.edit().putBoolean("auto_skip", v).apply()

    /** «کاهش انیمیشن», off by default; Motion.reduced also follows the system's own switch. */
    var reduceMotion: Boolean
        get() = prefs.getBoolean("reduce_motion", false)
        set(v) = prefs.edit().putBoolean("reduce_motion", v).apply()

    /**
     * «صرفه‌جویی در اینترنت», off by default, for metered internet: nothing is fetched ahead of the
     * remote (home's covers and logos, the hero's next pages, a YouTube trailer's page and the film's
     * opening on the title page: TrailerActivity.preload, Buffering.open), episodes take no new frames
     * (EpisodeFrames) and the player shows no seek previews. The film's read-ahead keeps [bufferPercent].
     */
    var saveData: Boolean
        get() = prefs.getBoolean("save_data", false)
        set(v) = prefs.edit().putBoolean("save_data", v).apply()

    var hideSpoilers: Boolean
        get() = prefs.getBoolean("hide_spoilers", false)
        set(v) = prefs.edit().putBoolean("hide_spoilers", v).apply()

    /**
     * "off" or a language code. The player's subtitle menu writes it too, so it is also the last
     * choice. Set to the second's language, it leaves the second the other of 30nama's two: a pair
     * stays a pair.
     */
    var subtitle: String
        get() = prefs.getString("subtitle", null) ?: "fa"
        set(v) {
            prefs.edit().putString("subtitle", v).apply()
            if (v == subtitleSecond) subtitleSecond = Subtitles.MAIN.first { it != v }
        }

    /** The language of a second line under [subtitle]'s, for learning one (any of Subtitles.CODES); null, the default, for none. Set on Settings' page only. */
    var subtitleSecond: String?
        get() = prefs.getString("subtitle2", null)
        set(v) = prefs.edit().putString("subtitle2", v).apply()

    val bothSubtitles get() = subtitle != "off" && subtitleSecond != null

    /** Index into R.array.subtitle_gaps and [subtitleGapShare]; between two subtitles. */
    var subtitleGap: Int
        get() = prefs.getInt("sub_gap", 0).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("sub_gap", v).apply()

    /** Indexes into R.array.subtitle_sizes, subtitle_colors and subtitle_backgrounds. */
    var subtitleSize: Int
        get() = prefs.getInt("sub_size", 2).coerceIn(0, 4)
        set(v) = prefs.edit().putInt("sub_size", v).apply()
    var subtitleColor: Int
        get() = prefs.getInt("sub_color", 0).coerceIn(0, 1)
        set(v) = prefs.edit().putInt("sub_color", v).apply()
    var subtitleBackground: Int
        get() = prefs.getInt("sub_bg", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("sub_bg", v).apply()
    /** Index into R.array.subtitle_positions and [subtitleBaselineShare]; set on Settings' page only. */
    var subtitlePosition: Int
        get() = prefs.getInt("sub_position", 1).coerceIn(0, 3)
        set(v) = prefs.edit().putInt("sub_position", v).apply()

    /** The model Make Persian subtitles translates with (a Translator.Model id); "" leaves it to Translator. */
    var translatorModel: String
        get() = prefs.getString("translator_model", null).orEmpty()
        set(v) = prefs.edit().putString("translator_model", v).apply()
    /** The models the keyed services offered when last asked, beyond the ones Translator knows (its JSON). */
    var translatorModels: String
        get() = prefs.getString("translator_models", null).orEmpty()
        set(v) = prefs.edit().putString("translator_models", v).apply()

    /**
     * The viewer's own API key for a service (Tmdb.NAME, Subtitles.SUBDL, Subtitles.OPENSUBTITLES),
     * entered on Settings' Services page; "" when none. Each service reads it through [pickKey].
     */
    private val secrets by lazy { SecretStore(prefs) }
    private fun owner(): String? = if (Api.loggedIn) Api.accountId?.let { "user.$it" } else "guest"

    fun migrateKeys() {
        // Old builds kept keys after sign-out. A guest cannot claim an unidentified viewer's keys.
        val owner = if (Api.loggedIn) owner() else null
        prefs.all.keys.filter { it.startsWith("key_") }.forEach {
            secrets.migrate(it, "${owner ?: "unassigned"}.$it")
        }
    }

    fun savedKey(service: String) = owner()?.let { secrets.read("$it.key_$service") }.orEmpty()
    fun saveKey(service: String, key: String): Boolean {
        val owner = owner() ?: return false
        return secrets.save("$owner.key_$service", key.trim(), "key_$service")
    }

    fun forgetDecrypted() = secrets.forgetDecrypted()

    var privateViewing: Boolean
        get() = prefs.getBoolean("private_viewing", false)
        set(v) = prefs.edit().putBoolean("private_viewing", v).apply()

    /** The key a service uses: the viewer's, else the one built in (local.properties, the developer's own builds only). */
    fun pickKey(saved: String, built: String) = saved.trim().ifEmpty { built.trim() }

    /** Subtitle text as a share of the screen's height; "medium" is about 5%, as streaming apps set it. */
    val subtitleHeightShare get() = floatArrayOf(0.036f, 0.042f, 0.049f, 0.058f, 0.068f)[subtitleSize]
    /**
     * How far above the screen's bottom edge the last line's baseline sits, as a share of its height:
     * 9% is the broadcast and streaming spot, inside the title-safe area; the higher ones clear a TV
     * that crops its edges or a line burned into the picture. Even 3% steps, topping out at 15%: the
     * Settings sample at 20% ran into the options card above it.
     */
    val subtitleBaselineShare get() = floatArrayOf(0.06f, 0.09f, 0.12f, 0.15f)[subtitlePosition]
    /** The empty line between two subtitles, as a share of a text line; tight has none. */
    val subtitleGapShare get() = floatArrayOf(0f, 0.2f, 0.45f)[subtitleGap]
    val subtitleTextColor get() = if (subtitleColor == 1) Color.YELLOW else Color.WHITE
    val subtitleBoxColor get() = when (subtitleBackground) {
        0 -> Color.BLACK
        1 -> 0x99000000.toInt()
        else -> Color.TRANSPARENT
    }

    /**
     * Which of a title's qualities ([labels], as the stream API names them) to start in for [wanted]:
     * that very label, else the best one not above its height (a title without 1080p starts at
     * 720p), else the lowest. "Auto", or a wish with no height in it, takes the title's Auto.
     * None taller than [cap] (Decoders.maxHeight, the tallest this TV decodes) while one isn't: a
     * 1080p wish on a 720p TV starts at 720p, where 1080p played until it failed. With every one
     * taller, the cap is as good as none. Auto is left to HLS, which skips what the TV can't take.
     */
    fun pickQuality(labels: List<String?>, wanted: String = quality, cap: Int? = null): Int {
        val heights = labels.withIndex().mapNotNull { (i, label) -> height(label)?.let { i to it } }
        val playable = heights.filter { cap == null || it.second <= cap }.ifEmpty { heights }
        labels.indexOf(wanted).takeIf { i -> i >= 0 && (height(wanted) == null || playable.any { it.first == i }) }?.let { return it }
        val auto = labels.indexOfFirst { it == null || it == "Auto" }.coerceAtLeast(0)
        val most = height(wanted) ?: return auto
        return (playable.filter { it.second <= most }.maxByOrNull { it.second } ?: playable.minByOrNull { it.second })?.first ?: auto
    }

    /** A quality label's height ("1080p", "1080p HQ": 1080); null for Auto and any label without one. */
    fun height(label: String?) = label?.let { Regex("\\d{3,4}").find(it)?.value?.toInt() }
}
