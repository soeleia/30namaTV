package com.doxigo.tv30

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

// ---- Watched: which episodes this TV has seen, for their tiles. ----

/**
 * 30nama keeps one point per title (`continue_watching`: the last file and how far in it got), and
 * its `stream` answer says nothing of the others, so which episodes were seen is kept here, by file
 * id: the furthest point reached, the length, and whether it was seen through, past its credits mark
 * (95% of it without one). The player writes it as it reports progress, and wherever a `stream`
 * answer brings the server's point it is folded in ([seed]), so an episode finished on another
 * device counts too. The last [CAP] files, in app-private preferences; a debug build's read-only
 * switch (Api.call) is for the account, and this is not it.
 */
object Watched {
    const val CAP = 2000
    private const val KEY = "files"
    private const val RECORD = "file."
    /** Less than a minute in is a stray press, not a start: no bar for it. */
    const val STARTED = 60L

    data class Entry(val furthest: Long, val duration: Long, val done: Boolean, val manual: Boolean = false) {
        /** The tile's bar: full once seen, else how far in, from a minute in and with a known length; null for none. */
        val progress: Float? get() = when {
            done -> 1f
            duration > 0 && furthest >= STARTED -> furthest.toFloat() / duration
            else -> null
        }

        /** Whole minutes after the furthest point, rounded up, for a started one ([progress] short of full). */
        val minutesLeft: Int? get() = if (done || progress == null) null else maxOf(1, ((duration - furthest + 59) / 60).toInt())
    }

    /** Where a file counts as seen: its credits mark ([end]) unless that lies past its [duration], else 95% of it; null knowing neither. */
    fun line(end: Long?, duration: Long): Long? =
        end?.takeIf { duration <= 0 || it < duration } ?: (duration * 95 / 100).takeIf { it > 0 }

    /** [old] once a viewing reached [at] seconds of [duration] (0: not known, the old one kept), [end] its credits mark. Seen stays seen. */
    fun merge(old: Entry?, at: Long, duration: Long, end: Long?): Entry {
        val furthest = maxOf(old?.furthest ?: 0, at)
        val length = duration.takeIf { it > 0 } ?: old?.duration ?: 0
        return Entry(furthest, length, old?.done == true || line(end, length)?.let { furthest >= it } == true)
    }

    /** [entry] as [id]'s, now the newest, the oldest past [CAP] dropped. */
    fun put(history: LinkedHashMap<String, Entry>, id: String, entry: Entry): String? {
        history.remove(id)
        history[id] = entry
        return if (history.size > CAP) history.keys.first().also { history.remove(it) } else null
    }

    /** Old versions stored the whole history as a single string, oldest first. */
    internal fun legacy(text: String) = text.lineSequence().mapNotNull { line ->
        val (id, at, duration, done) = line.split(' ').takeIf { it.size == 4 } ?: return@mapNotNull null
        id to Entry(at.toLongOrNull() ?: 0, duration.toLongOrNull() ?: 0, done == "1")
    }.toMap(LinkedHashMap())

    internal fun encode(order: Long, entry: Entry) =
        "$order ${entry.furthest} ${entry.duration} ${if (entry.done) 1 else 0} ${if (entry.manual) 1 else 0}"

    internal fun restore(values: Map<String, *>): LinkedHashMap<String, Entry> {
        val ordered = sortedMapOf<Long, Pair<String, Entry>>()
        for ((key, value) in values) {
            if (!key.startsWith(RECORD) || value !is String) continue
            val (order, at, duration, done, manual) = value.split(' ').takeIf { it.size == 5 } ?: continue
            val entry = Entry(at.toLongOrNull() ?: continue, duration.toLongOrNull() ?: continue, done == "1", manual == "1")
            ordered[order.toLongOrNull() ?: continue] = key.removePrefix(RECORD) to entry
        }
        return ordered.values.toMap(LinkedHashMap())
    }

    /** After the initial read, only the main thread touches this map. */
    private var history: LinkedHashMap<String, Entry>? = null
    private var sequence = 0L

    private fun prefs(context: Context) = context.getSharedPreferences("watched", Context.MODE_PRIVATE)

    @Synchronized
    internal fun warm(context: Context, session: Long) {
        if (Api.sessionId == session) history(context)
    }

    @Synchronized
    private fun history(context: Context): LinkedHashMap<String, Entry> {
        history?.let { return it }
        val store = prefs(context)
        val old = store.getString(KEY, null)
        if (old == null) {
            sequence = store.getLong("order", 0)
            return restore(store.all).also { history = it }
        }
        val entries = legacy(old)
        val edit = store.edit().remove(KEY)
        for ((id, entry) in entries) edit.putString(RECORD + id, encode(++sequence, entry))
        edit.putLong("order", sequence).apply()
        history = entries
        return entries
    }

    internal fun snapshot(context: Context, postId: Int) = Resume(HashMap(history(context)), prefs(context).getString("left.$postId", null))

    fun of(context: Context, file: JSONObject): Entry? = file.str("info", "file_id")?.let { history(context)[it] }

    /** Forgets everything: the history is the signed-in account's, kept on this TV. */
    @Synchronized
    fun clear(context: Context) {
        history = LinkedHashMap()
        sequence = 0
        prefs(context).edit().clear().apply()
    }

    // apply() queues disk writes in edit order, including clear() on sign-out.
    private fun SharedPreferences.Editor.store(all: LinkedHashMap<String, Entry>, id: String, entry: Entry) {
        put(all, id, entry)?.let { remove(RECORD + it) }
        putString(RECORD + id, encode(++sequence, entry))
    }

    fun mark(context: Context, files: List<JSONObject>, done: Boolean) {
        val all = history(context)
        val edit = prefs(context).edit()
        for (file in files) {
            val id = file.str("info", "file_id") ?: continue
            edit.store(all, id, Entry(0, all[id]?.duration ?: 0, done, manual = true))
        }
        edit.putLong("order", sequence).apply()
    }

    /** Keep the furthest point and, on this TV only, the exact point a title was left at. */
    fun record(context: Context, file: JSONObject, at: Long, duration: Long, postId: Int? = null) {
        val id = file.str("info", "file_id") ?: return
        val all = history(context)
        val end = file.endMark
        val entry = merge(all[id], at, duration, end)
        val store = prefs(context)
        val position = postId?.let {
            val past = line(end, entry.duration)?.let { boundary -> at >= boundary } == true
            "$id $at ${if (past) 1 else 0}".takeUnless { it == store.getString("left.$postId", null) }
        }
        if (entry == all[id] && position == null) return
        val edit = store.edit()
        if (entry != all[id]) {
            edit.store(all, id, entry)
            edit.putLong("order", sequence)
        }
        if (position != null) edit.putString("left.$postId", position)
        edit.apply()
    }

    /**
     * The server's point, a `stream` answer's [saved] `continue_watching`, folded in: its file, how far
     * in, and the length its `progress` (%) implies when this TV has none of its own.
     */
    fun seed(context: Context, files: List<JSONObject>, saved: JSONObject?) {
        val id = saved?.str("file_id") ?: return
        if (Settings.privateViewing || history(context)[id]?.manual == true) return
        val file = files.firstOrNull { it.str("info", "file_id") == id } ?: return
        val at = saved.optLong("time").takeIf { it > 0 } ?: return
        val progress = saved.optDouble("progress") // NaN without it
        val length = of(context, file)?.duration?.takeIf { it > 0 } ?: if (progress > 0) (at * 100 / progress).toLong() else 0
        record(context, file, at, length)
    }

    /**
     * Whether this TV last left [postId] past its file's credits ([record]): a film left there is
     * finished, and one started again is not. A point kept before that was written ("id seconds")
     * goes by whether its file was ever seen through.
     */
    fun leftSeen(context: Context, postId: Int): Boolean {
        val left = prefs(context).getString("left.$postId", null)?.split(' ') ?: return false
        return left.getOrNull(2)?.let { it == "1" } ?: (history(context)[left[0]]?.done == true)
    }

    internal class Resume(private val entries: Map<String, Entry>, private val left: String?) {
        operator fun get(file: JSONObject): Entry? = entries[file.str("info", "file_id")]

        fun point(files: List<JSONObject>, saved: JSONObject?): Pair<Int, Long>? {
            val ids = files.map { it.str("info", "file_id") }
            val point = resumePoint(ids, saved, left)
            val index = point?.first ?: 0
            return if (entries[ids.getOrNull(index)]?.manual == true) index to 0L else point
        }

        fun start(files: List<JSONObject>, index: Int, seconds: Long): Pair<Int, Long> {
            val file = files.getOrNull(index) ?: return index to seconds
            val entry = get(file)
            if (entry?.manual == true && entry.done) {
                val next = (index + 1 until files.size).firstOrNull { get(files[it])?.done != true }
                return (next ?: index) to 0L
            }
            val end = line(file.endMark, entry?.duration ?: 0)
            return afterCredits(end, files.size, index, seconds) { get(files[it])?.done == true }
        }
    }

    fun resumePoint(context: Context, postId: Int, files: List<JSONObject>, saved: JSONObject?) =
        Resume(history(context), prefs(context).getString("left.$postId", null)).point(files, saved)

    /**
     * Where a title picks up, as an index into its file [ids] and a second: the server's [saved]
     * `continue_watching` or where this TV [left] it ("fileId seconds", then [record]'s mark), whichever is further along (a
     * later file, else a later second); null with neither. The server's point lags: its times all
     * land on 30 s and episodes left part-way can come back at 0, so the TV's own exact point goes,
     * unless another device has since moved the title further on. A film has one file, so either
     * point holds for it whatever file id it was saved with.
     */
    fun resumePoint(ids: List<String?>, saved: JSONObject?, left: String?): Pair<Int, Long>? {
        fun at(id: String?, seconds: Long) = (ids.indexOf(id).takeIf { id != null && it >= 0 } ?: 0.takeIf { ids.size == 1 })?.let { it to seconds }
        val server = saved?.let { at(it.str("file_id"), it.optLong("time")) }
        val tv = left?.split(' ')?.takeIf { it.size >= 2 }?.let { (id, seconds) -> seconds.toLongOrNull()?.let { at(id, it) } }
        return listOfNotNull(server, tv).maxWithOrNull(compareBy({ it.first }, { it.second }))
    }

    fun upNext(context: Context, files: List<JSONObject>, index: Int, seconds: Long) =
        Resume(history(context), null).start(files, index, seconds)

    /**
     * The file of [postId]'s [files] it goes on to from where it was left ([nextFile]), the server's
     * [saved] point folded in first as the player folds it, so the two agree; null for none.
     */
    fun next(context: Context, postId: Int, files: List<JSONObject>, saved: JSONObject?): JSONObject? {
        seed(context, files, saved)
        val (index, seconds) = resumePoint(context, postId, files, saved) ?: return null
        return upNext(context, files, index, seconds).first.takeIf { it != index }?.let(files::get)
    }
}
