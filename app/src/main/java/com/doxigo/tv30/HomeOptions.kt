package com.doxigo.tv30

import android.content.Context
import org.json.JSONObject

internal class HomeOptions(context: Context) {
    private val prefs = context.getSharedPreferences("home", Context.MODE_PRIVATE)

    var instant: Boolean
        get() = prefs.getBoolean("instant_start", false)
        set(value) = prefs.edit().putBoolean("instant_start", value).apply()

    var firstRow: Int
        get() = prefs.getInt("first_row", HomeFragment.TOP)
        set(value) = prefs.edit().putInt("first_row", value).apply()
}

/** Only a complete snapshot can tell NewEpisodes that a series is no longer followed. */
internal suspend fun notifyTitles(fetch: suspend (Int) -> JSONObject?): List<JSONObject>? {
    val titles = linkedMapOf<Int, JSONObject>()
    var pages = 1
    var page = 1
    do {
        val result = fetch(page) ?: return null
        if (result.optInt("page", page) != page) return null
        val posts = result.optJSONArray("posts") ?: return null
        val total = result.optInt("pages", pages)
        if (total < 0 || (page > 1 && total != pages)) return null
        pages = total
        val before = titles.size
        for (i in 0 until posts.length()) {
            val title = posts.optJSONObject(i) ?: return null
            if (title.titleId <= 0) return null
            titles[title.titleId] = title
        }
        if (titles.size == before && pages > 1) return null
        if (page >= pages) return titles.values.toList()
        page++
    } while (true)
}
