package io.github.kernelpilot.monitor

import io.github.kernelpilot.core.io.KernelIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** Different consumers can request overlapping work without restarting the sampler. */
internal class SamplingDemand {
    private val counts = HashMap<Int, Int>()
    @Volatile var mask = 0
        private set

    @Synchronized fun add(request: Int) {
        counts[request] = (counts[request] ?: 0) + 1
        mask = counts.keys.fold(0, Int::or)
    }

    @Synchronized fun remove(request: Int) {
        val remaining = counts.getValue(request) - 1
        if (remaining == 0) counts.remove(request) else counts[request] = remaining
        // Preserve the short subscription grace period without building unused graph snapshots.
        mask = if (counts.isEmpty()) mask and HISTORY.inv() else counts.keys.fold(0, Int::or)
    }

    companion object {
        const val READ = 1
        const val HISTORY = 2
        const val DETAILS = 4
    }
}

internal class SampleStream<T>(
    scope: CoroutineScope,
    private val graphDemand: Int,
    ticker: (suspend () -> Sample<T>) -> SharedFlow<Sample<T>>,
    sample: suspend (Int) -> T,
) {
    internal data class Sample<T>(val mask: Int, val value: T)

    private val demand = SamplingDemand()
    private val samples = ticker {
        val mask = demand.mask
        Sample(mask, sample(mask))
    }

    fun readings(request: Int = graphDemand): Flow<T> = flow {
        demand.add(request)
        try {
            samples.collect { if (it.mask and request == request) emit(it.value) }
        } finally {
            demand.remove(request)
        }
    }

    val graphs = readings(graphDemand or SamplingDemand.HISTORY).shareIn(
        scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 1500), replay = 1,
    )
}

/** Coalesces ready requests for ordinary nodes. A guarded batch keeps its own deadline. */
internal class MonitoringReads(private val io: KernelIo, scope: CoroutineScope) {
    private class Request(val paths: Collection<String>) {
        val result = CompletableDeferred<Map<String, String?>>()
    }

    private val queue = Channel<Request>(Channel.UNLIMITED)
    private val sampler = scope.launch {
        val pending = ArrayList<Request>()
        val union = LinkedHashSet<String>()
        for (request in queue) {
            pending.add(request)
            // Let streams on the same sampling deadline submit before starting a transaction.
            yield()
            while (true) pending.add(queue.tryReceive().getOrNull() ?: break)
            pending.removeAll { !it.result.isActive }
            if (pending.isNotEmpty()) {
                try {
                    val paths = if (pending.size == 1) pending[0].paths else {
                        pending.forEach { union.addAll(it.paths) }
                        union
                    }
                    val values = io.readMonitoring(paths)
                    pending.forEach { it.result.complete(values) }
                } catch (e: CancellationException) {
                    pending.forEach { it.result.cancel(e) }
                    throw e
                } catch (e: Exception) {
                    pending.forEach { it.result.completeExceptionally(e) }
                }
            }
            pending.clear()
            union.clear()
        }
    }

    suspend fun read(paths: Collection<String>): Map<String, String?> {
        if (paths.isEmpty()) return emptyMap()
        if (paths.any { !io.monitoringBatchable(it) }) return io.readMonitoring(paths)
        val request = Request(paths)
        try {
            queue.send(request)
            return request.result.await()
        } finally {
            request.result.cancel()
        }
    }

    init { sampler.invokeOnCompletion { queue.cancel() } }
}

internal fun nextSamplingDeadline(start: Long, interval: Long): Long {
    val boundary = start - start % interval + interval
    // First samples start immediately. Later samples share phase where a bounded
    // earlier tick can move them onto the same cadence without extending any gap.
    return if (boundary - start >= 100) boundary else start + interval
}
