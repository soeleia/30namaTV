package com.doxigo.tv30

import kotlin.math.abs

internal class Preload {
    enum class Link { MEASURING, SLOW, TIGHT, FAST }
    enum class Trend { FILLING, DRAINING, STEADY }

    private data class Sample(val ms: Int, val bytes: Long, val at: Long) {
        val bps get() = bytes * 8_000 / ms
    }

    private val transfers = ArrayDeque<Sample>()

    fun sample(ms: Int, bytes: Long, now: Long) {
        if (ms <= 0 || bytes < 16 * 1024) return
        if (transfers.size == 5) transfers.removeFirst()
        transfers.addLast(Sample(ms, bytes, now))
    }

    fun interrupted() = transfers.clear()

    // Measure network transfers only. The meter starts with a previous session's estimate.
    fun throughput(now: Long): Long? {
        while (transfers.isNotEmpty() && now - transfers.first().at > 180_000) transfers.removeFirst()
        if (transfers.size < 3) return null
        return transfers.sumOf { it.bytes } * 8_000 / transfers.sumOf { it.ms.toLong() }
    }

    fun link(bps: Long?, videoBps: Int?, speed: Float): Link {
        if (bps == null || videoBps == null || videoBps <= 0) return Link.MEASURING
        val demand = videoBps * speed
        return when {
            bps < demand -> Link.SLOW
            bps < demand * 1.25 || transfers.any { it.bps < demand } -> Link.TIGHT
            else -> Link.FAST
        }
    }

    fun aheadUs(limitUs: Long, videoBps: Int?, speed: Float, now: Long): Long {
        val bps = throughput(now) ?: return limitUs
        if (videoBps == null || link(bps, videoBps, speed) != Link.FAST) return limitUs
        val seconds = if (bps >= videoBps * speed * 2) 180 else 480
        return minOf(limitUs, (seconds * speed * 1_000_000).toLong())
    }

    companion object {
        fun playableMs(position: Long, buffered: Long, speed: Float): Long =
            ((buffered - position).coerceAtLeast(0) / speed.toDouble()).toLong()
    }

    private var item: Any? = null
    private var previousAt = 0L
    private var previousPosition = 0L
    private var previousAhead = 0L
    private var previousSpeed = 0f
    private var trend: Trend? = null

    fun trend(item: Any?, position: Long, ahead: Long, speed: Float, now: Long): Trend? {
        val elapsed = now - previousAt
        val reset = item != this.item || previousSpeed != speed || elapsed > 10_000 ||
            position < previousPosition || position - previousPosition > elapsed * speed + 1_000
        if (!reset && elapsed < 5_000) return trend
        trend = when {
            reset -> null
            abs(ahead - previousAhead) < 2_000 -> Trend.STEADY
            ahead > previousAhead -> Trend.FILLING
            else -> Trend.DRAINING
        }
        this.item = item
        previousAt = now
        previousPosition = position
        previousAhead = ahead
        previousSpeed = speed
        return trend
    }
}
