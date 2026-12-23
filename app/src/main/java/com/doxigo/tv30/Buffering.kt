package com.doxigo.tv30

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.ParserException
import androidx.media3.common.Player
import androidx.media3.common.PriorityTaskManager
import androidx.media3.common.util.UriUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import java.io.IOException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * How much of a title waits ahead of the picture, in two layers. In memory, ExoPlayer's own buffer,
 * sized to the heap ([loadControl]). On disk, a read-ahead ([prefetch]): the playing variant's
 * segments, and its sound's, fetched ahead of the playhead into a cache the player reads through
 * ([dataSource]), so a VPN that drops for a minute or two plays on from disk. How far ahead is
 * Settings.bufferPercent, a share of what is left of the title, capped by the room the cache has.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
object Buffering {
    /**
     * Video's own connections: the CDN signs every segment URL for the IP that asked for the
     * stream, and behind a VPN or carrier NAT with several exit IPs a connection can leave from the
     * wrong one and get 403 for good. HTTP/1.1 keeps one bad connection from carrying every
     * segment, and the player's 403 policy drops it so the retry dials a fresh one.
     */
    val cdn: OkHttpClient by lazy {
        Api.http.newBuilder().connectionPool(ConnectionPool()).protocols(listOf(Protocol.HTTP_1_1)).addInterceptor(refused).build()
    }

    /**
     * The CDN's refusal is not always a 403: a signature it won't take (another IP's, as when a VPN
     * sends 30nama's API and its video different ways) got 200 and an empty HTML page,
     * `<html><body></body></html>`, for any path (seen 2026-11-22). The player read that as a broken
     * file and offered another quality, and the disk cache kept it as the segment. Here it is the 403
     * it means, which Retry403 and a fresh `stream` answer (PlayerActivity.refresh) handle. A 206
     * can start anywhere in a binary segment, so check only complete responses.
     */
    internal val refused = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code != 200 || !isHtml(response.peekBody(64).string())) return@Interceptor response
        response.close()
        response.newBuilder().code(403).message("Forbidden").body(ByteArray(0).toResponseBody()).build()
    }

    private fun isHtml(text: String) = text.trimStart().let {
        it.startsWith("<html", ignoreCase = true) || it.startsWith("<!doctype html", ignoreCase = true)
    }

    /**
     * The background read-ahead yields to the player and its own [PlaybackDownloads] while it loads.
     */
    val priority = PriorityTaskManager()

    /** A playlist read ahead of the player: where it came from, past any redirect, and what it says. */
    private class Held(val from: Uri, val bytes: ByteArray) {
        /** Null for one the parser can't read, whichever way it says so: that is for the player to report. */
        val playlist: HlsPlaylist? by lazy {
            try { HlsPlaylistParser().parse(from, bytes.inputStream()) } catch (_: Exception) { null }
        }
        /** The picture's and the sound's, for one that only points to others, as every film's does. */
        var next = emptyList<Future<Held?>>()
    }

    private val handoff = Handoff<Held?>(Dispatchers.IO.asExecutor())

    /**
     * Gets ready for Play, without downloading any video ([open] does): the disk cache opened, and
     * the playlists the player goes through for [url] before its first segment, which it then finds
     * here, with a connection each for the picture and the sound already open. Returns the ones it
     * plays, at [speed] over a connection of [bitrate].
     */
    suspend fun warm(context: Context, url: String, speed: Float, bitrate: Long = Settings.bandwidth): List<HlsMediaPlaylist> = withContext(Dispatchers.IO) {
        launch { cache(context.applicationContext) }
        runInterruptible {
            val first = ready(url, (bitrate / speed).toLong(), Util.isTv(context)).get()
            (first?.next?.map { it.get() }?.ifEmpty { listOf(first) }).orEmpty().mapNotNull { it?.playlist as? HlsMediaPlaylist }
        }
    }

    private fun ready(url: String, bitrate: Long, tv: Boolean): Future<Held?> = handoff.ready(url, Api.sessionId, SystemClock.elapsedRealtime()) {
        try {
            playlist(url, bitrate, tv).also { it.playlist }
        } catch (e: IOException) {
            // Play retries through the normal loader, on another connection than one refused.
            if ((e as? HttpDataSource.InvalidResponseCodeException)?.responseCode == 403) cdn.connectionPool.evictAll()
            null
        }
    }

    /**
     * The playlist at [url], straight from the CDN and read as the player reads it: against wherever
     * a redirect led, so its segments resolve to the player's URLs. One that points to others comes
     * with what the player will choose first ([Playlists.lead]), given a [bitrate] to choose by, the
     * film's speed allowed for, and those two on their way: it asks for one after the other. Blocks
     * on the network.
     */
    private fun playlist(url: String, bitrate: Long? = null, tv: Boolean = false): Held {
        val source = upstream.createDataSource()
        val held = DataSourceInputStream(source, DataSpec.Builder().setUri(url).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()).use {
            it.open()
            val body = it.source().buffer()
            if (body.exhausted() || body.request(MOST_PLAYLIST + 1)) throw ParserException.createForMalformedManifest("No playlist is empty, or this long", null)
            Held(source.uri ?: Uri.parse(url), body.readByteArray())
        }
        val text = held.bytes.takeIf { it.size < 64 shl 10 }?.toString(Charsets.UTF_8) ?: return held
        if (bitrate == null || Playlists.QUALITY !in text) return held
        // As AdaptiveTrackSelection reckons it.
        val led = Held(held.from, Playlists.lead(text, (bitrate * AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION).toLong(), Decoders.maxHeight, tv).toByteArray())
        val master = led.playlist as? HlsMultivariantPlaylist ?: return held
        led.next = listOfNotNull(master.variants.firstOrNull()?.url, master.audios.firstNotNullOfOrNull { it.url }).map { ready(it.toString(), bitrate, tv) }
        return led
    }

    /**
     * A file a title page puts on disk for Play, for a film to start at [atUs]: what brings it, and how
     * fast it came. That is for the player only with the [last] of its kind: going by it any sooner, it
     * could choose another quality than the rest of these are in.
     */
    private class Opening(val atUs: Long, val job: Job, val measure: PlaybackDownloads.Measure, val last: Boolean)

    /** The last title page's, by address. */
    @Volatile private var opening = emptyMap<Uri, Opening>()

    /**
     * Puts on disk what the player starts on, [atMs] into [playlists] (see [warm]): as much of the
     * picture and of the sound, at once, as it waits for ([START_MS]), and the film's [subtitle], as
     * it asks for no second segment before that is in. Written in pieces, for a player opened
     * meanwhile to read along ([MediaThroughCache]) rather than ask again; and given up after four
     * seconds with nothing coming, as it would wait on that too. Not with preloading off.
     */
    suspend fun open(context: Context, playlists: List<HlsMediaPlaylist>, atMs: Long, speed: Float, subtitle: String?) = withContext(Dispatchers.IO) {
        opening.values.forEach { it.job.cancel() }
        val cache = cache(context.applicationContext)
        if (cache == null || Settings.bufferPercent <= 0) return@withContext
        val hasty = cdn.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()
        // A little over what it waits for: a segment's last frame starts before the segment ends.
        val untilUs = ((atMs + START_MS * 1.1f * speed) * 1000).toLong()
        val files = playlists.map { list ->
            list.segments.indices.filter { list.segments[it].run { relativeStartTimeUs + durationUs } > atMs * 1000 }.mapNotNull { list.wholeSegmentUri(it, untilUs) }
        } + listOf(listOfNotNull(subtitle?.let(Uri::parse)?.takeIf { it.isMedia() }))
        opening = files.flatMap { uris ->
            val measured = uris.map { it to PlaybackDownloads.Measure() }
            val job = launch {
                if (uris !== files[0]) delay(50) // the picture's first request gets the connection open longest, so the quickest
                for ((uri, measure) in measured) try {
                    val sources = cacheSources(cache).setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache).setFragmentSize(PIECE))
                        .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(hasty).setUserAgent(Api.userAgent).setTransferListener(measure))
                    DiskReader(sources).read(DataSpec.Builder().setUri(uri).setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build())
                } catch (e: IOException) {
                    measure.ms = 0 // cut off, it tells nothing
                    // Play asks for the rest itself, on another connection than one refused.
                    if ((e as? HttpDataSource.InvalidResponseCodeException)?.responseCode == 403) cdn.connectionPool.evictAll()
                    break
                }
            }
            measured.map { (uri, measure) -> uri to Opening(atMs * 1000, job, measure, uri == uris.last()) }
        }.toMap()
    }

    /** Waits for what the title page is getting ready for Play: episodes' frames come after it. */
    suspend fun awaitOpening() = opening.values.forEach { it.job.join() }

    /** Straight to the CDN on [cdn], no disk: playlists, and the seek previews' cut segments (SeekPreview). */
    val upstream by lazy { OkHttpDataSource.Factory(cdn).setUserAgent(Api.userAgent) }

    private val key = CacheKeyFactory { spec -> spec.key ?: cacheKey(spec.uri.toString()) }

    /**
     * A segment's cache key: its URL less what the CDN signs, new with every `stream` call while the
     * bytes stay the same. That is the query, and the `/<viewer's IPv4>/<expiry>/<signature>/` it
     * writes into the path; with them in, a title played again never found what an earlier viewing
     * left on disk. Only those three parts together, so two files never share a key.
     */
    // ponytail: an IPv6 viewer's path keeps its signature (a cache miss, as before); add its shape if 30nama ever serves one.
    fun cacheKey(url: String) = url.substringBefore('?').replaceFirst(SIGNED, "/")

    private val SIGNED = Regex("/\\d{1,3}(?:\\.\\d{1,3}){3}/\\d{10}/[0-9a-f]{32,}/")

    /**
     * ExoPlayer's buffer lives on the Java heap, which a 2 GB TV caps at about 192 MB per app. A
     * third of it (64 MB there) holds a minute and a half of 1080p, and two minutes caps lighter
     * streams (it was 30 s / 48 MB). Loading pauses at the top and resumes at 50 s, which leaves the
     * read-ahead long turns on the connection. Never more than that third: a 32 MB floor took two
     * thirds of a 48 MB heap, and a paused film plus a subtitle search ran out of memory.
     */
    fun loadControl(): LoadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(50_000, 120_000, START_MS, 5_000)
        .setTargetBufferBytes((Runtime.getRuntime().maxMemory() / 3).coerceAtMost(96L shl 20).toInt())
        .build()

    /**
     * Media can use the disk cache. Only playback takes the playlists [warm] got ready, and has the
     * next segments fetched ahead ([PlaybackDownloads]). Episode artwork uses the same cache without either.
     */
    internal fun dataSource(context: Context, playback: PlaybackDownloads? = null): DataSource.Factory {
        val app = context.applicationContext
        val tv = Util.isTv(app)
        val cached by lazy { cache(app)?.let { cacheSources(it).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR) } }
        val ahead by lazy {
            if (playback == null) null else cache(app)?.let {
                val measured = OkHttpDataSource.Factory(cdn).setUserAgent(Api.userAgent).setTransferListener(playback.transferListener)
                cacheSources(it).setUpstreamDataSourceFactory(measured)
            }
        }
        return DataSource.Factory {
            MediaThroughCache(cached?.createDataSource(), upstream.createDataSource(), playback, ahead, tv)
        }
    }

    private fun cacheSources(cache: Cache) =
        CacheDataSource.Factory().setCache(cache).setCacheKeyFactory(key).setUpstreamDataSourceFactory(upstream)

    /**
     * Keeps the read-ahead filled while [player] plays, until the caller's scope ends (the player's
     * screen stopping): the playing variant's segments and its sound's from the playhead on, up to
     * Settings.bufferPercent of what is left of the title or [readAhead] bytes, whichever comes
     * first; then, once [upcoming] names the next file's playlist (near the end, with autoplay),
     * that file's first [OPENING_US], so autoplay starts from disk. It only uses the connection while
     * the player does not ([priority]). Paused, it goes on until the window is full: pausing to let it
     * load is a habit on slow connections. It used to stop 10 minutes into a pause, against one
     * forgotten on a metered connection, but the window already bounds that in bytes (a fast
     * connection filled it inside those 10 minutes anyway); the clock only cut slow connections
     * short, where a 50% window can take over half an hour. Its errors stay here: a 403 three times
     * running (a signature for another exit IP, or an expired one) ends it, anything else backs off,
     * and the player sees neither.
     */
    internal suspend fun prefetch(context: Context, player: ExoPlayer, downloads: PlaybackDownloads, upcoming: () -> String?) {
        val session = Session()
        val listener = BandwidthMeter.EventListener { ms, bytes, _ ->
            session.preload.sample(ms, bytes, SystemClock.elapsedRealtime())
        }
        downloads.addEventListener(Handler(player.applicationLooper), listener)
        sessions[player] = session
        try {
            fill(context, player, session, downloads, upcoming)
            // Diagnostics still work on TVs with too little disk space to preload.
            awaitCancellation()
        } finally {
            downloads.removeEventListener(listener)
            if (sessions[player] === session) sessions.remove(player)
        }
    }

    private suspend fun fill(context: Context, player: ExoPlayer, session: Session, downloads: PlaybackDownloads, upcoming: () -> String?) {
        val cache = withContext(Dispatchers.IO) { cache(context.applicationContext) } ?: return
        // Downloading flavour: waits on a segment the player is writing instead of fetching it twice.
        val sources = cacheSources(cache).setUpstreamPriorityTaskManager(priority)
        val readers = List(TOGETHER) { DiskReader(sources) }
        // The picture's and the sound's, which are apart in 30nama's films: this file's, and the next one's opening.
        val current = List(2) { SegmentWindow(cache) }
        val opening = List(2) { SegmentWindow(cache) }
        var opens: String? = null
        var openings = emptyList<HlsMediaPlaylist>()
        var failures = 0
        var forbidden = 0
        // proceed() lets a task through only while it is the highest one registered, so register.
        priority.add(C.PRIORITY_DOWNLOAD)
        try {
            while (true) {
                runInterruptible(Dispatchers.IO) { priority.proceed(C.PRIORITY_DOWNLOAD) } // the player's turn first
                val percent = Settings.bufferPercent.coerceIn(0, 100)
                val manifest = player.currentManifest as? HlsManifest
                val bitrate = player.videoFormat?.bitrate
                val item = player.currentMediaItem
                val positionUs = player.currentPosition * 1000
                var next = emptyList<DataSpec>()
                var ofPicture = true
                try {
                    // The variant playing now. A film's manifest keeps the one it started on, while
                    // Auto moves with the bandwidth: the variant nearest the playing bitrate is the
                    // one it reads.
                    val playing = bitrate?.let { manifest?.multivariantPlaylist?.nearest(it) }
                    val picture = (playing?.let(downloads::playlist) ?: manifest?.mediaPlaylist)?.takeIf { it.hasEndTag }
                    val apart = manifest?.multivariantPlaylist?.audios.orEmpty().mapNotNull { it.url?.toString() }
                    val sound = downloads.sound?.takeIf { it in apart }?.let(downloads::playlist)
                    if (picture != null) {
                        val limit = (picture.durationUs - positionUs).coerceAtLeast(0) * percent / 100
                        val ahead = if (Settings.adaptivePreload && player.isPlaying)
                            session.preload.aheadUs(limit, bitrate, player.playbackParameters.speed, SystemClock.elapsedRealtime())
                        else limit
                        val (missing, runUs, first) = withContext(Dispatchers.IO) {
                            missing(current, listOfNotNull(picture, sound), positionUs, positionUs + ahead, readAhead)
                        }
                        // The picture on disk cannot play ahead of a sound that is not.
                        session.ready = if (apart.isNotEmpty() && sound == null) null
                        else Ready(item, bitrate, positionUs / 1000, runUs / 1000, current)
                        if (percent > 0) next = missing
                        ofPicture = first
                    } else session.ready = null
                    // This file's window full: the next one's opening, once [upcoming] says so.
                    val room = readAhead - current.sumOf { it.bytes }
                    val url = if (next.isEmpty() && percent > 0 && room > 0 && item == player.currentMediaItem) upcoming() else null
                    if (url != null) {
                        if (url != opens) openings = warm(context, url, downloads.speed, downloads.starting)
                        opens = url.takeIf { openings.isNotEmpty() }
                        if (opens != null) withContext(Dispatchers.IO) { missing(opening, openings, 0, OPENING_US, room) }.let { (missing, _, first) ->
                            next = missing
                            ofPicture = first
                        }
                    }
                    if (next.isEmpty()) {
                        delay(IDLE)
                        continue
                    }
                    if (item != player.currentMediaItem || bitrate != player.videoFormat?.bitrate) continue
                    next = next.take(downloads.limit)
                    val started = SystemClock.elapsedRealtime()
                    val received = coroutineScope { next.mapIndexed { i, spec -> async { readers[i].read(spec) } }.awaitAll().sum() }
                    val now = SystemClock.elapsedRealtime()
                    // Sound's are so small that they show the distance, not what the connection carries.
                    if (ofPicture) session.preload.sample((now - started).toInt(), received, now)
                    downloads.came(next.size)
                    failures = 0
                    forbidden = 0
                } catch (e: PriorityTaskManager.PriorityTooLowException) {
                    // The player started loading mid-segment. The part on disk stays; the next turn resumes it.
                } catch (e: IOException) {
                    if (e is HttpDataSource.InvalidResponseCodeException) downloads.refused(next.size)
                    session.preload.interrupted()
                    if ((e as? HttpDataSource.InvalidResponseCodeException)?.responseCode == 403) {
                        // As the player does: the retry dials a fresh connection. Off the main thread, which
                        // this runs on: closing a TLS socket writes to it, and an older Android kills the app for it.
                        withContext(Dispatchers.IO) { cdn.connectionPool.evictAll() }
                        if (++forbidden == 3) return
                    } else {
                        delay(minOf(++failures * 5_000L, 60_000L))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Whatever else goes wrong in here ends the read-ahead, never the film.
        } finally {
            priority.remove(C.PRIORITY_DOWNLOAD)
            session.ready = null
            withContext(NonCancellable + Dispatchers.IO) { (current + opening).forEach { it.clear() } }
        }
    }

    private class DiskReader(sources: CacheDataSource.Factory) {
        private val source by lazy { sources.createDataSourceForDownloading() }
        private val buffer by lazy { ByteArray(CacheWriter.DEFAULT_BUFFER_SIZE_BYTES) }

        suspend fun read(spec: DataSpec): Long {
            var bytes = 0L
            download(CacheWriter(source, spec, buffer) { _, _, count -> bytes += count })
            return bytes
        }
    }

    /**
     * What to fetch next of [playlists], a film's picture and its sound: the first few segments not
     * on disk of the one that runs out first, between [fromUs] and [toUs] and within [budget] bytes
     * for both. And where that one runs out: how far playback could go on without the connection.
     * And whether it is the picture's, the first of them.
     */
    private fun missing(windows: List<SegmentWindow>, playlists: List<HlsMediaPlaylist>, fromUs: Long, toUs: Long, budget: Long): Triple<List<DataSpec>, Long, Boolean> {
        val left = budget - windows.sumOf { it.bytes }
        return playlists.zip(windows) { playlist, window ->
            val (first, endUs) = nextSegment(window, playlist, fromUs, toUs, left + window.bytes)
            val after = if (first == null) emptyList() else (1 until TOGETHER).mapNotNull { playlist.wholeSegmentUri(window.next + it, toUs) }
            Triple(listOfNotNull(first) + after.map(::DataSpec), endUs, window === windows[0])
        }.minBy { it.second }
    }

    /** Runs [writer] on the IO pool; cancelling the caller stops it at its next read, not at the end of the segment. */
    private suspend fun download(writer: CacheWriter) = coroutineScope {
        // CacheWriter checks its own flag between reads, which a thread interrupt does not set.
        val stop = launch { try { awaitCancellation() } finally { writer.cancel() } }
        try {
            runInterruptible(Dispatchers.IO) { writer.cache() }
        } finally {
            stop.cancel()
        }
    }

    /**
     * Walks [playlist] from [fromUs] through the segments already on disk. Returns the first one that
     * is not, if it starts before [toUs] and within [budget] bytes (else null: the window is
     * full), and where that run on disk ends: how far playback could go on without the connection.
     */
    private fun nextSegment(window: SegmentWindow, playlist: HlsMediaPlaylist, fromUs: Long, toUs: Long, budget: Long): Pair<DataSpec?, Long> {
        val segments = playlist.segments
        val found = segments.binarySearch { if (it.relativeStartTimeUs + it.durationUs <= fromUs) -1 else 1 }
        window.start(playlist, -found - 1)
        for (index in window.next until segments.size) {
            val segment = segments[index]
            val startUs = segment.relativeStartTimeUs
            if (segment.hasGapTag) continue
            // Exactly the request the player makes for it, so both land on one cache entry.
            val spec = DataSpec.Builder().setUri(UriUtil.resolveToUri(playlist.baseUri, segment.url))
                .setPosition(segment.byteRangeOffset).setLength(segment.byteRangeLength).build()
            if (!spec.uri.isMedia()) break // the player would not read it from the cache
            if (!window.cached(index, key.buildCacheKey(spec), spec.position, spec.length, startUs + segment.durationUs)) {
                return spec.takeIf { startUs < toUs && window.fits(budget) } to (window.endUs ?: fromUs)
            }
        }
        return null to (window.endUs ?: fromUs)
    }

    /** The run on disk from where the playhead was ([fromMs]) to [toMs], in [item]'s time, as [prefetch] last saw it. */
    private class Ready(val item: MediaItem?, val bitrate: Int?, val fromMs: Long, val toMs: Long, val windows: List<SegmentWindow>)

    private class Session {
        val preload = Preload()
        var ready: Ready? = null
    }

    private val sessions = mutableMapOf<Player, Session>()

    /**
     * Where the seek bar's loaded band ends: as far as playback could go on without the connection,
     * through the player's own buffer or the read-ahead's run on disk, whichever reaches further.
     * Main thread, as [prefetch] runs.
     */
    fun bufferedPosition(player: Player): Long {
        val run = sessions[player]?.ready?.takeIf {
            it.windows.none { window -> window.evicted } && it.item == player.currentMediaItem && player.currentPosition in it.fromMs..it.toMs &&
                it.bitrate == (player as? ExoPlayer)?.videoFormat?.bitrate
        }
        return maxOf(player.bufferedPosition, run?.toMs ?: 0L)
    }

    fun connectionNote(context: Context, player: ExoPlayer): String {
        val preload = sessions[player]?.preload
        val now = SystemClock.elapsedRealtime()
        val speed = player.playbackParameters.speed
        val bps = preload?.throughput(now)
        val rate = bps?.let { context.getString(R.string.player_bitrate_mbps, it / 1_000_000.0) } ?: context.getString(R.string.player_unknown)
        val status = when (preload?.link(bps, player.videoFormat?.bitrate, speed)) {
            Preload.Link.SLOW -> R.string.connection_slow
            Preload.Link.TIGHT -> R.string.connection_tight
            Preload.Link.FAST -> R.string.connection_fast
            else -> R.string.connection_measuring
        }
        val position = player.currentPosition
        val ahead = Preload.playableMs(position, bufferedPosition(player), speed)
        val trend = when (preload?.trend(player.currentMediaItem, position, ahead, speed, now)) {
            Preload.Trend.FILLING -> R.string.connection_filling
            Preload.Trend.DRAINING -> R.string.connection_draining
            Preload.Trend.STEADY -> R.string.connection_steady
            null -> null
        }
        return context.getString(R.string.connection_rate, rate, context.getString(status)) + "\n" +
            context.getString(R.string.connection_ready, ahead / 1000, trend?.let { " · " + context.getString(it) }.orEmpty())
    }

    /** [url]'s media playlist; a multivariant one leads to its lowest variant. Blocks on the network. */
    fun mediaPlaylist(url: String): HlsMediaPlaylist? = when (val fetched = playlist(url).playlist) {
        is HlsMultivariantPlaylist -> fetched.nearest(0)?.let { playlist(it).playlist as? HlsMediaPlaylist }
        else -> fetched as? HlsMediaPlaylist
    }

    /** The variant nearest [bitrate], the one the player reads at that rate. */
    private fun HlsMultivariantPlaylist.nearest(bitrate: Int) = variants.minByOrNull { abs(it.format.bitrate - bitrate) }?.url?.toString()

    // ---- The disk cache: one per process, as SimpleCache requires. ----

    private var cache: SimpleCache? = null
    private var opened = false
    @Volatile private var capacity = 0L
    /** The read-ahead's share of the cache; the rest is what the playhead has passed, evicted first. */
    private val readAhead get() = capacity * 4 / 5

    /**
     * Made on first use, off the main thread (it measures the disk): a quarter of the free space,
     * our own files counted as free, up to 1 GB; under 64 MB there is no point. Evicted in the order
     * written, not by last read: the segments just ahead were fetched first and wait unread, so true
     * LRU would throw out exactly what plays next, while the oldest writes are what already played.
     */
    // ponytail: sized once per process; a disk that fills up meanwhile only finds out through failed writes, which the player then reads around.
    @Synchronized
    private fun cache(context: Context): SimpleCache? {
        if (!opened) {
            opened = true
            val dir = context.cacheDir.resolve("video")
            val ours = dir.walk().filter { it.isFile }.sumOf { it.length() }
            val bytes = minOf(1L shl 30, (context.cacheDir.usableSpace + ours) / 4)
            if (bytes >= 64L shl 20) {
                capacity = bytes
                cache = SimpleCache(dir, InWriteOrder(bytes), StandaloneDatabaseProvider(context)).also(::dropRefusals)
            }
        }
        return cache
    }

    /**
     * Up to 1.5.8, before [refused], the CDN's refusal page went to disk as the segment it stood
     * for, and as a key leaves the signature out, fresh links read it back: that title failed as a
     * broken file until the entry aged out. Dropped as the cache opens. Only an entry under a
     * kilobyte is read (the page is 26 bytes, a segment hundreds of kilobytes), and no media starts with `<`.
     */
    // ponytail: walks the index at every process's first open, in memory but for those tiny entries; a once-only flag if that ever shows.
    internal fun dropRefusals(cache: Cache) {
        for (key in cache.keys.toList()) {
            val spans = cache.getCachedSpans(key)
            if (spans.sumOf { it.length } > 1024) continue
            val text = spans.firstOrNull { it.position == 0L }?.file?.let { runCatching { it.readText() }.getOrNull() } ?: continue
            if (isHtml(text)) cache.removeResource(key)
        }
    }

    /** The media file at [uri] is on disk, whole. Can wait for the disk: not on the main thread. */
    internal fun onDisk(uri: Uri): Boolean {
        val cache = cache ?: return false
        val key = cacheKey(uri.toString())
        return cache.isCached(key, 0, ContentMetadata.getContentLength(cache.getContentMetadata(key)).takeIf { it > 0 } ?: return false)
    }

    /** How much of the disk video may use, or 0 without room. Measures the disk the first time: not on the main thread. */
    fun capacity(context: Context): Long {
        cache(context.applicationContext)
        return capacity
    }

    /** How far the read-ahead may run, in bytes. Same caveat as [capacity]. */
    fun readAhead(context: Context): Long {
        cache(context.applicationContext)
        return readAhead
    }

    /** What the video cache holds now, in bytes. Blocks on the disk. */
    fun cacheBytes(context: Context): Long = cache(context.applicationContext)?.cacheSpace ?: 0L

    /** Empties the video cache. Blocks on the disk; not while a player is open. */
    fun clearCache(context: Context) {
        val cache = cache(context.applicationContext) ?: return
        cache.keys.toList().forEach(cache::removeResource)
    }

    /** How much the player must hold ahead to start playing, or go on after running dry ([loadControl]). */
    const val START_MS = 2_500

    /** What [open] has the player wait for at a time: half a second over a throttled connection. Each is a file and a database write. */
    private const val PIECE = 128L shl 10

    private const val IDLE = 5_000L
    /** Segments the disk read-ahead fetches at once, while the player loads nothing. */
    private const val TOGETHER = 3
    /** A ten-hour film's, in bytes. More is no playlist. */
    private const val MOST_PLAYLIST = 2L shl 20
    /** How much of the next file the read-ahead loads before it plays. */
    private const val OPENING_US = 30_000_000L

    /** Media files: segments, and the side-loaded subtitles. Never playlists: one kept from an earlier session lists segment URLs whose signatures have expired. */
    private val MEDIA = setOf("ts", "m4s", "mp4", "m4v", "m4a", "aac", "vtt", "srt")

    private fun Uri.isMedia() = lastPathSegment?.substringAfterLast('.', "")?.lowercase() in MEDIA

    /** The LRU evictor with touches off, so a span's age is when it was written. */
    private class InWriteOrder(bytes: Long) : CacheEvictor by LeastRecentlyUsedCacheEvictor(bytes) {
        override fun requiresCacheSpanTouches() = false
    }

    private class MediaThroughCache(
        private val cached: DataSource?, private val direct: DataSource,
        private val playback: PlaybackDownloads?, private val ahead: CacheDataSource.Factory?, private val tv: Boolean,
    ) : DataSource {
        private var open: DataSource? = null
        /** It was read to its end, not cut off. */
        private var ended = false
        /** The title page's, when it brings or brought what is open. */
        private var opening: Opening? = null
        private val lane = playback?.Lane()

        init {
            if (lane != null) cached?.addTransferListener(lane.measure)
        }

        override fun open(dataSpec: DataSpec): Long {
            if (!dataSpec.uri.isMedia()) return if (playback == null) open(direct, dataSpec) else playlist(dataSpec, playback)
            if (ahead != null) lane?.beforeRead(dataSpec, ahead)
            opening = lane?.let { Buffering.opening[dataSpec.uri] }
            val along = ahead?.takeIf { opening?.job?.isActive == true }?.createDataSourceForDownloading()
            if (along != null) lane?.measure?.let(along::addTransferListener)
            return try {
                val length = open(along ?: cached ?: direct, dataSpec)
                // Its server had not answered the title page yet. Now it has, and said how long the file is.
                if (along == null || length != C.LENGTH_UNSET.toLong()) length else {
                    along.close()
                    open(along, dataSpec)
                }
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (dataSpec.uri.lastPathSegment?.endsWith(".ts", true) == true) playback?.refused()
                throw e
            }
        }

        private fun open(source: DataSource, spec: DataSpec): Long {
            open = source
            ended = false
            return source.open(spec)
        }

        private fun playlist(spec: DataSpec, playback: PlaybackDownloads): Long {
            val url = spec.uri.toString()
            val held = handoff.take(url, Api.sessionId, SystemClock.elapsedRealtime()) ?: run {
                // Not what the title page expected: another episode, or quality. A second sound's it never asks for.
                if (url !in playback.sounds) Buffering.opening.values.forEach { it.job.cancel() }
                playlist(url, (playback.bitrateEstimate / playback.speed).toLong(), tv)
            }
            // At the start the player waits for nothing else, so off this thread, on which it is about to
            // read it. While the film plays, it asks for another quality's first segment as soon as it
            // has: known too late, that one came alone, and slow enough to go back to the old quality.
            val read = Runnable { held.playlist?.let { playback.read(url, it) } }
            if (playback.playing) read.run() else Dispatchers.IO.asExecutor().execute(read)
            return open(ByteArrayDataSource(held.bytes), spec.withUri(held.from))
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int) =
            open!!.read(buffer, offset, length).also { ended = it == C.RESULT_END_OF_INPUT }

        override fun getUri(): Uri? = open?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = open?.responseHeaders.orEmpty()
        override fun close() {
            val source = open ?: return
            open = null
            source.close()
            if (ended) lane?.done(opening?.takeIf { it.last }?.measure, opening?.atUs ?: 0)
        }

        override fun addTransferListener(transferListener: TransferListener) {
            cached?.addTransferListener(transferListener)
            direct.addTransferListener(transferListener)
        }
    }
}
