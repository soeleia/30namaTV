package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Button
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.File
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlinx.coroutines.Job
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import okio.source
import org.json.JSONObject

/**
 * How a film streams over the kinds of connection viewers have, one check to each: its title page
 * opened, and Play pressed there. The clip (tv-checks.py's prepare_stream) is laid out as 30nama's
 * films are: Auto's qualities, their sound in files of its own, stereo and 5.1, and a subtitle. A clip
 * without that sound hid that nothing was ever fetched ahead of a real film (1.5.14 to 1.5.16), so what
 * each check expects of the connections counts too.
 */
internal object StreamTiming {
    private const val VIDEO = "video.invalid"
    /** The subtitle's server. 30nama's may be the video's or not: here not, so a connection of its own. */
    private const val SUBTITLES = "subtitles.invalid"

    /**
     * [rtt] ms to the server and back, once for a request and three times more for a new connection
     * (TCP and TLS). In bytes a millisecond, what one connection gets and what all of them share.
     */
    private enum class Link(val rtt: Long, val each: Double, val all: Double) {
        /** 48 Mb/s, as far away as 30nama's video server was on 2026-12-23. */
        FAR(140, 4_000.0, 6_000.0),
        /** The same, but no connection gets more than 1.9 Mb/s: a throttled or lossy route. */
        HELD(140, 240.0, 6_000.0),
        /** The viewer's own line is the limit, 4 Mb/s in all. */
        NARROW(140, 500.0, 500.0),
        NEAR(12, 12_000.0, 12_000.0),
    }

    /** What runs over one connection to [host], the [number]th: when it last began sending, and when it is free for more. */
    private class Line(val host: String, val number: Int) {
        var began = 0.0
        var next = 0.0
        /** Requests it has carried, this one included. */
        var carried = 0
    }

    private class Round(val plan: Plan) {
        private val link = plan.link
        /** Requests the server turned down. */
        val refused = AtomicInteger()
        private val serving = AtomicInteger()
        private val dialled = AtomicInteger()
        val served = ConcurrentHashMap<String, AtomicLong>()
        val requests = AtomicInteger()
        /** The video's requests on their way, and the most there have been at once. */
        val active = AtomicInteger()
        val peak = AtomicInteger()
        /** When the player opened, for the log's times. */
        @Volatile var opened = SystemClock.elapsedRealtime()
        /** The connection is gone. */
        @Volatile var gone = false
        /** The connections free for a request: it goes over the oldest, as OkHttp has it. */
        private val idle = mutableListOf<Line>()
        private var clear = 0.0

        private fun now() = SystemClock.elapsedRealtimeNanos() / 1e6

        private fun waitUntil(ms: Double) {
            val left = ms - now()
            if (left > 0) try {
                Thread.sleep(left.toLong(), (left % 1 * 999_999).toInt())
            } catch (_: InterruptedException) {
                throw InterruptedIOException()
            }
        }

        private fun busy(host: String, by: Int) {
            if (host != VIDEO) return
            val current = active.addAndGet(by)
            peak.updateAndGet { maxOf(it, current) }
        }

        fun dial(host: String): Line {
            if (gone) throw ConnectException()
            requests.incrementAndGet()
            busy(host, 1)
            val kept = synchronized(this) { idle.filter { it.host == host }.minByOrNull { it.number }?.also(idle::remove) }
            try {
                waitUntil(now() + link.rtt * if (kept == null) 4 else 1)
            } catch (e: InterruptedIOException) {
                busy(host, -1)
                throw e
            }
            // A connection starts over from ten packets a round trip once it has been still for a while.
            return (kept ?: Line(host, if (host == VIDEO) dialled.incrementAndGet() else -1)).apply {
                carried++
                if (now() - next > link.rtt * 2 + 200) began = now()
            }
        }

        /** With nothing coming for [patience] ms the app gives up. */
        fun send(line: Line, bytes: Long, patience: Int) {
            if (gone) throw ConnectException()
            if (line.number == plan.silent && line.carried > plan.after) {
                waitUntil(now() + patience.toDouble())
                throw SocketTimeoutException()
            }
            val now = now()
            val pace = minOf(link.each, 14_600.0 / link.rtt * 2.0.pow(((now - line.began) / link.rtt).coerceAtMost(20.0)))
            line.next = maxOf(line.next, now - 5) + bytes / pace
            waitUntil(synchronized(this) {
                clear = maxOf(clear, now - 5) + bytes / link.all
                maxOf(clear, line.next)
            })
        }

        /** Whether the server answers what came over [line]. A 403 has the app close the connections that lie idle. */
        fun takes(line: Line): Boolean {
            if (line.host != VIDEO) return true
            if (serving.incrementAndGet() <= plan.takes && (plan.astray == 0 || line.number % plan.astray != 0)) return true
            serving.decrementAndGet()
            refused.incrementAndGet()
            busy(line.host, -1)
            synchronized(this) { if (plan.no == 403) idle.clear() else idle.addLast(line) }
            return false
        }

        /** A transfer cut off midway takes its connection with it. */
        fun hangUp(line: Line, whole: Boolean) {
            busy(line.host, -1)
            if (line.host == VIDEO) serving.decrementAndGet()
            if (whole) synchronized(this) { idle.addLast(line) }
        }

        fun bytes(dir: File, vararg kinds: String) = served.filterKeys { path -> kinds.any { path.substringAfterLast('/').startsWith(it) } && path.endsWith(".ts") }
            .values.sumOf { it.get() }
        /** Bytes that came more than once. */
        fun repeated(dir: File) = served.entries.sumOf { (path, sent) -> (sent.get() - dir.resolve(path.substringAfterLast('/')).length()).coerceAtLeast(0) }
        /** The segments and subtitles asked for. */
        fun files() = served.keys.map { it.substringAfterLast('/') }.filterNot { it.endsWith(".m3u8") }.sorted()
        fun whole(dir: File, kind: String) = served.count { (path, sent) -> path.substringAfterLast('/').let { kind in it && sent.get() >= dir.resolve(it).length() } }
    }

    private class Plan(val link: Link, val percent: Int = 25, val saver: Boolean = false, val playlist: String = "auto", val connections: IntRange = 1..6,
                       /**
                        * How many requests at once the server takes. And of how many new connections it turns one down for
                        * good, as when a VPN has several exits: the URLs are signed for one. What it answers those.
                        */
                       val takes: Int = 99, val astray: Int = 0, val no: Int = 403,
                       /** The connection, counted from the first, that is gone without a word, as when a VPN drops: [after] this many requests. */
                       val silent: Int = 0, val after: Int = 0,
                       /** The film opens on black, or a logo: its first 12 seconds are as small as the lowest quality's. */
                       val quiet: Boolean = false,
                       /** The second it was left at. */
                       val at: Long = 0,
                       /** Play is pressed this many ms after the page has 30nama's answer; null, once all is ready and still. */
                       val soon: Long? = null,
                       /** What the last viewing measured of the connection, in bits a second; null, what the round before did. */
                       val knows: Long? = null,
                       /** A series that the viewer plays this fast. */
                       val speed: Float = 1f,
                       /** Not Play, but another page. */
                       val leaves: Boolean = false)

    fun run(test: Instrumentation, checkName: String) = with(test) {
        val disk = checkName == "streamdisk"
        val next = checkName == "streamnext"
        val back = checkName == "streamback"
        val dir = targetContext.cacheDir.resolve("flow")
        val original = Api.http
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val wasPrivate = Settings.privateViewing
        val originalPercent = Settings.bufferPercent
        val originalSaver = Settings.saveData
        val originalAutoplay = Settings.autoplay
        val prefs = targetContext.getSharedPreferences("player", Context.MODE_PRIVATE)
        val report = StringBuilder()
        val rounds = ConcurrentHashMap<String, Round>()
        val range = Regex("bytes=(\\d+)-(\\d*)")
        /** 30nama's answers for the title page open now, and when its files were given. */
        val answers = ConcurrentHashMap<String, String>()
        val answeredAt = AtomicLong()
        val client = original.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            val name = url.pathSegments.last()
            val round = rounds[url.pathSegments.first()]
            val file = dir.resolve(if (round?.plan?.quiet == true) name.replace(Regex("^1080p(?=_00[0-2])"), "240p") else name)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            answers[name]?.let {
                if (name == "stream") answeredAt.set(SystemClock.elapsedRealtime())
                return@addInterceptor response.code(200).body("""{"success":true,"result":$it}""".toResponseBody()).build()
            }
            if (round == null || url.host != VIDEO && url.host != SUBTITLES || !name.matches(Regex("[\\w-]+\\.(m3u8|ts|srt)")) || !file.isFile) {
                return@addInterceptor response.code(404).body("".toResponseBody()).build()
            }
            val part = request.header("Range")?.let(range::find)?.destructured
            val from = part?.component1()?.toLong() ?: 0L
            val to = part?.component2()?.toLongOrNull() ?: (file.length() - 1)
            val asked = SystemClock.elapsedRealtime()
            val line = round.dial(url.host)
            val answered = SystemClock.elapsedRealtime()
            if (!round.takes(line)) {
                Log.d("flow", "${asked - round.opened}..${answered - round.opened}..${answered - round.opened} $name from=$from refused on ${Thread.currentThread().name}")
                return@addInterceptor response.code(round.plan.no).body("".toResponseBody()).build()
            }
            val sent = round.served.getOrPut(url.encodedPath) { AtomicLong() }
            val body = file.source().buffer().apply { skip(from) }
            val source = object : ForwardingSource(body) {
                var left = to - from + 1
                var closed = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (left <= 0) return -1
                    val count = super.read(sink, minOf(8192L, byteCount, left))
                    if (count > 0) {
                        left -= count
                        round.send(line, count, chain.readTimeoutMillis())
                        sent.addAndGet(count)
                    }
                    return count
                }
                override fun close() {
                    if (!closed) {
                        round.hangUp(line, left <= 0)
                        val now = SystemClock.elapsedRealtime()
                        Log.d("flow", "${asked - round.opened}..${answered - round.opened}..${now - round.opened} $name from=$from ${if (left <= 0) "whole" else "cut, $left left"} on ${Thread.currentThread().name}")
                    }
                    closed = true
                    super.close()
                }
            }
            if (part != null) response.code(206).header("Content-Range", "bytes $from-$to/${file.length()}") else response.code(200)
            // The player goes by the header, not the body.
            response.header("Content-Length", "${to - from + 1}").body(source.buffer().asResponseBody(null, to - from + 1)).build()
        }.build()
        var result = Activity.RESULT_OK
        try {
            check(!Api.loggedIn && dir.resolve("auto.m3u8").exists())
            runOnMainSync {
                clientField.set(Api, client)
                Settings.privateViewing = true
                Settings.autoplay = true
            }
            // A first viewing, then two that know the connection's speed from the one before.
            val plans = when (checkName) {
                "streamfar" -> List(4) { Plan(Link.FAR, connections = 3..6) }
                "streamheld" -> List(3) { Plan(Link.HELD, connections = 3..6) }
                "streampinned" -> List(2) { Plan(Link.HELD, playlist = "pinned", connections = 3..6) }
                "streamnarrow" -> List(3) { Plan(Link.NARROW) }
                "streamnear" -> List(6) { Plan(Link.NEAR) }
                "streamoff" -> listOf(Plan(Link.FAR, saver = true, connections = 1..2), Plan(Link.FAR, percent = 0, connections = 1..2))
                "streamrefused" -> listOf(Plan(Link.FAR, takes = 2), Plan(Link.FAR, takes = 2, no = 503),
                    Plan(Link.HELD, playlist = "pinned", takes = 3, no = 503), Plan(Link.HELD, playlist = "pinned", astray = 2))
                "streamquiet" -> listOf(Plan(Link.FAR, quiet = true, connections = 3..6))
                // Left a second before a segment ends; Play pressed while the opening comes; and a line slower than
                // the last viewing's, pressed while it comes, with all of it there, and left before a segment's end.
                "streamopen" -> listOf(Plan(Link.FAR, at = 107), Plan(Link.FAR, soon = 1_800), Plan(Link.HELD, soon = 5_500, knows = 6_000_000),
                    Plan(Link.HELD, knows = 6_000_000), Plan(Link.HELD, at = 107, knows = 6_000_000),
                    // The episode tiles take their frames meanwhile.
                    Plan(Link.FAR, speed = 2f, connections = 1..9), Plan(Link.HELD, soon = 2_800, knows = 6_000_000, leaves = true))
                // Play is pressed with the page still waiting, on a connection beside the player's. The last goes with the opening on its way.
                "streamsilent" -> listOf(Plan(Link.HELD, silent = 2, soon = 2_500, connections = 1..7), Plan(Link.HELD, playlist = "pinned", silent = 3, soon = 2_500, connections = 1..7),
                    Plan(Link.FAR, silent = 1, after = 2, soon = 2_500, connections = 1..7))
                "streamback" -> List(2) { Plan(Link.HELD, connections = 3..9) } // as here
                "streamnext" -> List(2) { Plan(Link.FAR, connections = 1..9) } // the seek bar's frames, too
                else -> List(2) { Plan(Link.FAR, percent = 100) }
            }
            prefs.edit().remove("bandwidth").commit()
            plans.forEachIndexed { index, plan ->
                val round = Round(plan)
                Settings.saveData = plan.saver
                Settings.bufferPercent = plan.percent
                plan.knows?.let { prefs.edit().putLong("bandwidth", it).commit() }
                val id = 78200 + index
                val key = System.nanoTime().toString()
                rounds[key] = round
                // The next episode's files are its own: a folder further down.
                val episodes = (listOf("") + if (next || plan.speed != 1f) listOf("next/") else emptyList()).mapIndexed { i, folder ->
                    """{"info":{"file_id":"$id$i","season":1,"episode":${i + 1}},"options":{},"file":{"m3u8":"https://$VIDEO/$key/$folder${plan.playlist}.m3u8",
                        "subtitle":{"fa":"https://$SUBTITLES/$key/${folder}fa.srt"}}}"""
                }
                // A film to its page even with a next episode: no tiles, which take frames of their own from the video.
                val title = """{"id":$id,"title":{"english":"Stream"},"options":{"title_type":"movie","free_stream":true}}"""
                if (plan.speed != 1f) prefs.edit().putFloat("speed.$id", plan.speed).commit()
                answers["single"] = title
                answers["stream"] = """{"hls":[${episodes.joinToString()}],"continue_watching":{"file_id":"${id}0","time":${plan.at},"progress":${plan.at * 100 / 240}}}"""
                answeredAt.set(0)
                round.opened = SystemClock.elapsedRealtime()
                val page = startActivitySync(DetailsActivity.intent(targetContext, JSONObject(title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DetailsActivity
                fun onPage(name: String) = page.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(page)
                var opens: PlayerActivity? = null
                try {
                    val until = SystemClock.elapsedRealtime() + 20_000
                    while (answeredAt.get() == 0L || SystemClock.elapsedRealtime() - answeredAt.get() < (plan.soon ?: 300) || plan.soon == null && (onPage("warming") as Job?)?.isActive == true) {
                        check(SystemClock.elapsedRealtime() < until) { "The title page did not get ready" }
                        SystemClock.sleep(5)
                    }
                    if (plan.soon == null) SystemClock.sleep(1_500) // a look at the title page: its connections go still
                    if (plan.leaves) {
                        val away = startActivitySync(Intent(targetContext, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        SystemClock.sleep(500) // the page stops once the other shows
                        val from = round.bytes(dir, "1080p")
                        SystemClock.sleep(1_500)
                        val more = round.bytes(dir, "1080p") - from
                        report.appendLine("round=$index left with ${from / 1024} KB, ${more / 1024} KB more came" + if (from > 0 && more == 0L) "" else " FAIL".also { result = Activity.RESULT_CANCELED })
                        runOnMainSync { away.finish() }
                        return@forEachIndexed
                    }
                    val warmed = "${round.requests} (${round.bytes(dir, "240p", "720p", "1080p", "192k") / 1024} KB)"
                    val ready = round.files()
                    round.opened = SystemClock.elapsedRealtime()
                    // Not startActivitySync: it waits for the screen to settle, and a near server's film plays before that.
                    val monitor = addMonitor(PlayerActivity::class.java.name, null, false)
                    runOnMainSync { (onPage("watch") as Button).performClick() }
                    val host = checkNotNull(waitForMonitorWithTimeout(monitor, 10_000)) { "The player did not open" } as PlayerActivity
                    opens = host
                    var found: PlayerFragment? = null
                    while (found == null) {
                        check(SystemClock.elapsedRealtime() - round.opened < 10_000) { "The player did not come up" }
                        runOnMainSync { found = host.supportFragmentManager.findFragmentById(android.R.id.content) as? PlayerFragment }
                    }
                    val fragment = checkNotNull(found)
                    fun field(key: String) = fragment.javaClass.getDeclaredField(key).apply { isAccessible = true }.get(fragment)
                    val player = field("player") as ExoPlayer
                    val opened = field("openedAt") as Long
                    var stalled = 0L
                    var looked = 0L
                    fun await(label: String, trackStalls: Boolean = false, condition: () -> Boolean) {
                        val until = SystemClock.elapsedRealtime() + 60_000
                        looked = SystemClock.elapsedRealtime()
                        do {
                            var ready = false
                            runOnMainSync {
                                val now = SystemClock.elapsedRealtime()
                                if (trackStalls && player.playbackState == Player.STATE_BUFFERING) stalled += now - looked
                                looked = now
                                ready = condition()
                            }
                            if (ready) return
                            SystemClock.sleep(10)
                        } while (SystemClock.elapsedRealtime() < until)
                        var where = ""
                        runOnMainSync { where = "${player.currentPosition} ms, state ${player.playbackState}, playing ${player.isPlaying}, buffered to ${player.bufferedPosition}" }
                        error("Timed out at $label: $where. ${round.served.map { (path, sent) -> path.substringAfterLast('/') + "=" + sent }.sorted()}")
                    }
                    runOnMainSync { player.volume = 0f }
                    await("first frame") { player.isPlaying && field("firstFrameMs") as Long >= 0 }
                    val started = SystemClock.elapsedRealtime() - opened
                    val first = field("firstFrameMs")
                    var peak = 0
                    var line = "round=$index ${plan.link} ${plan.playlist} first=$first playing=$started"
                    fun fail(why: String) {
                        line += " FAIL: $why"
                        result = Activity.RESULT_CANCELED
                    }
                    if (disk) {
                        runOnMainSync { player.pause() }
                        await("memory full") { !player.isLoading && player.bufferedPosition >= 50_000 }
                        line += " memory=${SystemClock.elapsedRealtime() - opened}"
                        await("180 s fetched") { round.whole(dir, "p_") >= 45 }
                        line += " fetched=${SystemClock.elapsedRealtime() - opened}"
                        // The connection drops: what is on disk plays on, past all that memory held.
                        var held = 0L
                        round.gone = true
                        runOnMainSync {
                            held = player.bufferedPosition
                            player.seekTo(held + 40_000)
                            player.play()
                        }
                        val until = SystemClock.elapsedRealtime() + 6_000
                        var on = false
                        await("offline") {
                            on = player.isPlaying && player.currentPosition >= held + 41_500
                            on || SystemClock.elapsedRealtime() > until
                        }
                        line += " memory held ${held / 1000} s, cut off at ${held / 1000 + 40}:"
                        if (on) line += " plays on" else fail("stopped")
                    } else if (back) {
                        // Several connections carry a quality that one does not. What has just played in it is on disk.
                        await("12 s of the best quality") {
                            val at = (player.currentPosition / 4_000).toInt()
                            at >= 3 && (at - 3..at).all { round.whole(dir, "1080p_" + "$it".padStart(3, '0')) == 1 }
                        }
                        // The clip's qualities look the same to the decoder, so the player does not say which it shows.
                        val loads = mutableListOf<String>()
                        runOnMainSync {
                            player.addAnalyticsListener(object : AnalyticsListener {
                                override fun onLoadStarted(time: AnalyticsListener.EventTime, load: LoadEventInfo, data: MediaLoadData, tries: Int) {
                                    load.uri.lastPathSegment?.takeIf { "p_" in it }?.let(loads::add)
                                }
                            })
                        }
                        for (gone in listOf(false, true)) {
                            round.gone = gone
                            val from = SystemClock.elapsedRealtime()
                            runOnMainSync {
                                loads.clear()
                                player.seekTo(player.currentPosition - 5_000)
                            }
                            val until = from + 6_000
                            var on = false
                            await("back") {
                                on = player.isPlaying && field("seekMs") as Long >= 0
                                on || SystemClock.elapsedRealtime() > until
                            }
                            line += (if (gone) " offline" else " back") + "=${SystemClock.elapsedRealtime() - from}"
                            SystemClock.sleep(2_000)
                            runOnMainSync {
                                if (!on || !player.isPlaying) fail("stopped") else if (loads.first().startsWith("1080p").not()) fail("back in a lower quality, $loads")
                            }
                        }
                    } else if (next) {
                        // Into the credits, with autoplay on: the next one's opening is got ready, after the seek bar's frames.
                        runOnMainSync { player.seekTo(150_000) }
                        await("credits") { player.isPlaying && player.currentPosition >= 150_000 }
                        var asked = 0
                        var still = 0L
                        await("quiet") {
                            val now = SystemClock.elapsedRealtime()
                            if (round.requests.get() != asked || round.active.get() > 0) still = now
                            asked = round.requests.get()
                            now - still > 2_000
                        }
                        val from = SystemClock.elapsedRealtime()
                        round.opened = from
                        runOnMainSync { fragment.javaClass.getDeclaredMethod("nextEpisode").apply { isAccessible = true }.invoke(fragment) }
                        await("next episode") { player.isPlaying && player.currentPosition in 1L..60_000L }
                        line += " next=${SystemClock.elapsedRealtime() - from} ready=$asked"
                    } else {
                        await("24 s buffered", trackStalls = true) { player.bufferedPosition >= (plan.at + 24) * 1_000 }
                        line += " filled=${SystemClock.elapsedRealtime() - opened} stalled=$stalled"
                        peak = round.peak.get() // a seek's cut-off requests and its own can overlap
                        val estimate = ((field("bandwidth\$delegate") as Lazy<*>).value as androidx.media3.exoplayer.upstream.BandwidthMeter).bitrateEstimate
                        runOnMainSync { line += " height=${player.videoFormat?.height} bitrate=${player.videoFormat?.bitrate} estimate=$estimate" }
                        val seeking = SystemClock.elapsedRealtime()
                        runOnMainSync { player.seekTo(181_000) }
                        await("seek") { player.isPlaying && player.currentPosition >= 181_000 && field("seekMs") as Long >= 0 }
                        val resumed = SystemClock.elapsedRealtime() - seeking
                        line += " seek=${field("seekMs")} resumed=$resumed"
                        if (checkName == "streamoff" && ready.isNotEmpty()) fail("the title page fetched $ready")
                        if (checkName == "streamopen") {
                            // What Play waits for, the picture's and the sound's: 2.5 s, which the first segment may not have left.
                            val needed = (plan.at / 4..(plan.at * 1_000 + (2_750 * plan.speed).toLong()) / 4_000).map { "_${"$it".padStart(3, '0')}.ts" }
                            val opening = round.files().filter { file -> needed.any(file::endsWith) || file == "fa.srt" }
                            if (plan.soon == null && ready != opening) fail("the title page fetched $ready, and $opening was played")
                            if (opening.size != needed.size * 2 + 1) fail("the opening was not kept: $opening")
                            round.served.forEach { (path, sent) ->
                                val file = path.substringAfterLast('/')
                                if (file in opening && sent.get() > dir.resolve(file).length()) fail("$file came twice")
                            }
                            if (stalled > 0) fail("stopped after it had started")
                        }
                        if (plan.after > 0 && started > 6_000) fail("Play waited on a connection that was gone")
                        // Auto goes by what its connections get together, and after a seek by what one gets.
                        if (plan.link == Link.HELD && plan.playlist == "auto") {
                            if (estimate < 4_000_000) fail("a better quality's first segment came alone")
                            if (resumed > 4_000) fail("a seek waited for a quality too good for one connection")
                        }
                        // One connection carries it there, whatever a small first segment looked like.
                        if (plan.quiet && round.bytes(dir, "1080p_045") == 0L) fail("a seek went to a quality below what one connection carries")
                    }
                    if (disk || next || back) peak = round.peak.get()
                    val repeated = round.repeated(dir)
                    line += " peak=$peak refused=${round.refused} warmed=$warmed requests=${round.requests} video=${round.bytes(dir, "240p", "720p", "1080p") / 1024} audio=${round.bytes(dir, "192k") / 1024} repeated=${repeated / 1024}"
                    if (peak !in plan.connections) fail("$peak connections, expected ${plan.connections}")
                    report.appendLine(line)
                } finally {
                    runOnMainSync {
                        page.finish()
                        opens?.finish()
                    }
                    // The next round starts from what this one measured, which it keeps as it goes.
                    val until = SystemClock.elapsedRealtime() + 5_000
                    while (opens?.isDestroyed == false && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20)
                    SystemClock.sleep(550)
                }
            }
        } catch (e: Throwable) {
            result = Activity.RESULT_CANCELED
            report.appendLine(e.stackTraceToString())
        } finally {
            runOnMainSync {
                clientField.set(Api, original)
                Settings.privateViewing = wasPrivate
                Settings.bufferPercent = originalPercent
                Settings.saveData = originalSaver
                Settings.autoplay = originalAutoplay
            }
            prefs.edit().remove("bandwidth").commit()
        }
        val status = if (result == Activity.RESULT_OK) "PASS" else "FAIL"
        finish(result, Bundle().apply { putString("stream", "$status: $report") })
    }
}
