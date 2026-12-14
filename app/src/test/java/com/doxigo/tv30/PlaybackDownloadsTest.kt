package com.doxigo.tv30

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDownloadsTest {
    private val vod = "#EXTM3U\n#EXTINF:3,\na.ts\n#EXT-X-ENDLIST\n".toByteArray()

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

    @Test fun oneUseOnlyForTheOriginalSignedUrlAndSession() {
        val handoff = WarmPlaylist()
        handoff.save("a?token=1", 1, 50, vod)
        assertNull(handoff.take("a?token=2", 1, 100))
        assertSame(vod, handoff.take("a?token=1", 1, 100))
        assertNull(handoff.take("a?token=1", 1, 101))
        handoff.save("b", 1, 50, vod)
        assertNull(handoff.take("b", 2, 51))
        assertNull(handoff.take("b", 1, 52))
        handoff.save("b", 1, 50, vod)
        assertNull(handoff.take("b", 1, 30_051))
    }

    @Test fun acceptMasterPlaylistsButLeaveLiveOversizedOrRefusedResponsesToThePlayer() {
        val handoff = WarmPlaylist()
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=640000\nlow.m3u8\n".toByteArray()
        handoff.save("a", 1, 0, master)
        assertSame(master, handoff.take("a", 1, 1))
        for (bytes in listOf("#EXTM3U\n#EXTINF:3,\na.ts".toByteArray(), "<html></html>".toByteArray(), vod.copyOf(WarmPlaylist.LIMIT + 1))) {
            handoff.save("a", 1, 0, bytes)
            assertNull(handoff.take("a", 1, 1))
        }
    }

    @Test fun onlyOverlapWhenLatencyIsSignificantAndThereIsBandwidthToSpare() {
        assertFalse(PlaybackDownloads.canOverlap(3, 250, 2_000_000, 1f))
        assertTrue(PlaybackDownloads.canOverlap(120, 250, 2_000_000, 1f))
        assertTrue(PlaybackDownloads.canOverlap(120, 400, 2_000_000, 1f))
        assertFalse(PlaybackDownloads.canOverlap(120, 400, 2_000_000, 2f))
        assertFalse(PlaybackDownloads.canOverlap(120, 1_000, 2_000_000, 1f))
    }
}
