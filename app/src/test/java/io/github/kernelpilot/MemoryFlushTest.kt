package io.github.kernelpilot

import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.CleanupCounts
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.MemoryFlush
import io.github.kernelpilot.kernel.MemoryFlush.Cache
import io.github.kernelpilot.kernel.NodePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class MemoryFlushTest {
    private val kernel = FakeKernel()
    private val path = "/proc/sys/vm/drop_caches"
    private val syncLog = kernel.root.resolve("sync.log")
    private val readings = "/proc/meminfo"

    @After fun cleanup() { kernel.cleanup() }

    // Keep sync local to the fixture, including when a test regresses.
    private fun shell(sync: String = "echo synced >> ${q(syncLog.path)}") = HostShell(
        prelude = { kernel.prelude() + "sync() { $sync; }\n" },
        intercept = { script ->
            if (path in script) check(kernel.root.absolutePath + path in script)
            check("app_process" !in script)
            script
        },
    )

    @Test fun cleanupPrecedesSyncAndCacheDropAndUsesFreshDashboardReadings() = runTest {
        kernel.handler(path, FakeKernel.Handler.Fails("unexpected trigger read"))
            .file(readings, "MemFree: 2048 kB\nMemAvailable: 524288 kB")
        val io = kernel.io(shell(), direct = false)
        val flush = MemoryFlush(io) {
            assertFalse(syncLog.exists())
            assertEquals("0", kernel.read(path))
            kernel.file(readings, "MemAvailable: 786432 kB")
            CleanupCounts(7, 3)
        }
        assertTrue(Memory.vmSpecs(io).none { it.path == path })
        assertEquals(NodePolicy.Access.NEVER, NodePolicy.access(path))
        assertFalse(NodePolicy.allowsBoot(path))
        assertNull(flush.report.value)
        io.batch { coroutineScope { requireNotNull(flush.request(this)).join() } }
        val report = requireNotNull(flush.report.value)
        assertEquals(CleanupCounts(7, 3), report.apps)
        assertEquals(512L, report.beforeMiB)
        assertEquals(768L, report.afterMiB)
        assertEquals(256L, report.changeMiB)
        assertEquals(Cache.REQUESTED, report.cache)
        assertEquals(listOf("synced"), syncLog.readLines())
        assertEquals("3", kernel.read(path))
        assertEquals(0, kernel.readsOf(path))
        assertFalse(flush.busy.value)
    }

    @Test fun noRootStopsAllWorkButUnavailableCacheControlDoesNotPreventAppCleanup() = runTest {
        val root = shell()
        val io = kernel.io(root)
        var calls = 0
        val flush = MemoryFlush(io) { calls++; CleanupCounts(0, 2) }
        root.revoke()
        requireNotNull(flush.request(this)).join()
        assertEquals(Cache.NO_ROOT, flush.report.value?.cache)
        assertEquals(0, calls)
        root.grant()
        requireNotNull(flush.request(this)).join()
        assertEquals(Cache.UNAVAILABLE, flush.report.value?.cache)
        assertEquals(CleanupCounts(0, 2), flush.report.value?.apps)
        assertNull(flush.report.value?.changeMiB)
        assertFalse(io.file(path).exists())

        kernel.file(path, "0", writable = false)
        requireNotNull(flush.request(this)).join()
        assertEquals(Cache.UNAVAILABLE, flush.report.value?.cache)
        assertEquals(2, calls)
        assertFalse(syncLog.exists())
        assertEquals("0", kernel.read(path))
    }

    @Test fun coldStartClaimsTheRunWhileRootIsPending() = runTest {
        val shell = shell().also { it.revoke() }
        val grant = CompletableDeferred<Unit>()
        val root = object : Privileged by shell {
            override suspend fun request(): Boolean {
                grant.await()
                shell.grant()
                return true
            }
        }
        var calls = 0
        val flush = MemoryFlush(kernel.io(root)) { calls++; CleanupCounts(2, 1) }
        val job = requireNotNull(flush.request(this))
        assertTrue(flush.busy.value)
        assertNull(flush.request(this))
        assertEquals(0, calls)
        grant.complete(Unit)
        job.join()
        assertFalse(flush.busy.value)
        assertEquals(1, calls)
        assertEquals(CleanupCounts(2, 1), flush.report.value?.apps)
    }

    @Test fun failedSyncLeavesTheTriggerUntouchedAndKeepsAppCounts() = runTest {
        kernel.file(path, "0")
        val flush = MemoryFlush(kernel.io(shell("return 1"))) { CleanupCounts(4, 1) }
        requireNotNull(flush.request(this)).join()
        assertEquals(Cache.FAILED, flush.report.value?.cache)
        assertEquals(CleanupCounts(4, 1), flush.report.value?.apps)
        assertEquals("0", kernel.read(path))
        assertFalse(flush.busy.value)
    }

    @Test fun failedAppCleanupStillDropsCachesAndReportsDecreasesAndNoChange() = runTest {
        kernel.file(path, "0").file(readings, "MemFree: 2048 kB\nCached: 8192 kB")
        val flush = MemoryFlush(kernel.io(shell())) {
            kernel.file(readings, "MemFree: 1024 kB\nCached: 8192 kB")
            error("Activity manager unavailable")
        }
        requireNotNull(flush.request(this)).join()
        assertEquals(CleanupCounts(null, null), flush.report.value?.apps)
        assertEquals(Cache.REQUESTED, flush.report.value?.cache)
        assertEquals(-1L, flush.report.value?.changeMiB)
        requireNotNull(flush.request(this)).join()
        assertEquals(0L, flush.report.value?.changeMiB)
    }

    @Test fun concurrentRequestsAreRejectedAndTimeoutDoesNotReportSuccessOrRetry() = runTest {
        kernel.file(path, "0")
        val started = CompletableDeferred<Unit>()
        val result = CompletableDeferred<ShellResult>()
        var attempts = 0
        var cleanups = 0
        val root = object : Privileged by shell() {
            override suspend fun runLong(script: String, timeoutMs: Long, onLine: ((String) -> Unit)?): ShellResult {
                attempts++
                started.complete(Unit)
                return result.await()
            }
        }
        val flush = MemoryFlush(kernel.io(root)) { cleanups++; CleanupCounts(1, 0) }
        val first = requireNotNull(flush.request(this))
        assertTrue(flush.busy.value)
        started.await()
        assertTrue(flush.busy.value)
        assertNull(flush.request(this))
        result.complete(ShellResult(ShellResult.TIMEOUT, emptyList(), emptyList()))
        first.join()
        assertEquals(Cache.UNCONFIRMED, flush.report.value?.cache)
        assertEquals(1, attempts)
        assertEquals(1, cleanups)
        assertFalse(flush.busy.value)
    }
}
