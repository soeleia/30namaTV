package com.doxigo.tv30

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object SavedFilters {
    private fun prefs(context: Context) = context.getSharedPreferences("saved_filters", Context.MODE_PRIVATE)
    private fun key(type: String) = if (Api.loggedIn) type else "guest.$type"

    fun clear(context: Context) = prefs(context).edit().clear().apply()

    fun load(context: Context, type: String) = decode(prefs(context).getString(key(type), null))

    fun save(context: Context, type: String, filters: List<Filter>) =
        prefs(context).edit().putString(key(type), encode(filters)).apply()

    internal fun encode(filters: List<Filter>): String = JSONArray().apply {
        filters.filterNot { it.isEmpty }.distinct().forEach { filter ->
            put(JSONObject().put("genre", filter.genre).put("country", filter.country)
                .put("language", filter.language).put("score", filter.score).put("decade", filter.decade))
        }
    }.toString()

    internal fun decode(raw: String?): List<Filter> {
        val entries = raw?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        return entries.objects().map { entry ->
            Filter(entry.str("genre"), entry.str("country"), entry.str("language"),
                entry.optDouble("score").takeIf { it > 0 && it <= 10 },
                entry.optInt("decade").takeIf { it > 0 && it % 10 == 0 })
        }.filterNot { it.isEmpty }.distinct()
    }
}
