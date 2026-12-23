package com.doxigo.tv30

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.SystemClock
import android.webkit.WebSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.net.ProtocolException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException

/**
 * The protocol the official 30tv app speaks (its bundled "SDK"): every call is
 * `POST {host}/action/{name}` with a form body and a handful of `c-*` headers, answered with
 * `{success, result}`. The app races anonymous
 * probes against the two trusted regional API endpoints.
 */
object Api {
    // The official app ships one key per platform; this is the one it sends as ANDROIDTV.
    private const val API_KEY = "VdapnkLG9EHsSmF8yeKcb4253RAuN6YX"
    private const val SDK_VERSION = "1.0.0"
    private val HOSTS = listOf("https://world.hana-api.com/api/v2", "https://ir.kazem-api.com/api/v2")

    internal fun trustedEndpoint(saved: String?) = saved?.takeIf { it in HOSTS } ?: HOSTS.first()

    internal fun sameOrigin(from: HttpUrl, to: HttpUrl) =
        from.scheme == to.scheme && from.host == to.host && from.port == to.port

    lateinit var http: OkHttpClient
        private set
    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context
    private val discovery = Discovery()

    /** For fire-and-forget calls that must outlive the screen that made them (progress reports). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private set
    @Volatile var sessionId = 0L
        private set
    private lateinit var secrets: SecretStore
    @Volatile var accountId: String? = null
        private set

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = appContext.getSharedPreferences("api", Context.MODE_PRIVATE)
        secrets = SecretStore(prefs)
        secrets.migrate("token")
        accountId = if (loggedIn) user?.str("user_id") else null
        http = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                if (response.isRedirect && (request.header("c-api-key") != null || request.header("Api-Key") != null ||
                        request.header("x-api-key") != null || request.header("x-goog-api-key") != null)) {
                    val to = response.header("Location")?.let(request.url::resolve)
                    if (to != null && (!sameOrigin(request.url, to) || request.body?.isOneShot() == true)) {
                        response.close()
                        throw ProtocolException("API redirect refused")
                    }
                }
                response
            }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    var endpoint: String
        get() = trustedEndpoint(prefs.getString("endpoint", null))
        private set(v) = prefs.edit().putString("endpoint", v).apply()

    var token: String?
        get() = secrets.read("token")
        set(value) { check(changeSession(value)) }

    @Synchronized
    fun changeSession(value: String?): Boolean {
        if (value != null && value == token) return true
        if (!secrets.save("token", value)) return false
        sessionId++
        user = null
        kept = null
        preparing = null
        accountScope.cancel()
        accountScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        Library.clear()
        ProgressSync.clear()
        Settings.forgetDecrypted()
        return true
    }

    /** "fa" or "en": picks the language of titles and genres the server returns, and of the UI. */
    var language: String
        get() = prefs.getString("language", null) ?: "fa"
        set(v) = prefs.edit().putString("language", v).apply()

    /** Last `user` result, so the UI knows who is signed in before the network answers. */
    var user: JSONObject?
        get() = prefs.getString("user", null)?.let(::JSONObject)
        set(v) {
            accountId = v?.str("user_id")
            prefs.edit().putString("user", v?.toString()).apply()
        }

    val loggedIn get() = !token.isNullOrEmpty()

    // The official app sends the device's WebView user agent. Computing it loads WebView, which is
    // slow on these TVs, so it is done once and kept. It names the device's model, and OkHttp
    // throws on a header with a letter outside ASCII, which would fail every call: those are dropped.
    val userAgent: String by lazy {
        headerSafe(prefs.getString("ua", null) ?: (runCatching { WebSettings.getDefaultUserAgent(appContext) }
            .getOrNull() ?: System.getProperty("http.agent") ?: "Mozilla/5.0").also {
            prefs.edit().putString("ua", it).apply()
        })
    }

    internal fun headerSafe(value: String) = value.filter { it in ' '..'~' }.ifBlank { "Mozilla/5.0" }

    /** The server said no. Its message is always words for the screen, in the app's language; [reason] is the server's own. */
    class ApiError(message: String, val reason: String? = null) : IOException(message)

    /** 30nama turns a query away as too short where it could have found nothing (wording unverified: rival clients'). */
    internal fun tooShort(e: Throwable) = (e as? ApiError)?.reason?.contains("search cannot be empty", ignoreCase = true) == true

    /**
     * Cloudflare's rate limit: HTTP 429, or its "error code: 1015" page. The host is fine and we are
     * asking too fast, so this is waited out, never a reason to look for another host. [wait] is the
     * Retry-After in ms, at most 10 s; 0 when there was none.
     */
    class Throttled(val wait: Long) : IOException("rate limited")

    private val RATE_LIMITED = Regex("error code: ?1015|rate limited", RegexOption.IGNORE_CASE)

    /** What a response that is not an answer (not JSON, or any 429) means: Cloudflare's rate limit, or a host that failed. */
    internal fun notJson(code: Int, retryAfter: String?, text: String, action: String): IOException =
        if (code == 429 || RATE_LIMITED.containsMatchIn(text)) {
            // Retry-After may also be a date; that reads as none.
            Throttled(retryAfter?.trim()?.toLongOrNull()?.coerceIn(0, 10)?.times(1000) ?: 0)
        } else {
            IOException("HTTP $code: not JSON from $action")
        }

    /** Failures that say the host itself is gone: the network, a challenge, a 5xx, a page that isn't an answer. */
    internal fun movesHost(e: IOException) = e !is ApiError && e !is Throttled

    /** Cloudflare answered for 30nama: the request went no further. */
    class Challenged(host: String) : IOException("Cloudflare challenged $host")

    /** Failures that never reached 30nama, so even a write may go again: a challenge, or no connection at all. */
    internal fun unsent(e: IOException) = e is Challenged || e is java.net.ConnectException || e is java.net.UnknownHostException

    /** The waits after a first and second rate limit, unless Retry-After asks for longer. */
    private val BACKOFF = longArrayOf(1000, 3000)

    /**
     * Every 30nama call takes its turn here (not `test`: discovery races hosts, and each is its own).
     * Home's signed-in start is seven calls: through two slots its Continue Watching row came 1.5 s
     * late, and 100 ms apart its seventh could not leave before 0.6 s, so a screen gets four slots
     * and 50 ms. The trending row's dozen searches, the burst that trips the limit, get two slots.
     */
    private val gate = Gate(slots = 4, backgroundSlots = 2, spacing = 50)

    /** Runs [action] and returns its `result`, or throws [ApiError] worded by [refusal]. */
    suspend fun result(action: String, vararg params: Pair<String, Any?>, background: Boolean = false): Any? {
        val json = call(action, *params, background = background)
        if (!json.optBoolean("success")) throw refusal(json.message())
        return json.opt("result")
    }

    /**
     * What a refusal says on screen. The server's `msg` is often a code ("CODE_NOT_USED", "login
     * required"), so it is shown only as a Persian sentence on a Persian screen, which is 30nama's
     * own copy; anything else gets the app's words. Never an action name. Its Persian that is
     * plumbing ("فایل M3U8 پیدا نشد", a stream whose video 30nama can't find) gets the app's words too.
     */
    private fun refusal(msg: String?) = ApiError(refusalText(msg, language, loggedIn, ::localized), msg)

    internal fun refusalText(msg: String?, language: String, loggedIn: Boolean, text: (Int) -> String): String = when {
        msg != null && msg.contains("login required", ignoreCase = true) ->
            text(if (loggedIn) R.string.error_session else R.string.error_sign_in)
        msg != null && msg.contains("m3u8", ignoreCase = true) -> text(R.string.error_no_video)
        msg != null && language == "fa" && !msg.isLatin -> msg
        else -> text(R.string.error_server)
    }

    /**
     * A refused `user` answer that says the session is over (expired, or revoked elsewhere). Any
     * other refusal is 30nama failing ("internal error"), and must not sign the viewer out and
     * take their watched episodes with it.
     */
    internal fun sessionEnded(answer: JSONObject) =
        !answer.optBoolean("success") && answer.message()?.contains("login required", ignoreCase = true) == true

    /** The application context speaks the system's language; errors speak the app's. */
    private fun localized(id: Int): String = appContext.createConfigurationContext(
        Configuration(appContext.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) },
    ).getString(id)

    /** Actions that change the account: progress sync, Continue Watching, sign-out (lists: see [isWrite]). */
    private val WRITES = setOf("observer", "continue_watching_dismiss", "logout")

    /** A user_list call is a write (add, remove, whatever comes next) unless it says it only lists. */
    internal fun isWrite(action: String, params: Array<out Pair<String, Any?>>) =
        action in WRITES || (action == "user_list" && params.none { it.first == "action" && it.second == "list" })

    /**
     * Calls that never go out twice on a failure that may have reached 30nama: a write could have
     * landed before its answer was lost (a list add flips membership), and a QR sign-in spends its code.
     */
    internal fun sendsOnce(action: String, params: Array<out Pair<String, Any?>>) =
        isWrite(action, params) || action == "qrlogin_login"

    private fun readOnly(): Boolean = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "debug.lily.readonly") == "1"
    }.getOrDefault(false)

    /** A [background] call (catalogue matching for TMDB rows) waits behind every call a screen is waiting on. */
    suspend fun call(action: String, vararg params: Pair<String, Any?>, background: Boolean = false): JSONObject {
        // Automated emulator checks press keys blind, and a stray OK on a poster once played an
        // episode and moved real progress. `adb shell setprop debug.lily.readonly 1` makes a debug
        // build pretend every account write succeeded; release builds always write.
        if (isWrite(action, params) && BuildConfig.DEBUG && readOnly()) return JSONObject().put("success", true)
        val session = sessionId
        val once = sendsOnce(action, params)
        var host = endpoint
        val result = try {
            post(session, action, params, background, retries = 2, once) { host = it }
        } catch (e: IOException) {
            // What the official app does when a request gives up: find a host that answers. A write
            // that may have landed moves the calls after it but is not sent again.
            if (movesHost(e) && rediscover(host) && (!once || unsent(e))) post(session, action, params, background, retries = 1, once) else throw e
        }
        checkSession(session)
        return result
    }

    private fun checkSession(session: Long) {
        if (sessionId != session) throw CancellationException("Session changed")
    }

    /** Each turn asks [endpoint] afresh: a call that queued while another moved host follows it. */
    private suspend fun post(
        session: Long, action: String, params: Array<out Pair<String, Any?>>, background: Boolean, retries: Int, once: Boolean,
        sentTo: (String) -> Unit = {},
    ): JSONObject {
        var failures = 0
        var throttles = 0
        while (true) {
            try {
                return gate.pass(background) {
                    val host = endpoint.also(sentTo)
                    try {
                        val auth = synchronized(this@Api) {
                            checkSession(session)
                            token
                        }
                        postOnce(host, action, params, auth)
                    } catch (e: Throttled) {
                        // Every call waits, not just this one: the limit counts them all. Set before
                        // this turn ends, so the next in line does not walk into the same refusal.
                        gate.pause(maxOf(BACKOFF[minOf(throttles, BACKOFF.lastIndex)], e.wait))
                        throw e
                    }
                }
            } catch (e: Throttled) {
                // Turned away before 30nama saw it, so a write may go again too.
                if (++throttles > BACKOFF.size) throw e
            } catch (e: IOException) {
                if (e is ApiError || ++failures >= retries || once && !unsent(e)) throw e
                delay(1000)
            }
        }
    }

    internal fun actionBody(action: String, params: Array<out Pair<String, Any?>>): RequestBody {
        val form = FormBody.Builder().apply {
            for ((k, v) in params) if (v != null) add(k, v.toString())
        }.build()
        if (!sendsOnce(action, params)) return form
        return object : RequestBody() {
            override fun contentType() = form.contentType()
            override fun contentLength() = form.contentLength()
            override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
            override fun isOneShot() = true
        }
    }

    private suspend fun postOnce(host: String, action: String, params: Array<out Pair<String, Any?>>, auth: String? = null): JSONObject {
        require(host in HOSTS)
        val request = Request.Builder()
            .url("$host/action/$action")
            .post(actionBody(action, params))
            .header("c-api-key", API_KEY)
            .header("c-version-number", SDK_VERSION)
            .header("c-language", language)
            .header("user-agent", userAgent)
            .apply { auth?.takeIf { it.isNotEmpty() }?.let { header("c-token", it) } }
            .build()
        return http.newCall(request).readAnswer {
            if (it.header("cf-mitigated") != null) throw Challenged(it.request.url.host)
            parseAnswer(it.code, it.header("Retry-After"), it.body?.string().orEmpty(), action)
        }
    }

    // Cancellation must still reach the socket while a response body is being read.
    internal suspend fun <T> Call.readAnswer(consume: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use(consume) })
            }
        })
    }

    internal fun parseAnswer(code: Int, retryAfter: String?, text: String, action: String): JSONObject {
        if (code == 429) throw notJson(code, retryAfter, text, action)
        if (text.isBlank() && code in 200..299) return JSONObject().put("success", true)
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw notJson(code, retryAfter, text, action)
        if (code !in 200..299 && json.opt("success") != false) throw IOException("HTTP $code")
        return json
    }

    /**
     * Endpoint discovery, as the official app does it at startup: keep the saved host if it
     * answers `test`, otherwise race the trusted regional hosts and keep the winner. A page waits
     * on this, often on its Retry, so it races them however recently a call last did.
     */
    suspend fun initialize(): Boolean {
        val host = endpoint
        ping(host)?.let { return seen(it) }
        return rediscover(host, force = true)
    }

    private suspend fun rediscover(failedHost: String, force: Boolean = false): Boolean =
        discovery.find(force, moved = { endpoint != failedHost }) {
            val (best, answer) = firstOf(HOSTS) { host -> ping(host)?.let { host to it } } ?: return@find false
            endpoint = best
            seen(answer)
        }

    /**
     * The country 30nama's API sees this device from ("IR"), by its endpoint's last `test`; null
     * until one says. Never the IP the answer also carries. A VPN can send the API one way and the
     * video another (PlayerFragment.split), and the CDN refuses a signature for the other IP.
     */
    @Volatile var country: String? = null
        private set

    /** Keeps where the endpoint's `test` [answer] sees us from; a rate-limited host's says nothing, and the last stands. */
    private fun seen(answer: JSONObject): Boolean {
        answer.str("result", "ip", "country")?.let { country = it }
        return true
    }

    // The official SDK gives `test` 15 s; a host that slow is no use to a TV anyway. A host that
    // rate-limits us is up: moving would only add to the count. Its answer when up, null when not.
    private suspend fun ping(host: String): JSONObject? = runCatching {
        withTimeout(10_000) { postOnce(host, "test", emptyArray()) }.takeIf { it.optBoolean("success") }
    }.getOrElse { if (it is Throttled) JSONObject() else null }

    /** Cancelling the coroutine cancels the request, so a lost race does not keep a socket open. */
    suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
            // Cancelled as the answer came: closing a body still arriving writes to its socket,
            // and this may run on the main thread (NetworkOnMainThreadException).
            override fun onResponse(call: Call, response: Response) =
                cont.resume(response) { _, r, _ -> scope.launch(Dispatchers.IO) { runCatching { r.close() } } }
        })
    }

    /** Runs [f] on every item at once and returns the first non-null answer. */
    private suspend fun <T, R : Any> firstOf(items: List<T>, f: suspend (T) -> R?): R? = coroutineScope {
        val answers = Channel<R?>(items.size)
        val jobs = items.map { launch { answers.send(runCatching { f(it) }.getOrNull()) } }
        repeat(items.size) {
            answers.receive()?.let { winner ->
                jobs.forEach { it.cancel() }
                return@coroutineScope winner
            }
        }
        null
    }

    // 30nama answers with `msg` (often JSON null, which optString would read as "null").
    private fun JSONObject.message(): String? = str("msg") ?: str("message") ?: str("result", "message")

    // The actions the official TV app uses, named and shaped exactly as it sends them.
    suspend fun user() = call("user")
    suspend fun logout(previous: String) {
        if (BuildConfig.DEBUG && readOnly()) return
        withTimeout(5_000) { postOnce(endpoint, "logout", emptyArray(), previous) }
    }
    suspend fun qrCode() = result("qrlogin_code")
    suspend fun qrLogin(code: String) = call("qrlogin_login", "auth_code" to code)
    suspend fun home() = result("home_stream") as JSONObject
    suspend fun single(id: Int) = result("single", "post_id" to id) as JSONObject
    suspend fun menu() = result("menu") as JSONObject
    suspend fun search(query: String, page: Int, background: Boolean = false) =
        result("search", "query" to query, "streamonly" to true, "page" to page, background = background) as JSONObject
    /** Coming Soon is what doesn't stream yet: asked for streaming titles only, it kept 1 of its 403. */
    suspend fun archive(slugs: String, page: Int, orderBy: String, background: Boolean = false) =
        result("archive", "slugs" to slugs, "streamonly" to true.takeIf { slugs != "coming-soon" }, "page" to page, "orderby" to orderBy, "order" to "DESC",
            background = background) as JSONObject
    /** What advanced_search can narrow by: {genre, country, imdb_rate: [{name, value}], min_year, max_year, …}. */
    suspend fun filterChoices() = result("advanced_search_parameters") as JSONObject
    /**
     * [params] as the official SDK sends them, e.g. {"actor": "nm1172478", "stream": "true"}: people by IMDb id, as names match loosely.
     * The server ignores a `type` or `genre` given as a string, and finds nothing for a `country` given as a list (Filter.parameters).
     */
    suspend fun advancedSearch(params: JSONObject, page: Int, orderBy: String) =
        result("advanced_search", "parameters" to params.toString(), "page" to page, "orderby" to orderBy, "order" to "DESC") as JSONObject
    suspend fun continueWatching() = result("continue_watching")
    suspend fun dismissContinueWatching(id: Int) = call("continue_watching_dismiss", "id" to id).also {
        if (it.opt("success") == false) throw refusal(it.message())
    }
    suspend fun stream(id: Int, free: Boolean) =
        result("stream", "post_id" to id, "free_stream" to free) as JSONObject

    internal class PendingStream(val id: Int, val free: Boolean) {
        val done = CompletableDeferred<Unit>()
    }
    private var preparing: PendingStream? = null

    internal fun beginStream(id: Int, free: Boolean): PendingStream {
        kept = null
        return PendingStream(id, free).also { preparing = it }
    }

    internal fun finishStream(request: PendingStream, answer: JSONObject?, now: Long = SystemClock.elapsedRealtime()) {
        if (preparing === request) {
            preparing = null
            keepStream(request.id, request.free, answer, now)
        }
        request.done.complete(Unit)
    }

    /** A quick Play can arrive before Details has its answer. Only wait for the same title and access mode. */
    internal suspend fun awaitStream(id: Int, free: Boolean) {
        preparing?.takeIf { it.id == id && it.free == free }?.done?.await()
    }

    /**
     * The title page's `stream` answer, for the player its Play opens: the player asked again for
     * what the page beneath it had just been sent, a round trip to 30nama before anything loaded.
     * Only the page's latest ask, and only an answer with files: a page asking again forgets the one
     * before first ([answer] null), so nothing older, emptier or another title's is ever handed
     * over, and the player takes it once. Main thread.
     */
    // ponytail: five minutes, on the word of signatures that outlast a film; one dead all the same meets its 403 and the player asks again itself (PlayerFragment.refresh).
    fun keepStream(id: Int, free: Boolean, answer: JSONObject?, now: Long = SystemClock.elapsedRealtime()) {
        kept = answer?.takeIf { (it.optJSONArray("hls")?.length() ?: 0) > 0 }?.let { Kept(id, free, it, now) }
    }

    /** The answer [keepStream] holds, if it is [id]'s and fresh; gone from here either way. */
    fun takeStream(id: Int, free: Boolean, now: Long = SystemClock.elapsedRealtime()): JSONObject? {
        val held = kept
        kept = null
        return held?.takeIf { it.id == id && it.free == free && now - it.at < 5 * 60_000 }?.answer
    }

    private class Kept(val id: Int, val free: Boolean, val answer: JSONObject, val at: Long)
    private var kept: Kept? = null

    /**
     * Where [seconds] of playback is reported: its 15 s mark. The official player reports only on
     * the marks (floor(time) % 15 == 0), and 30nama keeps nothing sent between them: reports at
     * 14, 29, 44 s… never put a title started from the beginning in Continue Watching.
     */
    fun progressMark(seconds: Long) = seconds / 15 * 15
    suspend fun observer(postId: Int, fileId: Any?, userId: Any?, time: Long, duration: Long, token: Any?) =
        call("observer", "post_id" to postId, "file_id" to fileId, "user_id" to userId, "time" to time, "duration" to duration, "token" to token)
    suspend fun myLists() = result("user_mylist") as JSONObject
    suspend fun userList(group: String, page: Int, orderBy: String, background: Boolean = false) =
        result("user_list", "action" to "list", "group" to group, "page" to page, "orderby" to orderBy, "order" to "DESC",
            background = background) as JSONObject
    /** Flips [postId]'s membership of [group]. An answer that says no outright is a failure; one that says nothing is taken as done. */
    suspend fun toggleList(group: String, postId: Int) =
        call("user_list", "action" to "add", "group" to group, "post_id" to postId).also {
            if (it.opt("success") == false) throw refusal(it.message())
        }
}

/** Which titles sit in the user's three lists; the details page shows and flips membership. */
object Library {
    val GROUPS = listOf("favorite", "watchlist", "notify")
    private val ids = HashMap<String, MutableSet<Int>>()
    private val lock = Mutex()
    var ready = false
        private set

    // The two calls to 30nama, which LibraryTest answers itself.
    internal var myLists: suspend () -> JSONObject = { Api.myLists() }
    internal var toggle: suspend (group: String, id: Int) -> Unit = { group, id -> Api.toggleList(group, id) }

    suspend fun ensureLoaded() = lock.withLock { if (!ready) fetch() }

    suspend fun load() = lock.withLock { fetch() }

    private suspend fun fetch() {
        val lists = myLists()
        for (group in GROUPS) {
            val posts = lists.optJSONObject(group)?.optJSONArray("post")
            ids[group] = (0 until (posts?.length() ?: 0)).mapTo(HashSet()) { posts!!.optInt(it) }
        }
        ready = true
    }

    /** What the server is known to hold. */
    fun has(group: String, id: Int) = ids[group]?.contains(id) == true

    /** A press 30nama has not answered yet. Compared by identity: one press can overlap another on the same toggle. */
    private class Press(val group: String, val id: Int, val wanted: Boolean)
    private val pending = mutableListOf<Press>()

    /** What a toggle draws: the state its latest unanswered press wants, so the press shows at once, or else what the server holds. */
    fun shows(group: String, id: Int) = pending.lastOrNull { it.group == group && it.id == id }?.wanted ?: has(group, id)

    /**
     * Toggles the server has taken, and changes made on another device that a press came upon, so
     * home refetches its My List row only after one. Counted once the server answers: a row
     * fetched before then would come back without the change.
     */
    private val changesFlow = MutableStateFlow(0)
    val revision = changesFlow.asStateFlow()
    val changes get() = revision.value

    /** Puts [id] in [group] or takes it out. [shows] says [desired] before this first suspends, and until it returns or throws. */
    suspend fun setMembership(group: String, id: Int, desired: Boolean) {
        val press = Press(group, id, desired)
        pending += press
        try {
            lock.withLock {
                // 30nama can only toggle, so the lists are asked for first: a title added on the
                // phone since they were last loaded would be removed by the press that adds it.
                val known = has(group, id)
                fetch()
                if (has(group, id) == desired) {
                    if (known != desired) changesFlow.value++
                    return
                }
                try {
                    toggle(group, id)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // A lost reply can still mean the server applied its toggle. Never replay it.
                    ready = false
                    runCatching { fetch() }.onSuccess { changesFlow.value++ }
                    throw e
                }
                val set = ids.getOrPut(group) { HashSet() }
                if (desired) set.add(id) else set.remove(id)
                changesFlow.value++
            }
        } finally {
            pending -= press
        }
    }

    fun clear() {
        ids.clear()
        pending.clear()
        ready = false
    }
}

/**
 * When to search for a host that answers. Calls that fail together share one search, and what it
 * found stands for 30 s, so a host that is down is not raced for by every call that meets it. The
 * time runs from the search's end, and one cancelled half-way (its page was left) leaves no answer.
 */
internal class Discovery(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** What the last search to finish came to. */
    private class Outcome(val found: Boolean, val at: Long)
    private val lock = Mutex()
    @Volatile private var last: Outcome? = null

    /**
     * Whether the call that failed is worth sending again: [moved] says another caller has already
     * changed host, and [search] looks for one. With [force] only a search that finished while this
     * caller waited for its turn is shared, never an earlier one.
     */
    suspend fun find(force: Boolean, moved: () -> Boolean, search: suspend () -> Boolean): Boolean {
        val before = last
        return lock.withLock {
            if (moved()) return true
            last?.let { if (it !== before || !force && now() - it.at < 30_000) return it.found }
            search().also { last = Outcome(it, now()) }
        }
    }
}

/**
 * How 30nama calls take turns: at most [slots] in flight, starts [spacing] ms apart, and calls a
 * screen waits on ahead of background ones, which start only while fewer than [backgroundSlots]
 * calls are in flight. Cloudflare counts requests over a few seconds, not per connection, so a
 * burst (the trending row's dozen searches) is what trips it. A [pause] after a rate limit holds
 * every start after it until it has passed.
 */
internal class Gate(
    private val slots: Int,
    private val backgroundSlots: Int,
    private val spacing: Long,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    // Where a turn is waited for: off the main thread, or one handed over while home draws the rows
    // that just came in would wait for the drawing (seconds on a slow TV) to start.
    private val context: CoroutineContext = Dispatchers.IO,
) {
    /** Each waiting call's turn, completed with the time it may start once let in. */
    private val screenLine = ArrayDeque<CompletableDeferred<Long>>()
    private val backgroundLine = ArrayDeque<CompletableDeferred<Long>>()
    private var running = 0
    /** The earliest the next call may start. */
    private var next = 0L

    suspend fun <T> pass(background: Boolean, f: suspend () -> T): T {
        // Let in or put in line here, on the caller's thread, so calls keep the order a screen made
        // them in (home's own catalogue first), start times included.
        val turn = CompletableDeferred<Long>()
        val start = synchronized(this) {
            if (running < if (background) backgroundSlots else slots) {
                letIn()
            } else {
                (if (background) backgroundLine else screenLine).addLast(turn)
                null
            }
        }
        var holding = start != null
        try {
            // Nothing to wait for: straight on, with no thread to wake (they are busy as the app starts).
            if (start != null && start <= now()) return f()
            return withContext(context) {
                delay((start ?: turn.await().also { holding = true }) - now())
                f()
            }
        } finally {
            // Given up in line: out of it. Given up just as a leaving call let this one in: pass it on.
            if (!holding) holding = synchronized(this) { !screenLine.remove(turn) && !backgroundLine.remove(turn) }
            if (holding) leave()
        }
    }

    // ponytail: calls already let in (their starts at most a few spacings away) go anyway; they meet
    // the limit themselves and back off. Hold them too if a pause still lets a burst through.
    fun pause(ms: Long) = synchronized(this) { next = maxOf(next, now() + ms) }

    /** Frees a slot and lets in whoever may now go, a screen's call first. */
    private fun leave() = synchronized(this) {
        running--
        while (true) {
            val turn = when {
                screenLine.isNotEmpty() && running < slots -> screenLine.removeFirst()
                backgroundLine.isNotEmpty() && running < backgroundSlots -> backgroundLine.removeFirst()
                else -> break
            }
            turn.complete(letIn())
        }
    }

    /** Takes a slot and the next start time. Called holding the lock. */
    private fun letIn(): Long {
        running++
        val start = maxOf(now(), next)
        next = start + spacing
        return start
    }
}
