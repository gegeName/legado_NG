package io.legado.app.integration.listresult

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

internal class ListCoverRequests(private val now: () -> Long) {
    private val parallelism = Semaphore(3)
    private val locks = Array(32) { Mutex() }
    private val misses = LinkedHashMap<String, Long>(256, 0.75f, true)

    suspend fun load(
        key: String,
        read: () -> String?,
        mayFetch: () -> Boolean,
        fetch: suspend () -> String?,
        write: (String) -> Unit,
    ): String? = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
        orNull(read)?.takeIf(String::isNotBlank)?.let { return@withLock it }
        if (synchronized(misses) { (misses[key] ?: Long.MIN_VALUE) > now() }) return@withLock null
        parallelism.withPermit {
            if (!mayFetch()) return@withPermit null
            val cover = orNull { fetch() }?.trim()
                ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }
            if (cover != null) {
                synchronized(misses) { misses.remove(key) }
                orNull { write(cover) }
            } else synchronized(misses) {
                misses[key] = now() + 60_000L
                if (misses.size > 256) misses.remove(misses.keys.first())
            }
            cover
        }
    }
}

private inline fun <T> orNull(block: () -> T): T? = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    null
}
