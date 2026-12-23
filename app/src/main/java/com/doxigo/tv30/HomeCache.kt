package com.doxigo.tv30

import java.io.File

/**
 * What home was last drawn from (home_stream, the menu, Continue Watching and My List), kept in
 * filesDir so the next launch draws home at once while the fresh answers are on their way
 * (HomeFragment.load). Each answer is a file whose first line says whose home it is and in which
 * language; anything else there, or no file at all, is a miss. Each catalogue's first page is kept
 * here too ([archive], GridFragment.archive), and goes with the rest at sign-out (forgetSession).
 */
object HomeCache {
    const val HOME = "home"
    const val MENU = "menu"
    const val WATCHING = "continue"
    const val WATCHLIST = "watchlist"

    /**
     * The first page of [slug]'s titles in [order]. Null for a slug that is no plain name: it comes
     * from the server, and names a file here.
     */
    // ponytail: never trimmed, about 60 KB for each catalogue and order ever opened; drop the oldest if 30nama's few dozen genres grow into hundreds.
    fun archive(slug: String, order: String): String? =
        "archive-$slug-$order".takeIf { slug.isNotEmpty() && slug.all { c -> c.isLetterOrDigit() || c == '-' } }

    /** Raised when what a file holds changes shape, so an older build's files read as misses. */
    private const val FORMAT = 1

    /**
     * Whose home, in which language: the account, or any guest. Signed in without knowing who
     * (the user call has never answered) is no one's, and nothing is kept.
     */
    fun key(loggedIn: Boolean, userId: String?, language: String): String? = when {
        !loggedIn -> "$FORMAT guest $language"
        userId.isNullOrBlank() -> null
        else -> "$FORMAT user $userId $language"
    }

    fun read(dir: File, key: String, part: String): String? = runCatching {
        dir.resolve("$part.json").bufferedReader().use { file -> if (file.readLine() == key) file.readText() else null }
    }.getOrNull()

    /** Whole or not at all: a write cut short (the TV switched off) leaves the last whole one in place. */
    @Synchronized // two visits to one catalogue can both be writing its page
    fun write(dir: File, key: String, part: String, json: String) {
        runCatching {
            dir.mkdirs()
            val next = dir.resolve("$part.tmp")
            next.writeText("$key\n$json")
            next.renameTo(dir.resolve("$part.json"))
        }
    }
}
