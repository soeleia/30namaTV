package com.doxigo.tv30

import androidx.media3.exoplayer.upstream.BandwidthMeter
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDownloadsTest {
    @Test fun warmThePlayersQualityAndAudioWithinTheDecoderCap() {
        val file = JSONObject("""{"file":{"m3u8":[
            {"label":"1080p","default":"https://fixture.test/full.m3u8"},
            {"label":"720p","default":"https://fixture.test/stereo.m3u8","6ch":"https://fixture.test/surround.m3u8"},
            {"label":"480p","default":"https://fixture.test/low.m3u8"}
        ]}}""")
        assertEquals("https://fixture.test/surround.m3u8", Playlists.initial(file, "1080p", "6ch", 720))
        assertEquals("https://fixture.test/full.m3u8", Playlists.initial(file, "1080p", "6ch", null))
        assertNull(Playlists.initial(JSONObject(), "Auto", "default", null))
    }

    @Test fun handOverOnceForTheSameSignedUrlAndSessionWithinFiveMinutes() {
        val handoff = Handoff<String>(Executor { it.run() })
        fun ready(url: String) = handoff.ready(url, 1, 50) { "read $url" }
        ready("a?token=1")
        assertNull(handoff.take("a?token=2", 1, 100))
        assertEquals("read a?token=1", handoff.take("a?token=1", 1, 100))
        assertNull(handoff.take("a?token=1", 1, 101))
        ready("b")
        assertNull(handoff.take("b", 2, 51))
        ready("b")
        assertEquals("read b", handoff.take("b", 1, 300_050))
        ready("b")
        assertNull(handoff.take("b", 1, 300_051))
        // One that failed is the player's to ask for itself.
        handoff.ready("c", 1, 50) { throw IOException() }
        assertNull(handoff.take("c", 1, 51))
        // Titles looked at and left don't pile up.
        repeat(7) { ready("$it") }
        assertNull(handoff.take("0", 1, 51))
        assertEquals("read 1", handoff.take("1", 1, 51))
    }

    @Test fun leadWithWhatThePlayerWillChoose() {
        fun sound(channels: Int) = """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="audio",CHANNELS="$channels",URI="$channels.m3u8""""
        fun quality(height: Int, bitrate: Int) = "#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1,BANDWIDTH=$bitrate,RESOLUTION=1920x$height,AUDIO=\"a\"\n$height.m3u8"
        val master = listOf("#EXTM3U", sound(2), quality(480, 800_000), sound(6), quality(1080, 5_000_000), quality(720, 2_000_000)).joinToString("\n")
        fun order(bitrate: Long, cap: Int? = null, tv: Boolean = false) =
            Playlists.lead(master, bitrate, cap, tv).lines().filter { it.isNotEmpty() }.also {
                assertEquals("#EXTM3U", it.first())
                assertEquals("each line once", master.lines().sorted(), it.sorted())
            }.mapNotNull { Regex("(\\w+)\\.m3u8").find(it)?.groupValues?.get(1) }
        fun qualities(order: List<String>) = order.filter { it.length > 1 }
        assertEquals(listOf("720", "480", "1080"), qualities(order(4_200_000)))
        assertEquals(listOf("1080", "480", "720"), qualities(order(9_000_000)))
        assertEquals("what this TV can't decode is never it", "720", qualities(order(9_000_000, cap = 720)).first())
        assertEquals("the lowest, when the line is too slow for any", "480", qualities(order(100_000)).first())
        assertEquals("the lowest, when it can decode none", "480", qualities(order(100_000, cap = 240)).first())
        // The player takes the most channels on a TV, the first listed elsewhere.
        assertEquals(listOf("6", "2"), order(4_200_000, tv = true).filter { it.length == 1 })
        assertEquals(listOf("2", "6"), order(4_200_000).filter { it.length == 1 })
        val media = "#EXTM3U\n#EXTINF:3,\na.ts\n#EXT-X-ENDLIST\n"
        assertEquals(media, Playlists.lead(media, 1, null, true))
    }

    @Test fun askForFewerAtOnceAfterTheServerTurnsOneDown() {
        val meter = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BandwidthMeter::class.java)) { _, _, _ -> 6_000_000L } as BandwidthMeter
        val downloads = PlaybackDownloads(meter)
        fun after(what: () -> Unit) = what().let { downloads.limit }
        assertEquals("three of the four it asked for together count once", 2, after { repeat(3) { downloads.refused(4) } })
        assertEquals("alone, it was not for being one too many", 2, after { downloads.refused(1) })
        assertEquals(1, after { downloads.refused(2) })
        assertEquals(1, after { repeat(9) { downloads.came() } })
        assertEquals("one more after ten that came", 2, after { downloads.came() })
        assertEquals("ten in a row", 2, after { downloads.came(9); downloads.refused(1); downloads.came(9) })
        assertEquals("never more than the most", 4, after { repeat(50) { downloads.came() } })
    }

    @Test fun fetchAsManyAtOnceAsWillAllBeHereInTime() {
        fun together(bufferMs: Long, tookMs: Long, before: Int = 1, most: Int = 4) = PlaybackDownloads.together(bufferMs, 4_000, tookMs, before, most)
        assertEquals("near and fast: nothing to gain", 1, together(60_000, 100))
        assertEquals("far away, with film to spare", 4, together(20_000, 700))
        assertEquals("sound has its own most", 2, together(20_000, 700, most = 2))
        assertEquals("little left: the next one alone", 1, together(1_500, 1_500))
        assertEquals("run dry: the two it needs to go on", 2, together(0, 1_500))
        assertEquals("slower than it plays: the others may each come as fast", 2, together(3_000, 6_000))
        // Four at once in the time of one is a line that carries four; in four times that, one shared by them.
        assertEquals(4, together(8_000, 5_000, before = 4))
        assertEquals(2, together(8_000, 12_000, before = 4))
        for (buffer in 0L..60_000L step 500) for (took in 50L..20_000L step 250) for (before in 1..4)
            assertTrue(together(buffer, took, before) in 1..4)
    }
}
