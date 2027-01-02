package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit, one-shot operation. No automatic replay, even after a timeout. */
internal class MemoryFlush(private val io: KernelIo, private val cleanup: suspend () -> CleanupCounts) {
    private val running = MutableStateFlow(false)
    val busy = running.asStateFlow()
    private val last = MutableStateFlow<Report?>(null)
    val report = last.asStateFlow()

    enum class Cache { REQUESTED, NO_ROOT, UNAVAILABLE, UNCONFIRMED, FAILED }

    data class Report(val apps: CleanupCounts, val cache: Cache, val beforeMiB: Long?, val afterMiB: Long?) {
        val changeMiB = if (beforeMiB == null || afterMiB == null) null else afterMiB - beforeMiB
    }

    private suspend fun availableMiB(): Long? = try {
        val values = io.fresh { Parse.meminfo(io.read("/proc/meminfo")) }
        Parse.availableMemoryKb(values)?.div(1024)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    // Claim the run before returning to either UI. Both can observe the same
    // pending root request and neither needs to replay it after recreation.
    fun request(scope: CoroutineScope): Job? {
        if (!running.compareAndSet(false, true)) return null
        return scope.launch {
            if (!io.priv.request()) {
                last.value = Report(CleanupCounts(null, null), Cache.NO_ROOT, null, null)
                return@launch
            }
            val before = availableMiB()
            val apps = try {
                cleanup()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                CleanupCounts(null, null)
            }
            val cache = dropCaches()
            // Task removal and process teardown can finish after the Binder calls return.
            delay(500)
            last.value = Report(apps, cache, before, availableMiB())
        }.also { job -> job.invokeOnCompletion { running.value = false } }
    }

    private suspend fun dropCaches(): Cache {
        try {
            if (!io.priv.isRoot) return Cache.NO_ROOT
            if (!onLane(Lane.INTERACTIVE) { io.writableFile(DROP_CACHES) }) return Cache.UNAVAILABLE
            val node = q(io.file(DROP_CACHES).path)
            // Use a dedicated shell so storage I/O cannot block monitoring. This
            // write-only trigger acknowledges a request, never a number of bytes.
            val result = io.priv.runLong(
                "sync && [ -f $node ] && [ ! -L $node ] && printf '3\\n' > $node",
                timeoutMs = 30_000,
            )
            return when (result.code) {
                0 -> Cache.REQUESTED
                ShellResult.NO_ROOT -> Cache.NO_ROOT
                ShellResult.TIMEOUT, ShellResult.SHELL_EXIT -> Cache.UNCONFIRMED
                else -> Cache.FAILED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Cache.FAILED
        }
    }

    private companion object {
        const val DROP_CACHES = "/proc/sys/vm/drop_caches"
    }
}
