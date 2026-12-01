package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.ui.DestinationPrefetch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

@OptIn(ExperimentalCoroutinesApi::class)
class DestinationPrefetchTest {
    @Test fun duplicateKeysShareOneBatchAndForegroundTakesOverQueuedWork() = runTest {
        val coordinator = DestinationPrefetch()
        val seen = mutableListOf<String>()
        val first = launch {
            coordinator.prepare(listOf("io", "io", "governor"), { true }, { key, _ -> seen += key })
        }
        runCurrent()
        val duplicate = launch {
            coordinator.prepare(listOf("io"), { true }, { key, _ -> seen += "duplicate:$key" })
        }
        runCurrent()
        coordinator.foreground("io") { seen += "opened:io" }
        duplicate.join()
        first.join()
        assertEquals(listOf("opened:io", "governor"), seen)
    }

    @Test fun cancellationHoldsTheSpeculativeLaneUntilTheReadReturnsButNeverBlocksForeground() = runTest {
        val coordinator = DestinationPrefetch()
        val started = CompletableDeferred<Unit>()
        val returns = CompletableDeferred<Unit>()
        val seen = mutableListOf<String>()
        val obsolete = launch {
            coordinator.prepare(listOf("old", "sibling"), { true }, { key, allowed ->
                started.complete(Unit)
                withContext(NonCancellable) { returns.await() }
                if (allowed()) seen += key
            })
        }
        started.await()
        coordinator.navigationChanged()
        obsolete.cancel()
        val next = launch {
            coordinator.prepare(listOf("other"), { true }, { key, _ -> seen += key })
        }
        coordinator.foreground("old") { seen += "opened" }
        advanceTimeBy(150)
        assertEquals(listOf("opened"), seen)
        returns.complete(Unit)
        obsolete.cancelAndJoin()
        next.join()
        assertEquals(listOf("opened", "other"), seen)
    }

    @Test fun queuedBatchesStopWhenBusyOrInactive() = runTest {
        val coordinator = DestinationPrefetch()
        var reads = 0
        coordinator.foreground("new") {
            coordinator.prepare(listOf("old"), { true }, { _, _ -> reads++ })
        }
        coordinator.prepare(listOf("old"), { false }, { _, _ -> reads++ })
        assertEquals(0, reads)
    }

    @Test fun speculativeKernelAccessRejectsGuardedUnknownSymlinkAndQuarantinedNodes() = runTest {
        val kernel = FakeKernel()
        try {
            val q = "/sys/block/sda/queue"
            val safe = "$q/iosched/fifo_batch"
            val unknown = "$q/iosched/vendor_only"
            val quarantined = "$q/iosched/read_expire"
            val guarded = "/sys/kernel/debug/sched/base_slice_ns"
            val symlink = "$q/read_ahead_kb"
            kernel.file("$q/scheduler", "[mq-deadline] none").file(safe, "16").file(unknown, "secret")
                .file(quarantined, "15").file(guarded, "10")
            Files.createSymbolicLink(Paths.get(kernel.root.path + symlink), Paths.get(kernel.root.path + unknown))
            val shell = kernel.shell()
            val io = KernelIo(shell, kernel.root.path)
            io.guard.quarantine(listOf(quarantined), "stuck")
            val (items, values) = io.prefetch({ true }) {
                Block.deviceSpecs(io, "sda") to
                    io.readMany(listOf(safe, quarantined, unknown, guarded, symlink))
            }
            assertEquals("16", values[safe])
            assertTrue(items.single { it.path == unknown }.deferred)
            assertTrue(items.single { it.path == quarantined }.deferred)
            for (path in listOf(unknown, quarantined, guarded, symlink)) assertNull(values[path])
            assertTrue(shell.log.isEmpty())
        } finally {
            kernel.cleanup()
        }
    }
}
