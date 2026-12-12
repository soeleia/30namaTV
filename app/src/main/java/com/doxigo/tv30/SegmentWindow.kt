package com.doxigo.tv30

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata

/** Contiguous cached segments of one variant. Evictions can arrive on the player's loader thread. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
internal class SegmentWindow(private val cache: Cache) : Cache.Listener {
    private data class Segment(val index: Int, val key: String, val size: Long, val endUs: Long)
    private val segments = ArrayDeque<Segment>()
    private val keys = HashMap<String, Int>()
    @Volatile var evicted = false
        private set
    private var missingSize = 0L
    private var playlist: Any? = null
    private var first = 0
    val next get() = segments.lastOrNull()?.let { it.index + 1 } ?: first
    val endUs get() = segments.lastOrNull()?.endUs
    var bytes = 0L
        private set

    fun fits(budget: Long) = bytes < budget && missingSize <= budget - bytes

    fun start(playlist: Any, index: Int) {
        if (evicted || playlist !== this.playlist || index < first) clear()
        this.playlist = playlist
        while (segments.isNotEmpty() && segments.first().index < index) {
            val segment = segments.removeFirst()
            bytes -= segment.size
            release(segment.key)
        }
        first = index
    }

    fun cached(index: Int, key: String, position: Long, length: Long, endUs: Long): Boolean {
        // Several byte ranges can share one cache entry. Watch before measuring to catch concurrent removals.
        val count = keys[key] ?: 0
        if (count == 0) cache.addListener(key, this)
        keys[key] = count + 1
        val size = if (length >= 0) length else ContentMetadata.getContentLength(cache.getContentMetadata(key)) - position
        if (size <= 0 || cache.getCachedBytes(key, position, size) < size) {
            missingSize = size.coerceAtLeast(0)
            release(key)
            return false
        }
        missingSize = 0L
        segments.addLast(Segment(index, key, size, endUs))
        bytes += size
        return true
    }

    private fun release(key: String) {
        val left = keys.getValue(key) - 1
        if (left > 0) keys[key] = left else {
            keys.remove(key)
            cache.removeListener(key, this)
        }
    }

    fun clear() {
        for (key in keys.keys) cache.removeListener(key, this)
        keys.clear()
        segments.clear()
        bytes = 0
        missingSize = 0L
        evicted = false
        playlist = null
        first = 0
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) { evicted = true }
    override fun onSpanAdded(cache: Cache, span: CacheSpan) = Unit
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) = Unit
}
