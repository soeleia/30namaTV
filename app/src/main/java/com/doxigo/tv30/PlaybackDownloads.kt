package com.doxigo.tv30

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import java.io.InterruptedIOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/** Overlap whole VOD segments while the player is filling its own buffer. Only the loader waits. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackDownloads(val meter: TransferListener?) : Player.Listener {
    private val executor = Dispatchers.IO.limitedParallelism(AHEAD).asExecutor()
    @Volatile private var active: Window? = null
    @Volatile private var previous: Request? = null
    class Request(val uri: Uri, val latencyMs: Long, val elapsedMs: Long)

    // Per source, so time spent waiting for Media3 to request the next segment never looks like a slow transfer.
    class Measure(private val completed: (Request) -> Unit) : TransferListener {
        private var started = 0L
        private var latency = 0L
        override fun onTransferInitializing(source: DataSource, spec: DataSpec, network: Boolean) {
            if (network) started = SystemClock.elapsedRealtime()
        }

        override fun onTransferStart(source: DataSource, spec: DataSpec, network: Boolean) {
            if (network) latency = SystemClock.elapsedRealtime() - started
        }

        override fun onTransferEnd(source: DataSource, spec: DataSpec, network: Boolean) {
            if (network && wholeSegment(spec)) completed(Request(spec.uri, latency, SystemClock.elapsedRealtime() - started))
        }

        override fun onBytesTransferred(source: DataSource, spec: DataSpec, network: Boolean, bytes: Int) = Unit
    }

    fun measure() = Measure { previous = it }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_LOADING_CHANGED,
                Player.EVENT_TIMELINE_CHANGED, Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_MEDIA_ITEM_TRANSITION,
                Player.EVENT_PLAYBACK_PARAMETERS_CHANGED)) return
        val playlist = (player.currentManifest as? HlsManifest)?.mediaPlaylist
        if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAYBACK_PARAMETERS_CHANGED) || active?.playlist !== playlist) stop()
        if (player.playbackState != Player.STATE_READY || playlist?.hasEndTag != true ||
            Settings.bufferPercent <= 0 || Settings.saveData) return stop()
        // At the memory limit, let the last writes finish before disk read-ahead checks their lengths.
        if (!player.isLoading) return
        if (events.contains(Player.EVENT_IS_LOADING_CHANGED)) stop()
        if (active == null) active = Window(playlist, player.currentPosition * 1000, player.bufferedPosition * 1000,
            Settings.bufferPercent, player.playbackParameters.speed)
    }

    fun stop() {
        val old = active
        active = null
        old?.cancel()
    }

    fun beforeRead(spec: DataSpec, sources: CacheDataSource.Factory) {
        if (wholeSegment(spec)) active?.advance(spec.uri, sources, previous)
    }

    private inner class Window(val playlist: HlsMediaPlaylist, startUs: Long, bufferedUs: Long, percent: Int, val speed: Float) {
        private val untilUs = startUs + (playlist.durationUs - startUs) * percent.coerceAtMost(100) / 100
        private val pending = mutableMapOf<Uri, Download>()
        private var index = (-playlist.segments.binarySearch { if (it.relativeStartTimeUs + it.durationUs <= bufferedUs) -1 else 1 } - 2).coerceAtLeast(0)
        private var stopped = false
        private var waitMs = 0L

        @Synchronized
        fun cancel() {
            stopped = true
            pending.values.forEach { it.cancel() }
            pending.clear()
        }

        private fun segment(at: Int) = playlist.wholeSegmentUri(at, untilUs)

        fun advance(uri: Uri, sources: CacheDataSource.Factory, last: Request?) {
            val download = synchronized(this) {
                if (stopped) return
                if (pending.isEmpty()) {
                    // The manifest can still describe Auto's previous variant. Require consecutive matching requests.
                    index = (index..index + 6).firstOrNull { segment(it) == uri } ?: return cancel()
                    if (last == null || index == 0 || segment(index - 1) != last.uri) return
                    val elapsed = last.elapsedMs
                    if (!canOverlap(last.latencyMs, elapsed, playlist.segments[index - 1].durationUs, speed)) return
                    waitMs = (elapsed * 2).coerceIn(350L, 2_000L)
                }
                if (segment(index) != uri) return cancel()
                index++
                pending[uri]
            }
            if (download != null && !download.ready(waitMs)) return cancel()
            synchronized(this) {
                if (stopped) return
                pending.remove(uri)
                for (at in index until index + AHEAD) {
                    val next = segment(at) ?: break
                    if (next == uri || pending.size >= AHEAD) break
                    pending.getOrPut(next) {
                        Download(CacheWriter(sources.createDataSourceForDownloading(), DataSpec(next), null, null))
                    }
                }
            }
        }
    }

    private inner class Download(val writer: CacheWriter) {
        val work = FutureTask {
            Buffering.priority.add(C.PRIORITY_PLAYBACK)
            try {
                writer.cache()
            } finally {
                Buffering.priority.remove(C.PRIORITY_PLAYBACK)
            }
        }.also { executor.execute(it) }

        fun cancel() {
            writer.cancel()
            work.cancel(true)
        }

        fun ready(timeoutMs: Long): Boolean = try {
            work.get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        } catch (_: ExecutionException) {
            false
        } catch (_: CancellationException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }

    companion object {
        const val AHEAD = 3

        private fun wholeSegment(spec: DataSpec) = spec.position == 0L && spec.length == C.LENGTH_UNSET.toLong() &&
            spec.httpMethod == DataSpec.HTTP_METHOD_GET && spec.uri.lastPathSegment?.endsWith(".ts", true) == true

        // Skip near-instant cache/LAN hits and links where three transfers would crowd out playback.
        fun canOverlap(latencyMs: Long, elapsedMs: Long, durationUs: Long, speed: Float) =
            latencyMs >= 40 && elapsedMs * 1000 * speed * AHEAD < durationUs
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun HlsMediaPlaylist.wholeSegmentUri(at: Int, untilUs: Long): Uri? {
    val part = segments.getOrNull(at) ?: return null
    if (part.hasGapTag || part.relativeStartTimeUs >= untilUs || part.byteRangeLength >= 0 ||
        part.fullSegmentEncryptionKeyUri != null || part.drmInitData != null) return null
    return UriUtil.resolveToUri(baseUri, part.url).takeIf { it.lastPathSegment?.endsWith(".ts", true) == true }
}
