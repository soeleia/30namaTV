package com.doxigo.tv30

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList
import java.io.InterruptedIOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/**
 * Gets the segments a playing film needs next onto the disk before the player asks: its loaders
 * fetch one at a time, a round trip each, and no faster than one connection goes. The picture and
 * its sound come from a loader each, by turns, so each has a [Lane] of its own. And what the player
 * chooses its quality by, as that depends on how many come at once.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackDownloads(private val meter: BandwidthMeter) : Player.Listener, BandwidthMeter by meter {
    private val executor = Dispatchers.IO.limitedParallelism(PICTURE + SOUND).asExecutor()

    /** The last playlists the player read, by address: Auto goes from one quality's to another's as it plays. */
    private val playlists = object : LinkedHashMap<String, HlsMediaPlaylist>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HlsMediaPlaylist>?) = size > 8
    }
    /** Where the film's sound is, when it is apart from the picture; and [sound], the one being played. */
    @Volatile var sounds = emptyList<String>()
        private set
    @Volatile var sound: String? = null
        private set
    /** The picture's, in the quality last asked for. */
    @Volatile private var picture: String? = null

    /**
     * How many of the picture's segments may come at once. Fewer after the server turns one down, as
     * some do past so many connections, and one more again after every [STEADY] that come.
     */
    @Volatile var limit = PICTURE
        private set
    private var steady = 0

    /** Where the film was, and when, and how fast it moves: not at all while it is paused or has run dry. */
    private class Playhead(private val us: Long, val speed: Float, private val moving: Boolean) {
        private val since = SystemClock.elapsedRealtime()
        fun us() = us + if (moving) ((SystemClock.elapsedRealtime() - since) * 1000 * speed).toLong() else 0L
    }

    /** Null until the film plays, from its start or after a seek: the segment that waits on gets the whole line. */
    private var playhead: Playhead? = null
    val playing @Synchronized get() = playhead != null
    /** From a seek, or another film put on, until it plays; and where to. */
    @Volatile private var seeking = false
    @Volatile private var sought = 0L
    private val coming = LinkedHashMap<Uri, Download>()

    /** What one connection gets, in bits a second: by the last of the picture's segments to come with no other beside it, or any since that came faster. */
    @Volatile private var alone = Long.MAX_VALUE

    /** What [meter] went by to begin with; and until it has measured something itself, how fast the title page got the film's opening. */
    private val initial = meter.bitrateEstimate
    @Volatile private var opened: Long? = null

    /** What a film's first segment comes at, and the first after a seek. */
    val starting get() = minOf(meter.bitrateEstimate, alone)

    /**
     * All that comes at once, together. But a film waiting on one segment plays sooner in a quality
     * one connection can carry, and goes up from there: on a throttled line, 1.5 s after a seek, not 6.
     * Back over what it has just played it waits for nothing, and keeps its quality.
     */
    override fun getBitrateEstimate() = expected().let { if (it == initial) opened ?: it else it }

    private fun expected() = if (seeking && !onDisk()) starting else meter.bitrateEstimate

    /**
     * For Auto, whose first choice goes by what the title page's did. How fast the opening came, which
     * may be known by then, counts from the next one on: or the player would throw that opening away.
     */
    val selections = object : AdaptiveTrackSelection.Factory() {
        override fun createAdaptiveTrackSelection(group: TrackGroup, tracks: IntArray, type: Int, meter: BandwidthMeter, checkpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>) =
            super.createAdaptiveTrackSelection(group, tracks, type, object : BandwidthMeter by meter {
                private var chosen = false
                override fun getBitrateEstimate() = if (chosen) meter.bitrateEstimate else expected().also { chosen = true }
            }, checkpoints)
    }

    /** The film is on disk from where the seek went, in the quality it was playing. */
    private fun onDisk(): Boolean {
        val playlist = playlist(picture ?: return false) ?: return false
        val at = playlist.segments.indexOfLast { it.relativeStartTimeUs <= sought }
        return (at until at + PICTURE).mapNotNull(playlist::wholeSegmentUri).all(Buffering::onDisk)
    }

    /** What the film plays at. */
    @Volatile var speed = 1f
        private set

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        speed = playbackParameters.speed
    }

    /** The player has just read [playlist] from [url]. */
    @Synchronized
    fun read(url: String, playlist: HlsPlaylist) {
        if (playlist is HlsMultivariantPlaylist) {
            sounds = playlist.audios.map { it.url.toString() }
            limit = PICTURE
        } else if (playlist is HlsMediaPlaylist && playlist.hasEndTag) playlists[url] = playlist
    }

    @Synchronized
    fun playlist(url: String) = playlists[url]

    /** Told of at once, where [onEvents] waits for the main thread to be free: the loaders may ask for the new place before that. */
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (newPosition.mediaItem != oldPosition.mediaItem) picture = null
        sought = newPosition.positionMs * 1000
        seeking = true
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) return
        if (Settings.bufferPercent <= 0 || Settings.saveData) return stop()
        val now = Playhead(player.currentPosition * 1000, player.playbackParameters.speed, player.isPlaying)
        when (player.playbackState) {
            Player.STATE_READY -> synchronized(this) {
                playhead = now
                seeking = false
            }
            // Run dry, it goes on from where it stands. A seek starts over, unless it lands in what is already here.
            Player.STATE_BUFFERING -> synchronized(this) {
                playhead = now.takeIf { playhead != null && (!events.contains(Player.EVENT_POSITION_DISCONTINUITY) || player.totalBufferedDuration > 0) }
                if (playhead == null) drop { true } else seeking = false
            }
            else -> stop()
        }
    }

    /** The server turned down one of [among] that were to come at once. */
    @Synchronized
    fun refused(among: Int) {
        steady = 0
        if (among > 1) limit = minOf(limit, (among + 1) / 2)
    }

    /** It turned down the player's own request: what is on its way beside it makes room for the next try. */
    @Synchronized
    fun refused() {
        refused(if (coming.values.any { it.running }) limit else 1)
        drop { true }
    }

    /** This many came, with none turned down. */
    @Synchronized
    fun came(count: Int = 1) {
        steady += count
        if (steady < STEADY) return
        steady = 0
        limit = minOf(limit + 1, PICTURE)
    }

    @Synchronized
    fun stop() {
        seeking = false
        playhead = null
        drop { true }
    }

    private fun drop(which: (Download) -> Boolean) = coming.values.filter(which).forEach {
        it.cancel()
        coming.remove(it.uri)
    }

    /** One of the player's loaders: where it is in its playlist, and how fast its segments come. */
    inner class Lane {
        private var asked: Uri? = null
        private var url: String? = null
        private var index = 0
        /** How many were coming at once, when the last was asked for, and how long one took. */
        private var together = 1
        @Volatile private var took = 0L

        /** The loader's own requests. */
        val measure = Measure()

        /**
         * The loader has read a segment to its end, and closed it: only then is it measured. Off the disk
         * it tells nothing, but for the last the title page put there: then the loader goes by how that came
         * ([opening]), as if it had asked for it itself, and the film, from [atUs], has all it waits for.
         */
        fun done(opening: Measure? = null, atUs: Long = 0) {
            val measure = listOfNotNull(measure, opening).firstOrNull { it.ms > 0 } ?: return
            came()
            took = measure.ms
            if (together > 1) return
            // A film's first can be asked for before its playlist is read.
            if (url == null) synchronized(this@PlaybackDownloads) { asked?.let(::find) }
            if (url == null || url in sounds) return
            alone = measure.rate
            if (measure !== opening) return
            // As [meter] has it, not by one so small that it shows the distance: films open on black.
            if (measure.bytes >= 512 shl 10 || measure.ms >= 2_000) opened = measure.rate
            synchronized(this@PlaybackDownloads) { if (playhead == null && !seeking) playhead = Playhead(atUs, speed, true) }
        }

        /** The loader is about to read [spec]: what follows is sent for, and [spec] waited for if it is on its way. */
        fun beforeRead(spec: DataSpec, sources: CacheDataSource.Factory) {
            measure.ms = 0 // the last one may have been cut off
            asked = spec.uri
            if (!wholeSegment(spec)) return
            val here = synchronized(this@PlaybackDownloads) {
                coming.remove(spec.uri).also { sendFor(spec.uri, sources) }
            }
            here?.await()
        }

        private fun sendFor(uri: Uri, sources: CacheDataSource.Factory) {
            val playlist = find(uri)
            val most = if (url in sounds) SOUND.also { sound = url } else PICTURE.also { picture = url }
            val next = playlist?.let { (index + 1 until index + most).mapNotNull(it::wholeSegmentUri) }.orEmpty()
            // After a seek, or in another quality, the others are no use to it.
            drop { it.lane === this && it.uri !in next }
            val before = together
            together = 1
            val playhead = playhead?.takeIf { !seeking && took > 0 } ?: return
            val segment = playlist?.segments?.get(index) ?: return
            val wanted = together(((segment.relativeStartTimeUs - playhead.us()) / 1000 / playhead.speed).toLong(),
                (segment.durationUs / 1000 / playhead.speed).toLong(), took, before, (most * limit / PICTURE).coerceAtLeast(1))
            for (uri in next.take(wanted - 1)) coming.getOrPut(uri) { Download(uri, this, sources.createDataSourceForDownloading()) }
            together = 1 + coming.values.count { it.lane === this }
        }

        /** The playlist [uri] is in, and its place there: after the last one, or wherever a seek or another quality has gone. */
        private fun find(uri: Uri): HlsMediaPlaylist? {
            val address = uri.toString()
            fun HlsMediaPlaylist.has(at: Int) = segments.getOrNull(at)?.url?.let(address::endsWith) == true && wholeSegmentUri(at) == uri
            if (playlists[url]?.has(index + 1) == true) index++
            else url = playlists.entries.firstOrNull { (_, read) ->
                index = read.segments.indices.firstOrNull { read.has(it) } ?: -1
                index >= 0
            }?.key
            return playlists[url]
        }

        /** One sent for ahead is on disk. Its connection had others beside it, and would get as much alone or more. */
        fun arrived(measure: Measure) {
            if (measure.ms == 0L) return
            came()
            took = measure.ms
            if (url !in sounds) alone = maxOf(alone, measure.rate)
        }
    }

    private inner class Download(val uri: Uri, val lane: Lane, source: CacheDataSource) {
        private val among = limit
        private val measure = Measure().also(source::addTransferListener)
        private val writer = CacheWriter(source, DataSpec(uri), null, null)
        private val work = FutureTask {
            // The player's own request goes out first: over the connection that is open, and ahead of
            // this one at a server that turns the last down.
            Thread.sleep(50)
            Buffering.priority.add(C.PRIORITY_PLAYBACK)
            try {
                writer.cache()
                lane.arrived(measure)
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                // The connection it came over would be refused again, and be the player's next.
                if (e.responseCode == 403) Buffering.cdn.connectionPool.evictAll()
                refused(among)
                throw e
            } finally {
                Buffering.priority.remove(C.PRIORITY_PLAYBACK)
            }
        }.also {
            executor.execute {
                it.run()
                Thread.interrupted() // cancelled, it would leave this to whatever runs on the thread next
            }
        }

        val running get() = !work.isDone

        fun cancel() {
            writer.cancel()
            work.cancel(true)
        }

        /** Blocks the loader until this is on disk. Failed, or with nothing coming for two seconds, the loader fetches the rest itself. */
        fun await() {
            try {
                do {
                    val had = measure.bytes
                    try {
                        return work.get(2, TimeUnit.SECONDS)
                    } catch (_: TimeoutException) { }
                } while (measure.bytes > had)
                cancel()
            } catch (e: ExecutionException) {
                // A connection that dropped, or was turned down, is the next one's to make good. A full disk holds no more of them.
                if (e.cause !is HttpDataSource.HttpDataSourceException) limit = 1
            } catch (_: CancellationException) {
            } catch (_: InterruptedException) {
                cancel()
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
        }
    }

    /**
     * What the last whole segment took over the network, the wait for its answer included; 0 for one
     * off the disk. A request cut off ends here too, so it is for the reader to say it got to the end.
     */
    class Measure : TransferListener {
        private var started = 0L
        @Volatile var bytes = 0L
            private set
        var ms = 0L
        val rate get() = bytes * 8_000 / ms

        override fun onTransferInitializing(source: DataSource, spec: DataSpec, network: Boolean) {
            if (!network) return
            started = SystemClock.elapsedRealtime()
            bytes = 0
        }

        override fun onBytesTransferred(source: DataSource, spec: DataSpec, network: Boolean, count: Int) {
            if (network) bytes += count
        }

        override fun onTransferEnd(source: DataSource, spec: DataSpec, network: Boolean) {
            if (network && wholeSegment(spec)) ms = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1)
        }

        override fun onTransferStart(source: DataSource, spec: DataSpec, network: Boolean) = Unit
    }

    companion object {
        /** The most segments coming at once, the player's own included. Sound's are an eighth the size. */
        const val PICTURE = 4
        const val SOUND = 2
        /** This many in a row with none turned down, some 20 s of film. */
        private const val STEADY = 10

        private fun wholeSegment(spec: DataSpec) = spec.position == 0L && spec.length == C.LENGTH_UNSET.toLong() &&
            spec.httpMethod == DataSpec.HTTP_METHOD_GET && spec.uri.lastPathSegment?.endsWith(".ts", true) == true

        /** Segments of [lengthMs] that come this fast alone leave nothing to gain. */
        fun quick(tookMs: Long, lengthMs: Long) = tookMs * 20 < lengthMs

        /**
         * How many segments to have coming at once, when the film has [bufferMs] left before the
         * one asked for, which plays [lengthMs], and the last took [tookMs] with [before] at once:
         * as many as would all be here by then even if they came no faster together than one by
         * one. Where the viewer's own line is the limit, the film so never waits for one because of
         * another; where it is the distance, or what one connection gets, each adds its full speed.
         * Two when it has run dry, which is what it needs to go on, and where one at a time can't keep up.
         */
        fun together(bufferMs: Long, lengthMs: Long, tookMs: Long, before: Int, most: Int): Int {
            if (before == 1 && quick(tookMs, lengthMs)) return 1
            val each = tookMs.toFloat() / before
            return (bufferMs * 0.75f / each).roundToInt()
                .coerceAtLeast(if (bufferMs <= 0 || each >= lengthMs) 2 else 1).coerceAtMost(most)
        }
    }
}

/** Segment [at]'s address when it is a file of its own, unencrypted, that starts before [untilUs]. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun HlsMediaPlaylist.wholeSegmentUri(at: Int, untilUs: Long = Long.MAX_VALUE): Uri? {
    val part = segments.getOrNull(at) ?: return null
    if (part.hasGapTag || part.relativeStartTimeUs >= untilUs || part.byteRangeLength >= 0 ||
        part.fullSegmentEncryptionKeyUri != null || part.drmInitData != null) return null
    return UriUtil.resolveToUri(baseUri, part.url).takeIf { it.lastPathSegment?.endsWith(".ts", true) == true }
}
