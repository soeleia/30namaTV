package com.doxigo.tv30

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persian subtitles (or another language's, for the second line) written by a language model from an
 * English one, for a title nobody has subtitled in it: the model picked in Settings, else the best of Claude, OpenAI or Gemini,
 * whichever the viewer brought a key to first in that order, else (the developer's builds only) `anthropic.key`, `openai.key`, `gemini.key` in
 * local.properties. API keys only; the viewer pays the provider, or Gemini's free tier does.
 *
 * The film goes in parts of [PART] cues, [PARALLEL] at a time, each with the lines around it for the
 * scene and the title and plot for who is speaking. Each part answers cue by cue ("#n", then its
 * Persian), the one format all three read and write alike; a cue the answer leaves out is asked
 * again once, then keeps its English rather than leave a hole in the film. Only a few may, and only
 * when the provider says the answer was finished: a part cut short is refused, never saved as done.
 *
 * The shapes, as checked in October 2026:
 * - Gemini: `POST generativelanguage.googleapis.com/v1beta/models/{model}:generateContent` with the
 *   key in x-goog-api-key, {systemInstruction, contents, generationConfig {thinkingConfig
 *   {thinkingLevel}, maxOutputTokens}, safetySettings}; the text is candidates[0].content.parts[]
 *   (thought parts aside), finished when candidates[0].finishReason is "STOP". A blocked prompt has
 *   promptFeedback.blockReason and no candidates. A bad key answers 400 API_KEY_INVALID; from Iran,
 *   400 "User location is not supported".
 * - Claude: `POST api.anthropic.com/v1/messages` with x-api-key and anthropic-version 2023-06-01,
 *   {model, max_tokens, system, messages, output_config {effort}}; text blocks in content[], finished
 *   when stop_reason is "end_turn" or "stop_sequence" ("max_tokens" is an answer cut short). The 5.5
 *   and 5.6 models always think: effort is the only control. `fallbacks: "default"` (beta
 *   server-side-fallback-2026-07-01) re-runs a request Opus or Sonnet's safety classifiers decline on
 *   the model Anthropic picks, rather than stop with stop_reason "refusal".
 * - OpenAI: `POST api.openai.com/v1/responses` with a Bearer key, {model, instructions, input,
 *   reasoning {effort}, max_output_tokens}; text in output[] messages' output_text parts, finished
 *   when status is "completed", a refusal as a "refusal" part. 429 insufficient_quota is billing,
 *   not a rate.
 * All three: 401 a bad key, 429 too fast (Retry-After, or Gemini's retryDelay), 5xx and Anthropic's
 * 529 busy, and `GET …/models` the free call that tries a key.
 */
object Translator {
    /** A provider by the name Settings keeps its key under, and where the key is made. */
    class Provider(val id: String, val link: String, private val built: String) {
        val key get() = Settings.pickKey(Settings.savedKey(id), built)
    }

    /**
     * A model to translate with: its provider, the id the API takes, the name Settings shows, and
     * what a two-hour film costs on it (about 30k tokens in and 40k out), in US cents, or null for one
     * the provider offers and [MODELS] doesn't know; [free] within the provider's free tier.
     */
    data class Model(val provider: Provider, val id: String, val name: String, val cents: Int?, val free: Boolean = false)

    val CLAUDE = Provider("Claude", "https://platform.claude.com/settings/keys", BuildConfig.ANTHROPIC_KEY)
    val OPENAI = Provider("OpenAI", "https://platform.openai.com/api-keys", BuildConfig.OPENAI_KEY)
    val GEMINI = Provider("Gemini", "https://aistudio.google.com/apikey", BuildConfig.GEMINI_KEY)

    private val PROVIDERS = listOf(CLAUDE, OPENAI, GEMINI)

    // The models whose price is known; what came out since joins them from each provider's own list ([load]).
    //
    // Best Persian first, and each provider's best ahead of its cheaper one. On the sample scene
    // (TranslatorTest, October 2026) Opus 5.5 kept every meaning, register and idiom; Sonnet 5.5 came
    // close, dropping a clause and a شما; Gemini 3.8 Flash read as well but added the odd clause, so
    // it comes last, for being free. The small tier is left out: Haiku 5.5 ran cues into one long line
    // and turned meanings, and Gemini 3.5 Flash-Lite got whole idioms wrong; GPT-6 Luna is that tier.
    // The rest are newer and not yet read on that scene, so they are there to pick but never lead
    // their provider: its first is what translates until a pick ([choose]).
    // Prices per million in and out (December 2026): Opus 5.5 and 5.6 $4/$20, Sonnet 5.5 and 5.6
    // $2/$10, GPT-6.1 and 6.2 Sol $2/$10, GPT-6 Astra $10/$50, GPT-6.3 Astra $8/$40, Gemini 3.8 Flash
    // $1.50/$7.50 (half that until the end of 2026), Helium $1.50/$7.50, Neon $3/$15, Carbon $4/$20.
    val MODELS = listOf(
        Model(CLAUDE, "claude-opus-5-5", "Claude Opus 5.5", 92),
        Model(CLAUDE, "claude-opus-5-6", "Claude Opus 5.6", 92),
        Model(CLAUDE, "claude-sonnet-5-5", "Claude Sonnet 5.5", 46),
        Model(CLAUDE, "claude-sonnet-5-6", "Claude Sonnet 5.6", 46),
        Model(OPENAI, "gpt-6.1-sol", "GPT-6.1 Sol", 46),
        Model(OPENAI, "gpt-6.2-sol", "GPT-6.2 Sol", 46),
        Model(OPENAI, "gpt-6-astra", "GPT-6 Astra", 230),
        Model(OPENAI, "gpt-6.3-astra", "GPT-6.3 Astra", 184),
        Model(GEMINI, "gemini-3.8-flash", "Gemini 3.8 Flash", 35, free = true),
        Model(GEMINI, "gemini-helium", "Gemini Helium", 35, free = true),
        Model(GEMINI, "gemini-4-neon", "Gemini Neon", 69),
        Model(GEMINI, "gemini-4-carbon", "Gemini Carbon", 92),
    )

    /** [MODELS] and those [load] last found, each provider's together, so one of [MODELS] still leads it. */
    val models: List<Model> get() {
        val all = (MODELS + found()).distinctBy { it.id }
        return PROVIDERS.flatMap { p -> all.filter { it.provider === p } }
    }

    /** The model picked in Settings, keyed or not; null until one is. */
    val picked get() = models.firstOrNull { it.id == Settings.translatorModel }

    /** The one the player translates with ([choose]); null with no key at all. */
    val model get() = choose(Settings.translatorModel, { it.key.isNotEmpty() }, models)

    /** [picked] while its provider has a key, else the best model of the first provider that has one. */
    internal fun choose(picked: String, keyed: (Provider) -> Boolean, models: List<Model> = MODELS): Model? =
        models.firstOrNull { it.id == picked && keyed(it.provider) } ?: models.firstOrNull { keyed(it.provider) }

    private fun found(): List<Model> = runCatching { JSONArray(Settings.translatorModels) }.getOrNull().objects().mapNotNull { saved ->
        val provider = PROVIDERS.firstOrNull { it.id == saved.str("provider") } ?: return@mapNotNull null
        Model(provider, saved.str("id") ?: return@mapNotNull null, saved.str("name") ?: return@mapNotNull null, null)
    }

    /** Asks each keyed provider what it offers now and keeps it for [models]; one out of reach keeps what it last said. */
    suspend fun load() {
        val now = coroutineScope {
            PROVIDERS.filter { it.key.isNotEmpty() }.map { p -> async { p to offered(p, p.key) } }.awaitAll()
        }.mapNotNull { (provider, models) -> models?.let { provider to it } }.toMap()
        if (now.isEmpty()) return
        val all = found().filter { it.provider !in now } + now.values.flatten()
        Settings.translatorModels = JSONArray(all.map { JSONObject().put("provider", it.provider.id).put("id", it.id).put("name", it.name) }).toString()
    }

    /** The [provider]'s models that [offered] finds usable, by [key]; null when it won't say. */
    internal suspend fun offered(provider: Provider, key: String): List<Model>? = try {
        Api.run { client.newCall(list(provider, key)).readAnswer { response ->
            if (response.isSuccessful) offered(provider, JSONObject(response.body?.string().orEmpty())) else null
        } }
    } catch (_: IOException) {
        null
    } catch (_: org.json.JSONException) {
        null
    }

    /**
     * Those in a provider's list ([reply]) that take what [call] sends, are as new as the oldest of
     * [MODELS] and not among them. Claude's says which take an effort and when each came out; Gemini's
     * which think and write, its age only in its name (one without a number is new); OpenAI's only an
     * id and a date, so its names tell: gpt-6.3-astra, not gpt-image-2, a dated copy or a special one.
     * The small tier stays out, as in [MODELS].
     */
    internal fun offered(provider: Provider, reply: JSONObject): List<Model> {
        class Offer(val id: String, val name: String, val age: Double)
        val offers = when (provider) {
            CLAUDE -> reply.optJSONArray("data").objects().filter {
                it.str("lifecycle") in setOf(null, "active") && it.str("line") != "haiku" &&
                    it.optJSONObject("capabilities")?.optJSONObject("effort")?.optJSONObject("low")?.optBoolean("supported") == true
            }.map { Offer(it.optString("id"), it.optString("display_name"), it.optString("created_at").take(10).replace("-", "").toDoubleOrNull() ?: 0.0) }
            GEMINI -> reply.optJSONArray("models").objects().filter {
                it.optBoolean("thinking") && it.optJSONArray("supportedGenerationMethods")?.toString().orEmpty().contains("\"generateContent\"")
            }.map { Offer(it.optString("name").removePrefix("models/"), it.optString("displayName"), 0.0) }
                .filter { it.id.startsWith("gemini-") && it.id.split('-').none(NOT_GEMINI::contains) }
                .map { Offer(it.id, it.name, GEMINI_AGE.find(it.id)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.MAX_VALUE) }
            else -> reply.optJSONArray("data").objects().filter { it.str("shutdown_date") == null && GPT.matches(it.optString("id")) }
                .sortedByDescending { it.optLong("created") }
                .map { Offer(it.optString("id"), gptName(it.optString("id")), it.optDouble("created", 0.0)) }
        }
        val known = MODELS.mapTo(HashSet()) { it.id }
        val oldest = offers.filter { it.id in known }.minOfOrNull { it.age } ?: 0.0
        return offers.filter { it.id !in known && it.age >= oldest && ID.matches(it.id) }
            .map { Model(provider, it.id, it.name.ifBlank { it.id }, null) }
    }
    private val ID = Regex("[a-z0-9.-]+") // it goes into Gemini's URL
    private val GEMINI_AGE = Regex("^gemini-([0-9]+(?:\\.[0-9]+)?)")
    private val NOT_GEMINI = setOf("lite", "image", "banana", "tts", "audio", "live", "robotics", "computer", "customtools", "latest")
    private val GPT = Regex("gpt-[0-9]+(\\.[0-9]+)?(-(?!(luna|mini|nano|pro|codex|cyber)$)[a-z]+)?")

    /** gpt-6.3-astra as OpenAI writes it: GPT-6.3 Astra. */
    private fun gptName(id: String) = id.split('-').drop(1).joinToString(" ", "GPT-") { word -> word.replaceFirstChar { it.uppercase() } }

    /** Cues a part: enough of the scene to keep voices consistent, small enough to answer in a minute. */
    private const val PART = 100
    private const val PARALLEL = 4
    /** Lines shown around a part, untranslated, for the scene it starts and ends in. */
    private const val BEFORE = 6
    private const val AFTER = 3
    /** A part's Persian is some 5k tokens; room for that, the thinking, and a long-winded answer. */
    private const val MAX_OUT = 16_000

    /** A cue: when it shows and hides (ms), and what it says. */
    class Line(val start: Long, val end: Long, val text: String)

    /** What plays, so the model knows who speaks and how: the names, the year, the episode, the story. */
    class About(val title: String, val persianTitle: String?, val year: Int?, val episode: String?, val plot: String?)

    /** Why a provider said no, for the player to say what to do. */
    enum class Why { KEY, QUOTA, REGION, BLOCKED, MODEL, DOWN }

    class Refused(val provider: String, val why: Why) : IOException("$provider refused: $why")

    /** Nothing in English to translate from: none in the file, none found on the subtitle sites. */
    class NoSource : IOException("no English subtitle")

    /** Too fast or too busy: worth a wait ([after] ms, when the provider says), else [why] in the end. */
    private class Busy(val after: Long?, val why: Why) : IOException("busy")

    /** What a provider wrote, and whether it says it [finished]: anything but its own word for that, or no word, is no. */
    private class Answer(val text: String, val finished: Boolean)

    /** Long: a part takes the model up to a minute or two to write. TranslateChecks answers in the providers' place. */
    internal var client = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).connectTimeout(10, TimeUnit.SECONDS).readTimeout(150, TimeUnit.SECONDS).callTimeout(200, TimeUnit.SECONDS).build()
    private val JSON_TYPE = "application/json".toMediaType()

    /**
     * Cues as the player parsed them, one [Line] each. Media3 hands over a VTT or SSA file cut where
     * any cue starts or ends, so a line held across a cut comes back once, whole; styling (italics,
     * positions) is already gone from the text.
     */
    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    fun lines(cues: List<CuesWithTiming>): List<Line> {
        val out = ArrayList<Line>()
        for (c in cues.sortedBy { it.startTimeUs }) {
            val text = c.cues.mapNotNull { it.text?.toString()?.trim()?.takeIf(String::isNotEmpty) }.joinToString("\n")
            if (text.isEmpty() || c.startTimeUs == C.TIME_UNSET) continue
            val start = c.startTimeUs / 1000
            val end = if (c.durationUs == C.TIME_UNSET) start + 3_000 else c.endTimeUs / 1000
            val last = out.lastOrNull()
            if (last != null && last.text == text && start <= last.end) out[out.lastIndex] = Line(last.start, maxOf(last.end, end), text)
            else out += Line(start, end, text)
        }
        return out
    }

    private val saving = Mutex()

    /** [lines] in the language [to], as a file kept in [cache]: made again, it costs nothing. */
    suspend fun subtitle(cache: File, work: File, model: Model, lines: List<Line>, about: About,
                         key: String = model.provider.key, previousCache: File? = null, to: String = "fa", progress: (Float) -> Unit = {}): File = saving.withLock {
        val (output, batches) = withContext(Dispatchers.IO) {
            // Persian's names say nothing of the language: those already on disk stay good.
            val input = model.id + (if (to == "fa") "" else to) + srt(lines, lines.map { it.text })
            val legacy = File(cache, "${model.provider.id}-${input.hashCode().toUInt()}.srt")
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray()).joinToString("") { "%02x".format(it) }
            val name = "${model.provider.id}-$digest"
            val target = File(cache, "$name.srt")
            if (!target.isFile && previousCache != null) {
                val old = listOf(File(previousCache, target.name), File(previousCache, legacy.name))
                    .firstOrNull { it.isFile && it.length() > 0 }
                if (old != null) writeWhole(target, old.readText())
            }
            (legacy.takeIf { it.isFile && it.length() > 0 } ?: target) to File(work, "v1-$name")
        }
        if (withContext(Dispatchers.IO) { output.isFile && output.length() > 0 }) {
            withContext(Dispatchers.IO) { batches.deleteRecursively() }
            return@withLock output
        }
        val translated = translate(model, lines, about, key, batches, to, progress)
        withContext(Dispatchers.IO) {
            writeWhole(output, srt(lines, translated))
            batches.deleteRecursively()
        }
        output
    }

    private fun writeWhole(file: File, text: String) {
        val dir = file.parentFile!!
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create subtitle directory")
        val temp = File(dir, "${file.name}.part")
        temp.writeText(text)
        if (!temp.renameTo(file)) throw IOException("Cannot save subtitle")
    }

    private fun saved(file: File, count: Int): List<String>? {
        if (!file.isFile) return null
        return try {
            val values = JSONArray(file.readText())
            if (values.length() != count) return null
            List(count) { (values.opt(it) as? String)?.takeIf(String::isNotBlank) ?: return null }
        } catch (_: org.json.JSONException) {
            null
        }
    }

    suspend fun translate(model: Model, lines: List<Line>, about: About, key: String = model.provider.key,
                          batches: File? = null, to: String = "fa", progress: (Float) -> Unit = {}): List<String> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        val done = AtomicInteger()
        lines.indices.chunked(PART).map { indices ->
            async {
                gate.withPermit {
                    val file = batches?.let { File(it, "${indices.first()}.json") }
                    val previous = file?.let { withContext(Dispatchers.IO) { saved(it, indices.size) } }
                    previous ?: part(model, key, lines, indices, about, to).also { texts ->
                        if (file != null) withContext(NonCancellable + Dispatchers.IO) { writeWhole(file, JSONArray(texts).toString()) }
                    }
                }.also {
                    currentCoroutineContext().ensureActive()
                    progress(done.addAndGet(indices.size).toFloat() / lines.size)
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun part(model: Model, key: String, lines: List<Line>, part: List<Int>, about: About, to: String): List<String> {
        val system = if (to == "fa") SYSTEM else system(to)
        val got = HashMap<Int, String>()
        var finished = false
        repeat(2) {
            val wanted = part.filter { it !in got }
            if (wanted.isNotEmpty()) {
                val answer = ask(model, key, system, prompt(lines, wanted, about))
                finished = answer.finished
                got += parse(answer.text, wanted.mapTo(HashSet()) { it + 1 }).mapKeys { it.key - 1 }
            }
        }
        // A truncated response must not checkpoint an unfinished batch as paid and complete, nor must
        // one that says it finished and left out more than the odd cue.
        val missing = part.size - got.size
        if (missing > 0 && (!finished || missing > maxOf(1, part.size / 20))) throw Refused(model.provider.id, Why.DOWN)
        return part.map { i -> got[i]?.let { if (to == "fa") polish(it) else it } ?: lines[i].text }
    }

    /** The cues [wanted] (indexes into [lines]) as "#n" blocks, between the lines around them and after what plays. */
    internal fun prompt(lines: List<Line>, wanted: List<Int>, about: About): String = buildString {
        append("Title: ").append(about.title)
        about.persianTitle?.let { append(" («").append(it).append("»)") }
        about.year?.let { append(", ").append(it) }
        about.episode?.let { append(", ").append(it) }
        append('\n')
        about.plot?.let { append("Story: ").append(it).append('\n') }
        val before = lines.subList((wanted.first() - BEFORE).coerceAtLeast(0), wanted.first())
        if (before.isNotEmpty()) append("\nBefore:\n").append(before.joinToString("\n") { it.text }).append('\n')
        append("\nTranslate:\n")
        for (i in wanted) append('#').append(i + 1).append('\n').append(lines[i].text).append('\n')
        val after = lines.subList((wanted.last() + 1).coerceAtMost(lines.size), (wanted.last() + 1 + AFTER).coerceAtMost(lines.size))
        if (after.isNotEmpty()) append("\nAfter:\n").append(after.joinToString("\n") { it.text }).append('\n')
    }

    /**
     * The answer's cues by number: each "#n" line, or "#n: text" on one, and the lines under it up to
     * the next. Fences and blank lines go; a number the model wrote in Persian digits still counts.
     * With [wanted], a "#n" that was not asked for is a cue's own line (a song's «# ۹۹ بادکنک قرمز #»),
     * not a marker.
     */
    internal fun parse(reply: String, wanted: Set<Int>? = null): Map<Int, String> {
        val out = HashMap<Int, String>()
        var id: Int? = null
        val text = ArrayList<String>()
        fun flush() {
            id?.let { n -> text.joinToString("\n").trim().takeIf { it.isNotEmpty() }?.let { out[n] = it } }
            text.clear()
        }
        for (raw in reply.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("```")) continue
            val marker = MARKER.matchEntire(line)
            val number = marker?.groupValues?.get(1)?.map { if (it in '۰'..'۹') '0' + (it - '۰') else it }?.joinToString("")?.toIntOrNull()
            if (marker != null && number != null && (wanted == null || number in wanted)) {
                flush()
                id = number
                marker.groupValues[2].takeIf { it.isNotEmpty() }?.let(text::add)
            } else if (id != null) text += line
        }
        flush()
        return out
    }
    private val MARKER = Regex("#\\s*([0-9۰-۹]+)\\s*[:.)\\-]?\\s*(.*)")

    /** Persian letters and marks where a model slips into Arabic or Latin ones: ي ك ? , ; (not a number's comma). */
    internal fun polish(text: String) = text.replace('ي', 'ی').replace('ى', 'ی').replace('ك', 'ک')
        .replace('?', '؟').replace(';', '؛').replace(Regex("(?<![0-9۰-۹]),|,(?![0-9۰-۹])"), "،")

    /** [lines] with [texts] in their place, as SubRip. */
    fun srt(lines: List<Line>, texts: List<String>): String = buildString {
        lines.forEachIndexed { i, line ->
            append(i + 1).append('\n').append(time(line.start)).append(" --> ").append(time(line.end)).append('\n')
            append(texts[i]).append("\n\n")
        }
    }

    private fun time(ms: Long) = String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

    /** One part's answer, waiting out a provider that is too busy or too fast for us (three times, up to a minute). */
    private suspend fun ask(model: Model, key: String, system: String, prompt: String): Answer {
        var wait = 5_000L
        repeat(3) {
            try {
                return call(model, key, system, prompt)
            } catch (e: Busy) {
                delay((e.after ?: wait).coerceAtMost(60_000))
            }
            wait *= 3
        }
        return try {
            call(model, key, system, prompt)
        } catch (e: Busy) {
            throw Refused(model.provider.id, e.why)
        }
    }

    private suspend fun call(model: Model, key: String, system: String, prompt: String): Answer = when (model.provider) {
        GEMINI -> gemini(model, key, system, prompt)
        CLAUDE -> claude(model, key, system, prompt)
        else -> openAi(model, key, system, prompt)
    }

    private suspend fun gemini(model: Model, key: String, system: String, prompt: String): Answer {
        fun text(value: String) = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", value)))
        val body = JSONObject()
            .put("systemInstruction", text(system))
            .put("contents", JSONArray().put(text(prompt).put("role", "user")))
            .put("generationConfig", JSONObject().put("maxOutputTokens", MAX_OUT).put("thinkingConfig", JSONObject().put("thinkingLevel", "low")))
            // Films have violence, sex and slurs in them; a translation must carry them, not stop at them.
            .put("safetySettings", JSONArray(listOf("HARASSMENT", "HATE_SPEECH", "SEXUALLY_EXPLICIT", "DANGEROUS_CONTENT").map {
                JSONObject().put("category", "HARM_CATEGORY_$it").put("threshold", "BLOCK_NONE")
            }))
        val reply = post(model.provider, "https://generativelanguage.googleapis.com/v1beta/models/${model.id}:generateContent", body, "x-goog-api-key" to key)
        if (reply.optJSONObject("promptFeedback")?.str("blockReason") != null) throw Refused(model.provider.id, Why.BLOCKED)
        val candidate = reply.optJSONArray("candidates")?.optJSONObject(0) ?: throw Refused(model.provider.id, Why.DOWN)
        val text = candidate.optJSONObject("content")?.optJSONArray("parts").objects().filter { !it.optBoolean("thought") }.joinToString("") { it.optString("text") }
        if (text.isBlank() && candidate.str("finishReason") in setOf("SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION")) throw Refused(model.provider.id, Why.BLOCKED)
        return Answer(text, candidate.str("finishReason") == "STOP")
    }

    private suspend fun claude(model: Model, key: String, system: String, prompt: String): Answer {
        val body = JSONObject()
            .put("model", model.id)
            .put("max_tokens", MAX_OUT)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .put("output_config", JSONObject().put("effort", "low"))
            .put("fallbacks", "default")
        val reply = post(model.provider, "https://api.anthropic.com/v1/messages", body,
            "x-api-key" to key, "anthropic-version" to "2023-06-01", "anthropic-beta" to "server-side-fallback-2026-07-01")
        if (reply.str("stop_reason") == "refusal") throw Refused(model.provider.id, Why.BLOCKED)
        val text = reply.optJSONArray("content").objects().filter { it.str("type") == "text" }.joinToString("") { it.optString("text") }
        return Answer(text, reply.str("stop_reason") in setOf("end_turn", "stop_sequence"))
    }

    private suspend fun openAi(model: Model, key: String, system: String, prompt: String): Answer {
        val body = JSONObject()
            .put("model", model.id)
            .put("instructions", system)
            .put("input", prompt)
            .put("reasoning", JSONObject().put("effort", "low"))
            .put("max_output_tokens", MAX_OUT)
        val reply = post(model.provider, "https://api.openai.com/v1/responses", body, "Authorization" to "Bearer $key")
        val parts = reply.optJSONArray("output").objects().filter { it.str("type") == "message" }.flatMap { it.optJSONArray("content").objects() }
        val text = parts.filter { it.str("type") == "output_text" }.joinToString("") { it.optString("text") }
        if (text.isBlank() && parts.any { it.str("type") == "refusal" }) throw Refused(model.provider.id, Why.BLOCKED)
        return Answer(text, reply.str("status") == "completed")
    }

    /** The answer, or why not: [Refused] for what waiting won't change, [Busy] for what it may. */
    private suspend fun post(provider: Provider, url: String, body: JSONObject, vararg headers: Pair<String, String>): JSONObject {
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(JSON_TYPE))
            .apply { for ((name, value) in headers) header(name, value) }
            .header("User-Agent", "30namaTV v${BuildConfig.VERSION_NAME}")
            .build()
        return Api.run { client.newCall(request).readAnswer { response ->
            val text = response.body?.string().orEmpty()
            val code = response.code
            when {
                response.isSuccessful -> runCatching { JSONObject(text) }.getOrElse { throw Refused(provider.id, Why.DOWN) }
                REGION.containsMatchIn(text) -> throw Refused(provider.id, Why.REGION)
                code == 401 || code == 403 || "API_KEY_INVALID" in text -> throw Refused(provider.id, Why.KEY)
                code == 402 || "insufficient_quota" in text || "credit balance" in text -> throw Refused(provider.id, Why.QUOTA)
                code == 429 -> throw Busy(retryAfter(response.header("Retry-After"), text), Why.QUOTA)
                code >= 500 -> throw Busy(retryAfter(response.header("Retry-After"), text), Why.DOWN)
                // The request is the same for all of a provider's models: one it won't take is the model's doing.
                code == 400 || code == 404 -> throw Refused(provider.id, Why.MODEL)
                else -> throw Refused(provider.id, Why.DOWN)
            }
        } }
    }

    /** Seen from Iran: Gemini's "User location is not supported", OpenAI's unsupported_country_region_territory. */
    private val REGION = Regex("(?i)location is not supported|unsupported_country|not available in your (country|region)")

    private fun retryAfter(header: String?, body: String): Long? =
        (header?.toDoubleOrNull() ?: Regex("\"retryDelay\"\\s*:\\s*\"([0-9.]+)s\"").find(body)?.groupValues?.get(1)?.toDoubleOrNull())?.let { (it * 1000).toLong() }

    /** A provider's list of models: what tries a key, and what [load] reads. */
    private fun list(provider: Provider, key: String): Request = when (provider) {
        GEMINI -> Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000").header("x-goog-api-key", key)
        CLAUDE -> Request.Builder().url("https://api.anthropic.com/v1/models?limit=1000").header("x-api-key", key).header("anthropic-version", "2023-06-01")
        else -> Request.Builder().url("https://api.openai.com/v1/models").header("Authorization", "Bearer $key")
    }.header("User-Agent", "30namaTV v${BuildConfig.VERSION_NAME}").build()

    // Gemini's 400 is a key it does not know (API_KEY_INVALID) and also a viewer in Iran with the
    // VPN off ("User location is not supported"): that one is Gemini out of reach, not a bad key.
    suspend fun checkGemini(key: String) = Subtitles.check(list(GEMINI, key), 400, 401, unreachable = REGION)

    suspend fun checkClaude(key: String) = Subtitles.check(list(CLAUDE, key), 401)

    suspend fun checkOpenAi(key: String) = Subtitles.check(list(OPENAI, key), 401)

    /** [SYSTEM]'s rules for any other language, by name: without its Persian spelling, examples and customs. */
    // ponytail: one set for all; give a language its own, as Persian has, if its subtitles read poorly.
    internal fun system(language: String): String {
        val name = Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH)
        return """
            You are an experienced $name subtitle translator. You turn English film and TV subtitles into $name subtitles that read as if a skilled translator wrote them for native speakers.

            Each cue arrives as a line "#n" followed by its English text. Translate every cue under "Translate:". The lines under "Before:" and "After:" are the neighbouring dialogue, there only so you can follow the scene: do not translate them.

            Reply with every cue under "Translate:", in the same order, each as its "#n" line followed by its $name text, and nothing else: no notes, no English, no cue left out, no two cues merged into one.

            How the $name reads:
            - Dialogue in natural spoken $name, as people talk, never stiff, bookish or word for word. Narration, letters, signs, on-screen text, news and formal speeches stay in written $name.
            - The viewer may be learning $name: prefer common, standard words that a speaker anywhere would understand to local slang, unless the character's voice needs it.
            - Translate what is meant, not the words, and exactly what is meant: add nothing, leave out nothing that matters, never turn a line's meaning around. Idioms and jokes become what a native speaker would say in that moment. Keep each speaker's tone and the weight of any swearing, never stars or dots.
            - Where $name has familiar and formal ways to address someone, settle on one for each pair of characters from how they first speak, and keep it for the rest of the scene unless their relationship changes on screen.
            - Subtitles are read in passing: at most two short lines (42 characters each, about 16 in Japanese or Korean), broken where a speaker would pause; a short line stays one line. When it runs long, say it more briefly. Each cue keeps to its own words: when a sentence runs across cues, split it so each cue matches what is being said while it shows.
            - Names as $name media write them, spelt the same way every time.
            - A cue whose lines start with "-" holds two speakers: keep one line each, each starting with "-".
            - Sounds and speaker labels such as [door slams] or (SIGHS) are translated in the same brackets. Song lines marked ♪ are translated simply, ♪ kept.
            - Keep "..." where the English trails off or is cut short. Use $name spelling, accents and punctuation throughout.
        """.trimIndent()
    }

    /**
     * How the three are told to write: as the best Persian subtitles read, speech in spoken Persian
     * spelt properly. Written once in English for all three; the examples carry the Persian.
     */
    private val SYSTEM = """
        You are an experienced Iranian subtitle translator. You turn English film and TV subtitles into Persian subtitles that read as if a skilled Iranian translator wrote them for viewers in Iran.

        Each cue arrives as a line "#n" followed by its English text. Translate every cue under "Translate:". The lines under "Before:" and "After:" are the neighbouring dialogue, there only so you can follow the scene: do not translate them.

        Reply with every cue under "Translate:", in the same order, each as its "#n" line followed by its Persian text, and nothing else: no notes, no English, no cue left out, no two cues merged into one.

        How the Persian reads:
        - Dialogue in natural spoken Persian, written the way good Persian subtitles write speech (محاوره): «نمی‌دونم کجا رفت.»، «اون رو بده به من.»، «داری چی کار می‌کنی؟». Never stiff, bookish or word for word: no «آیا» questions, no «می‌باشد», no «او» where people say «اون». Narration, letters, signs, on-screen text, news and formal speeches stay in written Persian.
        - Translate what is meant, not the words, and exactly what is meant: add nothing, leave out nothing that matters, never turn a line's meaning around. Idioms, jokes and slang become what an Iranian would say in that moment, never a word-for-word copy ("break a leg" is «موفق باشی», "sleep on it" is «روش فکر کن»). Keep each speaker's tone: rude stays rude, tender stays tender, curt stays curt. Swearing gets a natural Persian equivalent of similar weight (لعنتی، عوضی، آشغال، خفه شو), never stars or dots.
        - تو between friends, family, lovers, children and people fighting; شما to strangers, superiors, elders and in formal settings. Settle it for each pair of characters from how they first speak, and keep it both ways for the rest of the scene unless their relationship changes on screen.
        - Subtitles are read in passing: at most two lines of no more than 42 characters each, broken where a speaker would pause; a short line stays one line. When the Persian runs long, say it more briefly. Drop filler ("well", "you know", "I mean") before dropping meaning. Each cue keeps to its own words: when a sentence runs across cues, split the Persian at a natural point so each cue matches what is being said while it shows.
        - Names of people and places in their usual Persian spelling (Michael مایکل، Sarah سارا، New York نیویورک), spelt the same way every time. Well-known brands, titles and acronyms as Persian media write them.
        - A cue whose lines start with "-" holds two speakers: keep one line each, each starting with "-".
        - Sounds and speaker labels such as [door slams] or (SIGHS) become short spoken Persian in the same brackets: [در به هم می‌خوره]. Song lines marked ♪ are translated simply, ♪ kept.
        - Keep "..." where the English trails off or is cut short.

        Persian spelling, which viewers notice at once:
        - A half-space (ZWNJ) wherever Persian takes one: می‌خوام، نمی‌دونی، کتاب‌ها، بزرگ‌تر، خونه‌ات.
        - Persian ی and ک, never Arabic ي or ك. Numbers in Persian digits: ۱۲، ۲۰۲۴.
        - Persian punctuation: ، ؛ ؟ and «» for quotes, with no space before them. No dash except a speaker's "-", no emoji.
        - Never write the ezafe as ـه: «کتابِ من» or «کتاب من», not «کتابه من». A final ـه stands only for است, as in «خوبه».
    """.trimIndent()
}
