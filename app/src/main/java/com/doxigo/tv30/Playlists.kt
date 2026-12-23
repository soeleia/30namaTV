package com.doxigo.tv30

import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object Playlists {
    fun variants(file: JSONObject) = (file.obj("file")?.opt("m3u8") as? JSONArray).objects()
        .filter { url(file, it, "default") != null }

    fun playable(file: JSONObject) = url(file, null, "default") != null || variants(file).isNotEmpty()

    fun initial(file: JSONObject, quality: String, audio: String, cap: Int?): String? {
        val variants = variants(file)
        val selected = Settings.pickQuality(variants.map { it.str("label") }, quality, cap)
        return url(file, variants.getOrNull(selected), audio)
    }

    fun url(file: JSONObject, variant: JSONObject?, audio: String): String? {
        fun valid(value: String?) = value?.takeIf { it.toHttpUrlOrNull() != null }
        if (variant == null) return valid(file.str("file", "m3u8"))
        return valid(variant.str(audio)) ?: valid(variant.str("default"))
            ?: valid(variant.str("2ch")) ?: valid(variant.str("6ch"))
    }

    /**
     * [master] with what the player is about to choose listed first: the quality Auto starts in on
     * [bitrate] of connection, none taller than [cap], and on a [tv] the sound with the most channels.
     * Before it can choose, the player loads the first of each it finds; when it then chose another,
     * all of that was for nothing and it began again, a second or two into the wait.
     */
    fun lead(master: String, bitrate: Long, cap: Int?, tv: Boolean): String {
        fun String.number(name: Regex) = name.find(this)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val sounds = master.lines().filter { SOUND in it }.sortedByDescending { if (tv) it.number(CHANNELS) else 0 }.iterator()
        // What goes for the whole playlist, then a part to each quality, its address in it.
        val parts = master.lines().joinToString("\n") { if (SOUND in it) sounds.next() else it }.split(QUALITY)
        val qualities = parts.drop(1).ifEmpty { return master }
        val playable = qualities.filter { cap == null || it.number(HEIGHT) <= cap }.ifEmpty { qualities }
        val first = playable.filter { it.number(BITRATE) <= bitrate }.maxByOrNull { it.number(BITRATE) } ?: playable.minBy { it.number(BITRATE) }
        return (listOf(parts.first(), first) + (qualities - first)).joinToString(QUALITY) { it.trimEnd() + "\n" }
    }

    const val QUALITY = "#EXT-X-STREAM-INF:"
    private const val SOUND = "TYPE=AUDIO"
    private val BITRATE = Regex("(?:^|,)\\s*BANDWIDTH=(\\d+)")
    private val HEIGHT = Regex("RESOLUTION=\\d+x(\\d+)")
    private val CHANNELS = Regex("CHANNELS=\"(\\d+)")
}

/**
 * What the player is about to ask for, got ready before it does: it takes each in place of a request
 * of its own, still on its way or not. Once, and within the five minutes the `stream` answer they
 * are signed with is kept (Api.keepStream).
 */
internal class Handoff<T>(private val executor: Executor) {
    private class Entry<T>(val session: Long, val time: Long, val work: FutureTask<T>)
    /** The last title's three, a playlist and the two it leads to, and the one's before it still coming in. */
    private val entries = object : LinkedHashMap<String, Entry<T>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<T>>?) = size > 6
    }

    @Synchronized
    fun ready(url: String, session: Long, time: Long, get: () -> T): Future<T> =
        FutureTask(get).also {
            entries[url] = Entry(session, time, it)
            executor.execute(it)
        }

    /** Waits for one on its way, a few seconds. Null for one that failed or hangs, or was never here: the player asks for itself. */
    fun take(url: String, session: Long, time: Long): T? {
        val entry = synchronized(this) { entries.remove(url) } ?: return null
        if (session != entry.session || time - entry.time !in 0..5 * 60_000L) return null
        return try {
            entry.work.get(4, TimeUnit.SECONDS)
        } catch (_: ExecutionException) {
            null
        } catch (_: TimeoutException) { // over a connection that is gone, which OkHttp would learn in 30
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }
}
