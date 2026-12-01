package io.github.kernelpilot.core.io

import java.util.concurrent.ConcurrentHashMap

/**
 * Memory of kernel nodes whose read handlers did not return. A timed-out read cannot be ended
 * from userspace when the handler sleeps uninterruptibly, so the only safe response is never to
 * call that handler again automatically. [journaled] records reads of vendor nodes before they
 * start; if the app or the whole device stops during them, the next start quarantines them.
 */
interface NodeGuard {
    fun quarantined(path: String): Boolean
    fun quarantineReason(path: String): String? = null
    fun quarantinedPaths(): Set<String>
    fun quarantine(paths: Collection<String>, reason: String)
    /** Lifts a quarantine after the user explicitly asked to try the node again. */
    fun release(path: String)
    suspend fun <T> journaled(paths: Collection<String>, block: suspend () -> T): T

    /** Process-lifetime guard for tests and callers without storage. */
    class InMemory : NodeGuard {
        val reasons = ConcurrentHashMap<String, String>()
        override fun quarantined(path: String) = reasons.containsKey(path)
        override fun quarantineReason(path: String) = reasons[path]
        override fun quarantinedPaths() = reasons.keys
        override fun quarantine(paths: Collection<String>, reason: String) { paths.forEach { reasons[it] = reason } }
        override fun release(path: String) { reasons.remove(path) }
        override suspend fun <T> journaled(paths: Collection<String>, block: suspend () -> T): T = block()
    }
}
