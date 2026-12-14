package com.doxigo.tv30

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import okio.source
import org.json.JSONObject

internal object StreamTiming {
    private const val ORIGIN = "https://video.invalid"

    private enum class Link { DELAYED, SHARED, FAST }

    private class Sample(val link: Link) {
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val bytes = AtomicLong()
        val duplicates get() = counts.filterKeys { it.endsWith(".ts") }.values.sumOf { it.get() - 1 }
    }

    fun run(test: Instrumentation, checkName: String) = with(test) {
        val links = checkName == "streamlinks"
        val disk = checkName == "streamdisk"
        val dir = targetContext.cacheDir.resolve("flow")
        val original = Api.http
        val clientField = Api::class.java.getDeclaredField("http").apply { isAccessible = true }
        val wasPrivate = Settings.privateViewing
        val originalPercent = Settings.bufferPercent
        val originalSaver = Settings.saveData
        val report = StringBuilder()
        val samples = ConcurrentHashMap<String, Sample>()
        val segment = Regex("[0-9]{3}\\.ts")
        val client = original.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            val name = url.pathSegments.last()
            val file = dir.resolve(name)
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            val sample = samples[url.pathSegments.first()]
            if (sample == null || url.host != "video.invalid" || !(name == "index.m3u8" || name.matches(segment)) || !file.isFile) {
                return@addInterceptor response.code(404).body("".toResponseBody()).build()
            }
            sample.counts.getOrPut(url.encodedPath) { AtomicInteger() }.incrementAndGet()
            val current = sample.active.incrementAndGet()
            sample.peak.updateAndGet { maxOf(it, current) }
            val mode = sample.link
            SystemClock.sleep(if (mode == Link.FAST) 3 else 120)
            val source = object : ForwardingSource(file.source()) {
                var closed = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (name.endsWith(".ts")) when (mode) {
                        Link.SHARED -> SystemClock.sleep(45L * sample.active.get())
                        Link.DELAYED -> SystemClock.sleep(6)
                        Link.FAST -> Unit
                    }
                    return super.read(sink, minOf(8192L, byteCount)).also { if (it > 0 && name.endsWith(".ts")) sample.bytes.addAndGet(it) }
                }
                override fun close() {
                    if (!closed) sample.active.decrementAndGet()
                    closed = true
                    super.close()
                }
            }
            response.code(200).body(source.buffer().asResponseBody(null, file.length())).build()
        }.build()
        var result = Activity.RESULT_OK
        try {
            check(!Api.loggedIn && dir.resolve("index.m3u8").exists())
            runOnMainSync {
                clientField.set(Api, client)
                Settings.privateViewing = true
            }
            val modes = when {
                links -> listOf(Link.SHARED, Link.SHARED, Link.FAST, Link.FAST, Link.DELAYED, Link.DELAYED)
                checkName == "streamfast" -> List(10) { Link.FAST }
                disk -> List(3) { Link.DELAYED }
                else -> List(4) { Link.DELAYED }
            }
            modes.forEachIndexed { round, mode ->
                val sample = Sample(mode)
                val counts = sample.counts
                Settings.saveData = links && round == 4
                Settings.bufferPercent = when {
                    disk -> 100
                    links && round == 5 -> 0
                    else -> 25
                }
                val id = 78200 + round
                val key = System.nanoTime().toString()
                samples[key] = sample
                val url = "$ORIGIN/$key/index.m3u8"
                val stream = JSONObject("""{"hls":[{"info":{"file_id":"$id"},"file":{"m3u8":"$url"},"options":{}}]}""")
                if (!Settings.saveData) runBlocking { Buffering.warm(targetContext, url) }
                runOnMainSync { Api.keepStream(id, true, stream) }
                val intent = PlayerActivity.intent(targetContext, id, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val host = startActivitySync(intent) as PlayerActivity
                try {
                    val fragment = host.supportFragmentManager.findFragmentById(android.R.id.content) as PlayerFragment
                    fun field(key: String) = fragment.javaClass.getDeclaredField(key).apply { isAccessible = true }.get(fragment)
                    val player = field("player") as ExoPlayer
                    val opened = field("openedAt") as Long
                    var stalls = 0
                    var playing = false
                    fun await(label: String, trackStalls: Boolean = false, condition: () -> Boolean) {
                        val until = SystemClock.elapsedRealtime() + 35000
                        do {
                            var ready = false
                            runOnMainSync {
                                if (trackStalls && playing && !player.isPlaying) stalls++
                                playing = player.isPlaying
                                ready = condition()
                            }
                            if (ready) return
                            SystemClock.sleep(10)
                        } while (SystemClock.elapsedRealtime() < until)
                        error("Timed out at $label. Requests: $counts")
                    }
                    runOnMainSync { player.volume = 0f }
                    await("first frame") { player.isPlaying && field("firstFrameMs") as Long >= 0 }
                    val started = SystemClock.elapsedRealtime() - opened
                    val first = field("firstFrameMs")
                    if (disk) {
                        runOnMainSync { player.pause() }
                        await("memory full") { !player.isLoading && player.bufferedPosition >= 110_000 }
                        val memory = SystemClock.elapsedRealtime() - opened
                        await("180 s cached") { Buffering.bufferedPosition(player) >= 180_000 }
                        val cached = SystemClock.elapsedRealtime() - opened
                        val repeated = counts.filterValues { it.get() > 1 }.keys.map { it.substringAfterLast('/') }
                        report.appendLine("round=$round memory=$memory cached=$cached disk=${cached - memory} peak=${sample.peak} duplicates=${sample.duplicates} bytes=${sample.bytes} repeated=$repeated")
                        return@forEachIndexed
                    }
                    await("24 s buffered", trackStalls = true) { player.bufferedPosition >= 24_000 }
                    val filled = SystemClock.elapsedRealtime() - opened
                    val transferred = sample.bytes.get()
                    val parallel = sample.peak.get()
                    val manifests = counts.filterKeys { it.endsWith(".m3u8") }.values.sumOf { it.get() }
                    val seeking = SystemClock.elapsedRealtime()
                    runOnMainSync { player.seekTo(180_000) }
                    await("seek") { player.isPlaying && player.currentPosition >= 180_000 && field("seekMs") as Long >= 0 }
                    val resumed = SystemClock.elapsedRealtime() - seeking
                    report.appendLine("round=$round mode=$mode first=$first playing=$started filled=$filled seek=${field("seekMs")} resumed=$resumed playlists=$manifests peak=$parallel duplicates=${sample.duplicates} bytes=$transferred stalls=$stalls")
                } finally {
                    runOnMainSync { host.finish() }
                    waitForIdleSync()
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
            }
        }
        val status = if (result == Activity.RESULT_OK) "PASS" else "FAIL"
        finish(result, Bundle().apply { putString("stream", "$status: $report") })
    }
}
