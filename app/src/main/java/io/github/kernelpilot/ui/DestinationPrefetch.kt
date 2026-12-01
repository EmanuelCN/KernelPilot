package io.github.kernelpilot.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/** Owned by navigation effects. The mutex also covers a public read that has not returned yet. */
internal class DestinationPrefetch {
    private class Request(val key: String)

    private val worker = Mutex()
    private val queued = HashMap<String, Request>()
    private val loads = MutableStateFlow(0)
    val foregroundLoads = loads.asStateFlow()

    fun navigationChanged() {
        synchronized(queued) { queued.clear() }
    }

    suspend fun <T> foreground(key: String, block: suspend () -> T): T {
        loads.update { it + 1 }
        // The real load immediately takes over this destination, borrowing a completed preview
        // from the section cache if available. It never waits behind a speculative syscall.
        synchronized(queued) { queued.remove(key) }
        try {
            return block()
        } finally {
            loads.update { it - 1 }
        }
    }

    suspend fun prepare(
        keys: List<String>,
        allowed: () -> Boolean,
        prepare: suspend (String, () -> Boolean) -> Unit,
        failed: (String, Exception) -> Unit = { _, _ -> },
    ) {
        val requests = synchronized(queued) {
            keys.asSequence().distinct().take(2).filterNot(queued::containsKey).map { key ->
                Request(key).also { queued[key] = it }
            }.toList()
        }
        if (requests.isEmpty()) return
        try {
            worker.withLock {
                for (request in requests) {
                    delay(100)
                    if (loads.value != 0 || !allowed()) break
                    val idle = {
                        loads.value == 0 && allowed() &&
                            synchronized(queued) { queued[request.key] === request }
                    }
                    if (!idle()) continue
                    coroutineContext.ensureActive()
                    try {
                        withTimeoutOrNull(450) {
                            prepare(request.key, idle)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed(request.key, e)
                    }
                }
            }
        } finally {
            synchronized(queued) {
                requests.forEach { if (queued[it.key] === it) queued.remove(it.key) }
            }
        }
    }
}
