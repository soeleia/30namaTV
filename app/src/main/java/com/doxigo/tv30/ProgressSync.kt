package com.doxigo.tv30

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Coalesce pending progress, including intentional rewinds, in playback order. Main thread only. */
internal object ProgressSync {
    private data class Point(val post: Int, val file: String, val seconds: Long, val duration: Long, val token: String?)
    private val pending = linkedMapOf<Pair<Int, String>, Point>()
    private var sending: Point? = null

    fun clear() {
        pending.clear()
        sending = null
    }

    fun send(post: Int, file: JSONObject, seconds: Long, duration: Long) {
        val id = file.str("info", "file_id") ?: return
        val point = Point(post, id, seconds, duration, file.str("options", "token"))
        val key = post to id
        pending.remove(key)
        if (sending == point && pending.isEmpty()) return
        pending[key] = point
        if (sending != null) return
        val session = Api.sessionId
        Api.accountScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
            while (session == Api.sessionId && pending.isNotEmpty()) {
                val next = pending.remove(pending.keys.first()) ?: break
                sending = next
                try {
                    if (!Settings.privateViewing) Api.observer(next.post, next.file, Api.accountId, next.seconds, next.duration, next.token)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Local history is authoritative until the next report.
                } finally {
                    if (session == Api.sessionId) sending = null
                }
            }
        }
    }
}
