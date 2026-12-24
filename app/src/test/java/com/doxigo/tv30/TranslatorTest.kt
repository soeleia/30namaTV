package com.doxigo.tv30

import androidx.media3.common.text.Cue
import androidx.media3.extractor.text.CuesWithTiming
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Test
import java.io.File

class TranslatorTest {
    private val about = Translator.About("Night Shift", "شیفت شب", 2024, "season 1, episode 3", "A mother finds out her son owes money to a gangster.")

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun reusesExistingTranslationAfterUpgrade() = runBlocking {
        val model = Translator.MODELS.first()
        val lines = listOf(Translator.Line(0, 1000, "hello"))
        val cache = temp.newFolder()
        val input = model.id + Translator.srt(lines, listOf("hello"))
        val legacy = File(cache, "${model.provider.id}-${input.hashCode().toUInt()}.srt")
        legacy.writeText(Translator.srt(lines, listOf("سلام")))
        assertEquals(legacy, Translator.subtitle(cache, temp.newFolder(), model, lines, about, "fixture") {
            error("Cached translation sent to the provider")
        })
    }

    @Test
    fun evictingTheOldCacheDoesNotLoseAPaidTranslation() = runBlocking {
        val model = Translator.MODELS.first()
        val lines = listOf(Translator.Line(0, 1000, "hello"))
        val previous = temp.newFolder()
        val files = temp.newFolder()
        val work = temp.newFolder()
        val input = model.id + Translator.srt(lines, listOf("hello"))
        val old = File(previous, "${model.provider.id}-${input.hashCode().toUInt()}.srt")
        val expected = Translator.srt(lines, listOf("سلام"))
        old.writeText(expected)
        val saved = Translator.subtitle(files, work, model, lines, about, "fixture", previous)
        assertEquals(files, saved.parentFile)
        assertTrue(old.delete())
        assertEquals(expected, Translator.subtitle(files, work, model, lines, about, "fixture").readText())
    }

    /** The second line's language: asked for by name, kept as it came, and never handed out as the Persian. */
    @Test
    fun anotherLanguage() {
        val model = Translator.MODELS.first { it.provider === Translator.CLAUDE }
        val lines = listOf(Translator.Line(0, 1000, "Where are you?"))
        val cache = temp.newFolder()
        val original = Translator.client
        val asked = ArrayList<String>()
        Translator.client = OkHttpClient.Builder().addInterceptor { chain ->
            val system = org.json.JSONObject(okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()).getString("system")
            asked += system
            val text = if ("Spanish" in system) "¿Dónde estás?" else "کجایی?"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"content":[{"type":"text","text":"#1\n$text"}]}""".toResponseBody()).build()
        }.build()
        try {
            fun made(to: String) = runBlocking { Translator.subtitle(cache, temp.newFolder(), model, lines, about, "fixture", to = to) }
            val spanish = made("es")
            assertTrue(spanish.readText().endsWith("\n¿Dónde estás?\n\n"))
            assertTrue(made("fa").readText().endsWith("\nکجایی؟\n\n")) // polished: its own question mark
            assertEquals(spanish, made("es"))
            assertEquals(2, asked.size)
            assertFalse("Persian" in asked[0])
        } finally {
            Translator.client = original
        }
    }

    @Test
    fun timeoutDoesNotReplayAPaidRequest() {
        val model = Translator.MODELS.first()
        val original = Translator.client
        var calls = 0
        Translator.client = original.newBuilder().addInterceptor {
            calls++
            throw java.net.SocketTimeoutException("Ambiguous provider response")
        }.build()
        try {
            org.junit.Assert.assertThrows(java.net.SocketTimeoutException::class.java) {
                runBlocking { Translator.translate(model, listOf(Translator.Line(0, 1000, "hello")), about, "fixture") }
            }
            assertEquals(1, calls)
        } finally {
            Translator.client = original
        }
    }

    @Test
    fun incompleteReplyNeverBecomesASavedTranslation() {
        val model = Translator.MODELS.first { it.provider === Translator.CLAUDE }
        val lines = listOf(Translator.Line(0, 1000, "hello"), Translator.Line(1000, 2000, "goodbye"))
        val cache = temp.newFolder()
        val work = temp.newFolder()
        val original = Translator.client
        var calls = 0
        Translator.client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"content":[{"type":"text","text":"#1\nسلام"}]}""".toResponseBody()).build()
        }.build()
        try {
            org.junit.Assert.assertThrows(Translator.Refused::class.java) {
                runBlocking { Translator.subtitle(cache, work, model, lines, about, "fixture") }
            }
            assertEquals(2, calls)
            assertFalse((cache.walk() + work.walk()).any { it.isFile })
        } finally {
            Translator.client = original
        }
    }

    /** Each provider, its word for an answer it finished, and its word for one that ran out of room. */
    private val endings = listOf(
        Triple(Translator.CLAUDE, "end_turn", "max_tokens"),
        Triple(Translator.GEMINI, "STOP", "MAX_TOKENS"),
        Triple(Translator.OPENAI, "completed", "incomplete"),
    )

    /** [provider]'s answer for cues 1 to [count], whatever was asked, with [ending] as how it says it stopped. */
    private fun answer(provider: Translator.Provider, count: Int, ending: String): String {
        val text = org.json.JSONObject.quote((1..count).joinToString("\n") { "#$it\nسلام" })
        return when (provider) {
            Translator.CLAUDE -> """{"stop_reason":"$ending","content":[{"type":"text","text":$text}]}"""
            Translator.GEMINI -> """{"candidates":[{"finishReason":"$ending","content":{"parts":[{"text":$text}]}}]}"""
            else -> """{"status":"$ending","output":[{"type":"message","content":[{"type":"output_text","text":$text}]}]}"""
        }
    }

    /** Runs [body] with every request answered by [reply]; returns how many there were. */
    private fun requests(reply: String, body: () -> Unit): Int {
        val original = Translator.client
        var calls = 0
        Translator.client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(reply.toResponseBody()).build()
        }.build()
        try { body() } finally { Translator.client = original }
        return calls
    }

    @Test
    fun aCueLeftOutTwiceKeepsItsEnglish() {
        val lines = listOf(Translator.Line(0, 1000, "hello"), Translator.Line(1000, 2000, "goodbye, then?"))
        val expected = listOf("سلام", "goodbye, then?") // as it came: Persian punctuation is for Persian
        for ((provider, finished) in endings) {
            val model = Translator.MODELS.first { it.provider === provider }
            val work = temp.newFolder()
            val calls = requests(answer(provider, 1, finished)) {
                runBlocking {
                    assertEquals(expected, Translator.translate(model, lines, about, "fixture", work))
                    // The part was paid for and is kept: it is not sent a third time.
                    assertEquals(expected, Translator.translate(model, lines, about, "fixture", work))
                }
            }
            assertEquals(provider.id, 2, calls)
            requests(answer(provider, 1, finished)) {
                val saved = runBlocking { Translator.subtitle(temp.newFolder(), temp.newFolder(), model, lines, about, "fixture") }
                assertEquals(Translator.srt(lines, expected), saved.readText())
            }
        }
    }

    @Test
    fun anAnswerCutShortOrFullOfHolesIsNeverSaved() {
        val lines = (1..100).map { Translator.Line(it * 1000L, it * 1000L + 900, "line $it") }
        for ((provider, finished, cutShort) in endings) {
            val model = Translator.MODELS.first { it.provider === provider }
            // Five cues of a hundred may be missing, but not six, and not one from an answer cut short.
            requests(answer(provider, 95, finished)) {
                val texts = runBlocking { Translator.translate(model, lines, about, "fixture") }
                assertEquals(List(95) { "سلام" } + lines.drop(95).map { it.text }, texts)
            }
            for (reply in listOf(answer(provider, 94, finished), answer(provider, 99, cutShort))) {
                val cache = temp.newFolder()
                val work = temp.newFolder()
                val calls = requests(reply) {
                    val refused = org.junit.Assert.assertThrows(Translator.Refused::class.java) {
                        runBlocking { Translator.subtitle(cache, work, model, lines, about, "fixture") }
                    }
                    assertEquals(Translator.Why.DOWN, refused.why)
                }
                assertEquals(provider.id, 2, calls)
                assertFalse(provider.id, (cache.walk() + work.walk()).any { it.isFile })
            }
        }
    }

    @Test
    fun reply() {
        val reply = """
            ```
            #1
            سلام.

            #2: خوبی؟
            #۳
            - کجایی؟
            - خونه.
            #4
            #5
            باشه.
            ```
        """.trimIndent()
        // Persian digits in a marker still count; an empty cue (#4) is no answer, so it is asked again.
        assertEquals(mapOf(1 to "سلام.", 2 to "خوبی؟", 3 to "- کجایی؟\n- خونه.", 5 to "باشه."), Translator.parse(reply))
    }

    @Test
    fun aLineThatLooksLikeAMarker() {
        // A song's line starting "# 99": no marker when 99 was not asked for, so cue 2 keeps both its lines.
        val reply = "#1\nسلام.\n#2\n# ۹۹ بادکنک قرمز #\nدر آسمان\n#3\nخداحافظ."
        assertEquals(mapOf(1 to "سلام.", 2 to "# ۹۹ بادکنک قرمز #\nدر آسمان", 3 to "خداحافظ."), Translator.parse(reply, setOf(1, 2, 3)))
        // A number no Int holds is text too, not a crash that fails the whole film.
        assertEquals(mapOf(1 to "سلام.\n#12345678901234"), Translator.parse("#1\nسلام.\n#12345678901234", setOf(1)))
    }

    @Test
    fun prompt() {
        val lines = (1..20).map { Translator.Line(it * 1000L, it * 1000L + 900, "line $it") }
        val prompt = Translator.prompt(lines, listOf(9, 10, 11), about)
        assertTrue(prompt.startsWith("Title: Night Shift («شیفت شب»), 2024, season 1, episode 3\nStory: A mother"))
        // Six lines of scene before, three after, and only the wanted ones numbered.
        assertTrue("\nBefore:\nline 4\nline 5\nline 6\nline 7\nline 8\nline 9\n" in prompt)
        assertTrue("\nTranslate:\n#10\nline 10\n#11\nline 11\n#12\nline 12\n" in prompt)
        assertTrue(prompt.endsWith("\nAfter:\nline 13\nline 14\nline 15\n"))
        assertFalse("#9" in prompt)
        // The first cue has no scene before it, the last none after.
        val edges = Translator.prompt(lines, listOf(0, 19), Translator.About("X", null, null, null, null))
        assertEquals("Title: X\n\nTranslate:\n#1\nline 1\n#20\nline 20\n", edges)
    }

    @Test
    fun choice() {
        val claude = { provider: Translator.Provider -> provider === Translator.CLAUDE }
        assertEquals("claude-opus-5-5", Translator.choose("", claude)?.id) // nothing picked: the keyed provider's best
        assertEquals("claude-sonnet-5-5", Translator.choose("claude-sonnet-5-5", claude)?.id)
        assertEquals("claude-opus-5-6", Translator.choose("claude-opus-5-6", claude)?.id)
        assertEquals("gemini-4-neon", Translator.choose("gemini-4-neon", { it === Translator.GEMINI })?.id)
        assertEquals("gemini-3.8-flash", Translator.choose("", { it === Translator.GEMINI })?.id) // a free key's default stays a free model
        assertEquals("claude-opus-5-5", Translator.choose("gemini-3.8-flash", claude)?.id) // picked, but no Gemini key
        assertEquals("gpt-6.1-sol", Translator.choose("", { it === Translator.OPENAI || it === Translator.GEMINI })?.id) // OpenAI ahead of Gemini
        assertEquals(null, Translator.choose("claude-opus-5-5", { false }))
        // One the provider's own list brought can be picked, and never leads without a pick.
        val all = Translator.MODELS + Translator.Model(Translator.CLAUDE, "claude-opus-6", "Claude Opus 6", null)
        assertEquals("claude-opus-6", Translator.choose("claude-opus-6", claude, all)?.id)
        assertEquals("claude-opus-5-5", Translator.choose("", claude, all)?.id)
    }

    /** What a provider's list adds: new models that write text, not the known, the old, the small or the special. */
    @Test
    fun offered() = runBlocking {
        fun claude(id: String, line: String, made: String, low: Boolean = true, stage: String = "active") =
            """{"id":"$id","display_name":"Name of $id","line":"$line","created_at":"${made}T00:00:00Z","lifecycle":"$stage","capabilities":{"effort":{"supported":$low,"low":{"supported":$low}}}}"""
        fun gemini(id: String, thinking: Boolean = true, method: String = "generateContent") =
            """{"name":"models/$id","displayName":"Name of $id","thinking":$thinking,"supportedGenerationMethods":["$method","countTokens"]}"""
        fun gpt(id: String, created: Int, shutdown: String = "null") = """{"id":"$id","object":"model","created":$created,"shutdown_date":$shutdown}"""
        val replies = mapOf(
            "api.anthropic.com" to """{"data":[${listOf(
                claude("claude-opus-6", "opus", "2027-02-01"), claude("claude-opus-5-6", "opus", "2026-12-21"),
                claude("claude-haiku-6", "haiku", "2027-01-10"), claude("claude-plain-6", "opus", "2027-01-10", low = false),
                claude("claude-opus-5-5", "opus", "2026-09-21"), claude("claude-opus-5", "opus", "2026-06-01"),
                claude("claude-gone-6", "opus", "2027-01-10", stage = "deprecated")).joinToString()}]}""",
            "generativelanguage.googleapis.com" to """{"models":[${listOf(
                gemini("gemini-3.1-pro-preview"), gemini("gemini-3.8-flash"), gemini("gemini-4-neon"), gemini("gemini-5-pro"), gemini("gemini-xenon"),
                gemini("gemini-5-flash-lite"), gemini("gemini-5-flash-image"), gemini("gemini-nano-banana-3"), gemini("gemini-flash-latest"),
                gemini("gemini-5-live", method = "bidiGenerateContent"), gemini("gemini-embedding-3", thinking = false), gemini("gemma-5")).joinToString()}]}""",
            "api.openai.com" to """{"data":[${listOf(
                gpt("gpt-5.5", 10), gpt("gpt-6-astra", 20), gpt("gpt-6.1-sol", 30), gpt("gpt-7-astra", 50), gpt("gpt-7", 60), gpt("gpt-7-luna", 60),
                gpt("gpt-7-astra-2027-01-01", 50), gpt("gpt-7-codex", 60), gpt("gpt-image-3", 60), gpt("gpt-realtime-3", 60), gpt("gpt-4o", 60),
                gpt("gpt-6.5-sol", 40, "\"2027-03-01\""), gpt("ft:gpt-7:mine", 70)).joinToString()}]}""",
        )
        val original = Translator.client
        var code = 200
        Translator.client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(replies.getValue(chain.request().url.host).toResponseBody()).build()
        }.build()
        try {
            suspend fun ids(provider: Translator.Provider) = Translator.offered(provider, "fixture")?.map { it.id }
            assertEquals(listOf("claude-opus-6"), ids(Translator.CLAUDE))
            assertEquals(listOf("gemini-5-pro", "gemini-xenon"), ids(Translator.GEMINI))
            assertEquals(listOf("gpt-7", "gpt-7-astra"), ids(Translator.OPENAI))
            assertEquals(listOf("GPT-7", "GPT-7 Astra"), Translator.offered(Translator.OPENAI, "fixture")?.map { it.name })
            assertEquals(null, Translator.offered(Translator.CLAUDE, "fixture")?.single()?.cents)
            code = 401
            assertEquals(null, ids(Translator.CLAUDE)) // it won't say: what it last said is kept
        } finally {
            Translator.client = original
        }
    }

    /** A model that won't take the request is the model's fault, not a service that is down. */
    @Test
    fun wrongModel() {
        val original = Translator.client
        Translator.client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("")
                .body("""{"error":{"message":"model not found"}}""".toResponseBody()).build()
        }.build()
        try {
            val refused = org.junit.Assert.assertThrows(Translator.Refused::class.java) {
                runBlocking { Translator.translate(Translator.MODELS.first(), listOf(Translator.Line(0, 1000, "hello")), about, "fixture") }
            }
            assertEquals(Translator.Why.MODEL, refused.why)
        } finally {
            Translator.client = original
        }
    }

    @Test
    fun polish() {
        assertEquals("چی شد؟ باشه، بریم؛ ۱,۰۰۰ تومن.", Translator.polish("چی شد? باشه, بریم; ۱,۰۰۰ تومن."))
        assertEquals("یک کتاب", Translator.polish("يک كتاب"))
    }

    @Test
    fun srt() {
        val lines = listOf(Translator.Line(1_000, 2_500, "Hi."), Translator.Line(3_723_456, 3_725_000, "- Who?\n- Me."))
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,500\nسلام.\n\n2\n01:02:03,456 --> 01:02:05,000\n- کی؟\n- من.\n\n",
            Translator.srt(lines, listOf("سلام.", "- کی؟\n- من.")),
        )
    }

    @Test
    fun cuts() {
        fun at(start: Long, end: Long, vararg texts: String) =
            CuesWithTiming(texts.map { Cue.Builder().setText(it).build() }, start * 1000, (end - start) * 1000)
        // A VTT line held across a cut comes back whole; an empty or text-less stretch is no cue.
        val lines = Translator.lines(listOf(at(4_000, 5_000, "Next."), at(1_000, 2_000, "Hold on."), at(2_000, 3_000, "Hold on."), at(3_000, 3_500)))
        assertEquals(listOf("Hold on." to (1_000L to 3_000L), "Next." to (4_000L to 5_000L)), lines.map { it.text to (it.start to it.end) })
    }

    /**
     * The real thing, for a person to read: the sample scene through every model of each provider whose
     * key is in the environment (ANTHROPIC_KEY, OPENAI_KEY, GEMINI_KEY), each written to
     * build/translator-live/<model>.srt. Skipped without one, so no build spends anyone's credit.
     */
    @Test
    fun live() = runBlocking {
        val lines = sample(javaClass.getResource("/translator/sample.srt")!!.readText())
        val keys = listOf(Translator.CLAUDE to "ANTHROPIC_KEY", Translator.OPENAI to "OPENAI_KEY", Translator.GEMINI to "GEMINI_KEY")
            .mapNotNull { (provider, name) -> System.getenv(name)?.takeIf(String::isNotBlank)?.let { provider to it } }.toMap()
        assumeTrue("no translator key in the environment", keys.isNotEmpty())
        for (model in Translator.MODELS) {
            val key = keys[model.provider] ?: continue
            val started = System.currentTimeMillis()
            val persian = Translator.translate(model, lines, about, key)
            File("build/translator-live/${model.id}.srt").apply { parentFile!!.mkdirs() }.writeText(Translator.srt(lines, persian))
            println("${model.name}: ${lines.size} cues in ${(System.currentTimeMillis() - started) / 1000} s")
            persian.forEachIndexed { i, text ->
                assertTrue("${model.name} #${i + 1} still English: $text", text.any { it in 'آ'..'ی' })
                assertFalse("${model.name} #${i + 1} Arabic letters: $text", text.any { it == 'ي' || it == 'ك' })
            }
        }
    }

    /** SubRip as the player reads it: each cue's times and its text, tags gone. */
    private fun sample(srt: String) = srt.trim().split(Regex("\\n\\s*\\n")).map { block ->
        val rows = block.lines()
        val (start, end) = rows[1].split(" --> ").map { time ->
            val (h, m, s, ms) = time.trim().split(':', ',').map(String::toLong)
            ((h * 60 + m) * 60 + s) * 1000 + ms
        }
        Translator.Line(start, end, rows.drop(2).joinToString("\n").replace(Regex("<[^>]+>"), ""))
    }
}
