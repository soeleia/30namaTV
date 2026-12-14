package com.doxigo.tv30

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
}

/** One handoff from Details to Play. Segment URLs inside the playlist can expire. */
internal class WarmPlaylist {
    private class Entry(val url: String, val session: Long, val time: Long, val bytes: ByteArray)
    private var entry: Entry? = null

    @Synchronized
    fun save(url: String, session: Long, time: Long, bytes: ByteArray) {
        if (bytes.size > LIMIT) return
        val text = bytes.toString(Charsets.UTF_8)
        if (text.startsWith("#EXTM3U") && ("#EXT-X-ENDLIST" in text || "#EXT-X-STREAM-INF:" in text)) {
            entry = Entry(url, session, time, bytes)
        }
    }

    @Synchronized
    fun take(url: String, session: Long, time: Long): ByteArray? {
        val saved = entry ?: return null
        if (session != saved.session || time - saved.time !in 0..30_000L) {
            entry = null
            return null
        }
        if (saved.url != url) return null
        entry = null
        return saved.bytes
    }

    companion object {
        const val LIMIT = 512 * 1024
    }
}
