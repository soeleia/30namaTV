package com.doxigo.tv30

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object Playlists {
    fun variants(file: JSONObject) = (file.obj("file")?.opt("m3u8") as? JSONArray).objects()
        .filter { url(file, it, "default") != null }

    fun playable(file: JSONObject) = url(file, null, "default") != null || variants(file).isNotEmpty()

    fun url(file: JSONObject, variant: JSONObject?, audio: String): String? {
        fun valid(value: String?) = value?.takeIf { it.toHttpUrlOrNull() != null }
        if (variant == null) return valid(file.str("file", "m3u8"))
        return valid(variant.str(audio)) ?: valid(variant.str("default"))
            ?: valid(variant.str("2ch")) ?: valid(variant.str("6ch"))
    }
}
