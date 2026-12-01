package io.github.kernelpilot.data

import androidx.core.util.AtomicFile
import io.github.kernelpilot.core.io.NodeGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class NodeSafetyState(
    val quarantined: Map<String, String> = emptyMap(),
    val kernel: String = "",
    /** Vendor nodes being read right now. Still present at the next start means the read never finished. */
    val inflight: Set<String> = emptySet(),
)

/**
 * [NodeGuard] persisted in app storage. The journal is written (atomically, synced) only around
 * reads of vendor nodes outside the standard kernel namespaces, never on monitoring ticks of
 * standard nodes, so its disk cost is a few small writes per settings load at most.
 */
class PersistentNodeGuard(file: File, private val kernel: String = "") : NodeGuard {
    private val atomic = AtomicFile(file)
    private val lock = Any()
    @Volatile private var state: NodeSafetyState
    private val active = HashMap<String, Int>()

    init {
        val stored = runCatching { AppJson.decodeFromString(NodeSafetyState.serializer(), atomic.readFully().decodeToString()) }
            .getOrNull()?.takeIf { it.kernel.isEmpty() || it.kernel == kernel }?.copy(kernel = kernel)
            ?: NodeSafetyState(kernel = kernel)
        state = if (stored.inflight.isEmpty()) stored else stored.copy(
            quarantined = stored.quarantined + stored.inflight.associateWith { "The app or device stopped while reading it" },
            inflight = emptySet(),
        )
    }

    val snapshot: NodeSafetyState get() = state

    override fun quarantined(path: String) = path in state.quarantined
    override fun quarantineReason(path: String) = state.quarantined[path]
    override fun quarantinedPaths() = state.quarantined.keys
    override fun quarantine(paths: Collection<String>, reason: String) = update { s ->
        val retained = (s.quarantined + paths.associateWith { reason }).entries.toList().takeLast(512)
        s.copy(quarantined = retained.associate { it.toPair() })
    }
    override fun release(path: String) = update { it.copy(quarantined = it.quarantined - path) }

    override suspend fun <T> journaled(paths: Collection<String>, block: suspend () -> T): T {
        if (paths.isEmpty()) return block()
        // The shell command can outlive its requesting screen. Keep its journal until it returns
        // or reaches its execution timeout, even if the screen disappears meanwhile.
        return withContext(Dispatchers.IO + NonCancellable) {
            synchronized(lock) {
                update(requireSave = true) { it.copy(inflight = active.keys + paths) }
                paths.forEach { activeCount(it, 1) }
            }
            try {
                block()
            } finally {
                synchronized(lock) {
                    paths.forEach { activeCount(it, -1) }
                    update { it.copy(inflight = active.keys.toSet()) }
                }
            }
        }
    }

    private fun activeCount(path: String, change: Int) = synchronized(lock) {
        val next = (active[path] ?: 0) + change
        if (next == 0) active.remove(path) else active[path] = next
    }

    private fun update(requireSave: Boolean = false, transform: (NodeSafetyState) -> NodeSafetyState) = synchronized(lock) {
        val next = transform(state)
        if (next != state) {
            if (requireSave) save(next).getOrThrow() else save(next)
            state = next
        }
    }

    private fun save(s: NodeSafetyState) = runCatching {
            atomic.baseFile.parentFile?.mkdirs()
            val out = atomic.startWrite()
            try { out.write(AppJson.encodeToString(NodeSafetyState.serializer(), s).encodeToByteArray()); atomic.finishWrite(out) }
            catch (e: Exception) { atomic.failWrite(out); throw e }
    }
}
