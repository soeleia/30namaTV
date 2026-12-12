package com.doxigo.tv30

import java.io.InterruptedIOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/** At most two small range reads, owned by a single preview extractor. */
internal class PreviewReads<K>(private val executor: Executor) {
    private val reads = mutableMapOf<K, FutureTask<ByteArray?>>()

    @Synchronized
    fun offer(key: K, read: () -> ByteArray?) {
        if (key in reads || reads.size >= 2) return
        val task = FutureTask(read)
        reads[key] = task
        executor.execute(task)
    }

    /** Only the media loader waits. A failed lookahead falls back to the normal request. */
    fun take(key: K): ByteArray? {
        val task = synchronized(this) { reads[key] } ?: return null
        return try {
            task.get()
        } catch (_: ExecutionException) {
            null
        } catch (_: CancellationException) {
            throw InterruptedIOException()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } finally {
            synchronized(this) { if (reads[key] === task) reads.remove(key) }
        }
    }

    @Synchronized
    fun clear() {
        reads.values.forEach { it.cancel(true) }
        reads.clear()
    }
}
