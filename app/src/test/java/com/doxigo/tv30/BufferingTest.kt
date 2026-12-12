package com.doxigo.tv30

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.TreeSet

class BufferingTest {
    /** A segment as the CDN signs it: the viewer's IPv4, an expiry and a signature in the path. */
    private fun segment(ip: String, expiry: String, signature: String, file: String = "series/p/pre/x.ts") =
        "https://cdn.example/stream/2/5/552065/136993/641187/$ip/$expiry/$signature/$file"

    /** The shape of a real one, its 58-digit signature included. */
    private val signed = segment("135.136.6.98", "1791828263", "30cefca22d9f9502f41da06db2bbe66646b99f9b1759ca5eb6e2715369")

    @Test
    fun dropsTheSignedParts() {
        assertEquals("https://cdn.example/stream/2/5/552065/136993/641187/series/p/pre/x.ts", Buffering.cacheKey(signed))
        // Another stream call: another exit IP, expiry and signature, the same bytes.
        assertEquals(Buffering.cacheKey(signed), Buffering.cacheKey(segment("10.0.0.7", "1791914663", "9f8e7d6c5b4a39281706f5e4d3c2b1a0") + "?token=abc"))
    }

    @Test
    fun leavesOtherUrlsAlone() {
        val plain = "https://cdn.example/stream/2/5/552065/136993/641187/series/p/pre/x.ts"
        assertEquals(plain, Buffering.cacheKey(plain))
        assertEquals(plain, Buffering.cacheKey("$plain?sig=1"))
        // Look-alikes: a short hex, or no expiry, is not the CDN's signature.
        val short = "https://cdn.example/stream/135.136.6.98/1791828263/30cefca2/x.ts"
        assertEquals(short, Buffering.cacheKey(short))
        val noExpiry = "https://cdn.example/stream/135.136.6.98/30cefca22d9f9502f41da06db2bbe66646b99f9b1759ca5eb6e2715369/x.ts"
        assertEquals(noExpiry, Buffering.cacheKey(noExpiry))
    }

    @Test
    fun differentFilesStayApart() {
        assertNotEquals(Buffering.cacheKey(signed), Buffering.cacheKey(signed.replace("/x.ts", "/y.ts")))
        assertNotEquals(Buffering.cacheKey(signed), Buffering.cacheKey(signed.replace("/641187/", "/641188/")))
    }

    private fun cdn(body: ByteArray, type: String, status: Int = 200): Response {
        val request = Request.Builder().url(signed).build()
        val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("OK")
            .body(body.toResponseBody(type.toMediaType())).build()
        val chain = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Interceptor.Chain::class.java)) { _, method, _ ->
            when (method.name) {
                "request" -> request
                "proceed" -> response
                else -> error(method.name)
            }
        } as Interceptor.Chain
        return Buffering.refused.intercept(chain)
    }

    @Test
    fun refusalPageIsA403() {
        val got = cdn("<html><body></body></html>".toByteArray(), "text/html")
        assertEquals(403, got.code)
        assertEquals(0, got.body!!.bytes().size)
        assertEquals(403, cdn("  <!DOCTYPE html>".toByteArray(), "video/mp2t").code)
    }

    @Test
    fun partialSegmentsAndSubtitlesCanStartWithAnAngleBracket() {
        val bytes = byteArrayOf(0x3c, 0x7f, 0, 0x47)
        val partial = cdn(bytes, "video/mp2t", 206)
        assertEquals(206, partial.code)
        assertArrayEquals(bytes, partial.body!!.bytes())
        assertEquals(206, cdn("<html>".toByteArray(), "application/octet-stream", 206).code)
        assertEquals(200, cdn("<i>Welcome</i>".toByteArray(), "text/plain").code)
    }

    @Test
    fun adaptivePreloadOnlyTrimsTheLimitForSteadyTransfers() {
        val preload = Preload()
        val limit = 1_800_000_000L
        val rate = 4_000_000
        repeat(2) { preload.sample(1_000, 1_500_000, 0) }
        preload.sample(1, 200, 0)
        assertNull(preload.throughput(0))
        assertEquals(limit, preload.aheadUs(limit, rate, 1f, 0))
        preload.sample(1_000, 1_500_000, 0)
        assertEquals(12_000_000L, preload.throughput(0))
        assertEquals(180_000_000L, preload.aheadUs(limit, rate, 1f, 0))
        assertEquals(960_000_000L, preload.aheadUs(limit, rate, 2f, 0))
        assertEquals(0L, preload.aheadUs(0, rate, 1f, 0))
        assertEquals(1_000_000L, preload.aheadUs(1_000_000, rate, 1f, 0))
        assertEquals(limit, preload.aheadUs(limit, -1, 1f, 0))
        preload.sample(1_000, 100_000, 0)
        assertEquals(Preload.Link.TIGHT, preload.link(preload.throughput(0), rate, 1f))
        assertEquals(limit, preload.aheadUs(limit, rate, 1f, 0))
        repeat(5) { preload.sample(1_000, 100_000, 0) }
        assertEquals(Preload.Link.SLOW, preload.link(preload.throughput(0), rate, 1f))
        assertNull(preload.throughput(180_001))
    }

    @Test
    fun playbackSpeedChangesBothDemandAndTimeAhead() {
        val preload = Preload()
        repeat(3) { preload.sample(1_000, 750_000, 0) }
        val bps = preload.throughput(0)
        assertEquals(Preload.Link.FAST, preload.link(bps, 4_000_000, 1f))
        assertEquals(Preload.Link.SLOW, preload.link(bps, 4_000_000, 2f))
        assertEquals(30_000L, Preload.playableMs(10_000, 70_000, 2f))
        assertEquals(120_000L, Preload.playableMs(10_000, 70_000, 0.5f))
        assertEquals(0L, Preload.playableMs(75_000, 70_000, 1f))
        preload.interrupted()
        assertNull(preload.throughput(1))
    }

    @Test
    fun trendStartsOverAfterASeekOrNewEpisode() {
        val preload = Preload()
        assertNull(preload.trend("a", 0, 1_000, 1f, 0))
        assertEquals(Preload.Trend.FILLING, preload.trend("a", 5_000, 20_000, 1f, 5_000))
        assertEquals(Preload.Trend.DRAINING, preload.trend("a", 10_000, 15_000, 1f, 10_000))
        assertEquals(Preload.Trend.STEADY, preload.trend("a", 15_000, 15_000, 1f, 15_000))
        assertNull(preload.trend("a", 35_000, 0, 1f, 16_000))
        assertNull(preload.trend("b", 0, 5_000, 1f, 22_000))
    }

    @Test
    fun segmentWindowChecksOnlyTheGapAndRechecksAfterEviction() {
        val watched = mutableMapOf<String, Cache.Listener>()
        var available = 0
        var probes = 0
        val cache = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cache::class.java)) { _, method, args ->
            val key = args[0] as String
            when (method.name) {
                "addListener" -> { assertNull(watched.put(key, args[1] as Cache.Listener)); TreeSet<CacheSpan>() }
                "removeListener" -> { assertEquals(args[1], watched.remove(key)); null }
                "getCachedBytes" -> {
                    probes++
                    if (key.toInt() < available) args[2] else 0L
                }
                else -> error(method.name)
            }
        } as Cache
        val window = SegmentWindow(cache)
        val playlist = Any()
        for (loaded in 0..300) {
            available = loaded
            window.start(playlist, 0)
            for (index in window.next until 300) {
                if (!window.cached(index, index.toString(), 0, 10, (index + 1) * 1_000L)) break
            }
            assertEquals(loaded, window.next)
            assertEquals(loaded * 10L, window.bytes)
        }
        assertEquals(600, probes)
        window.start(playlist, 100)
        assertEquals(200, watched.size)
        assertEquals(2_000L, window.bytes)
        assertFalse(window.cached(300, "300", 0, 10, 301_000))
        assertFalse(window.fits(2_009))
        assertTrue(window.fits(2_010))
        val opening = SegmentWindow(cache)
        assertFalse(opening.cached(0, "999", 0, 20, 1_000))
        assertFalse(opening.fits(2_010 - window.bytes))
        assertTrue(opening.fits(2_020 - window.bytes))
        watched.getValue("150").onSpanRemoved(cache, CacheSpan("150", 0, 10))
        assertTrue(window.evicted)
        window.start(playlist, 100)
        assertFalse(window.evicted)
        assertTrue(watched.isEmpty())
        assertEquals(100, window.next)
        assertTrue(window.cached(100, "100", 0, 5, 101_000))
        assertTrue(window.cached(101, "100", 5, 5, 102_000))
        window.start(playlist, 101)
        assertEquals(setOf("100"), watched.keys)
        window.start(playlist, 90)
        assertEquals(90, window.next)
        assertTrue(watched.isEmpty())
        assertTrue(window.cached(90, "90", 0, 10, 91_000))
        window.start(Any(), 90)
        assertEquals(90, window.next)
        assertTrue(watched.isEmpty())
    }

    @Test
    fun mediaPassesUntouched() {
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:6.0,\nx.ts\n"
        val list = cdn(playlist.toByteArray(), "application/vnd.apple.mpegurl")
        assertEquals(200, list.code)
        assertEquals(playlist, list.body!!.string())
        // A TS segment: 188-byte packets, each opening on the sync byte 0x47.
        val ts = ByteArray(188 * 2) { if (it % 188 == 0) 0x47 else 0x1f }
        val segment = cdn(ts, "video/mp2t")
        assertEquals(200, segment.code)
        assertArrayEquals(ts, segment.body!!.bytes())
    }

    @Test
    fun cachedRefusalPagesGo() {
        // SimpleCache needs Android to open: a stand-in with real span files, as SimpleCache keeps them.
        val dir = Files.createTempDirectory("video").toFile()
        val spans = mutableMapOf<String, TreeSet<CacheSpan>>()
        fun put(key: String, bytes: ByteArray) {
            val file = dir.resolve(key).apply { writeBytes(bytes) }
            spans[key] = TreeSet(listOf(CacheSpan(key, 0, bytes.size.toLong(), 0, file)))
        }
        put("page.ts", "<html><body></body></html>".toByteArray())
        put("x.ts", ByteArray(188 * 8) { if (it % 188 == 0) 0x47 else 0x1f }) // over a kilobyte: never read
        put("tiny.vtt", "WEBVTT\n".toByteArray())
        val cache = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cache::class.java)) { _, method, args ->
            when (method.name) {
                "getKeys" -> spans.keys
                "getCachedSpans" -> spans.getValue(args[0] as String)
                "removeResource" -> { spans.remove(args[0]); null }
                else -> error(method.name)
            }
        } as Cache
        Buffering.dropRefusals(cache)
        assertEquals(setOf("x.ts", "tiny.vtt"), spans.keys)
        dir.deleteRecursively()
    }
}
