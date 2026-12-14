package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.data.PersistentNodeGuard
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import java.io.File
import java.nio.file.Files
import io.github.kernelpilot.core.shell.LibsuPrivileged
import io.github.kernelpilot.core.shell.RootSession
import io.github.kernelpilot.core.shell.RootSessions
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/**
 * Regression tests for the reported device-wide freeze after opening the Scheduler page on AOSP
 * with a Xiaomi prebuilt vendor kernel. Vendor module parameters can run arbitrary callbacks; the
 * simulated ones here block forever or take seconds, like a handler stuck on a kernel lock.
 */
class SchedulerSafetyTest {
    private val k = FakeKernel()
    @After fun tearDown() { k.cleanup() }

    @Test fun customRefreshReadsValueAndWriteModeTogether() = runBlocking {
        val shell = HostShell()
        val repo = TunableRepository(k.io(shell))
        val path = "/sys/module/example/parameters/foo"
        val spec = TunableSpec("custom:$path", path, "foo", ValueKind.TEXT, "Custom", deferred = true)
        onLane(Lane.CUSTOM) {
            k.file(path, "42")
            val item = repo.loadManual(spec, requireWriteMode = true).first!!
            assertEquals("42", item.value)
            assertEquals(Availability.WRITABLE, item.availability)
            assertEquals(1, shell.log.size)
            k.file(path, "17", writable = false)
            val locked = repo.loadManual(spec, requireWriteMode = true).first!!
            assertEquals("17", locked.value)
            assertEquals(Availability.READ_ONLY, locked.availability)
            assertEquals(2, shell.log.size)
        }
    }

    private val blocker = "/sys/module/mi_schedule/parameters/stuck_control"

    @Test fun metisAndMigtDiagnosticsNeverOpenTheirHandlers() = runBlocking {
        val blocked = listOf(
            "/sys/module/metis/parameters/mi_fboost_enable",
            "/sys/module/metis/parameters/show_rebind_task_big",
            "/sys/module/metis/parameters/add_lclus_affinity_uidlist",
            "/sys/module/migt/parameters/exec_buckets",
        )
        blocked.forEach { k.handler(it, FakeKernel.Handler.Blocks) }
        val io = k.io(direct = false)
        assertTrue(Sched.specs(io, Sched.Group.VENDOR).isEmpty())
        assertTrue(Sched.restore(blocked.map { TunableSpec("sched:$it", it, "Old row", ValueKind.TEXT, "Scheduler") }).isEmpty())
        for (path in blocked) {
            assertNull(io.read(path))
            assertEquals(null to ReadIssue.INVALID, io.readUnverified(path))
            assertTrue(io.write(path, "1") is WriteOutcome.Failed)
            assertEquals(0, k.readsOf(path))
        }
    }

    @Test fun schedulerLoadsOrdinaryControlsWithoutAModuleBuildId() = runBlocking {
        val controls = mapOf(
            "/proc/sys/kernel/sched_vendor_option" to "1",
            "/sys/module/migt/parameters/migt_ceiling" to "2",
            "/sys/module/mi_schedule/parameters/vendor_control" to "3",
        )
        controls.forEach { (path, value) -> k.file(path, value) }
        val io = k.io(direct = false)
        val items = io.batch { TunableRepository(io).load(Sched.specs(io)) }
        assertEquals(controls, items.associate { it.spec.path to it.value })
        assertTrue(items.none { it.spec.deferred })
    }

    @Test fun aRequestedReadThatStallsIsQuarantinedAndNeverRepeated() = runBlocking {
        k.handler(blocker, FakeKernel.Handler.Blocks)
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false, unverifiedTimeoutMs = 500)
        val (value, issue) = io.readUnverified(blocker)
        assertNull(value); assertEquals(ReadIssue.STUCK, issue)
        assertTrue(io.guard.quarantined(blocker))
        val again = io.batch { Sched.specs(io) }.first { it.path == blocker }
        assertTrue(again.deferred)
        assertEquals("Did not respond when last read", again.note)
        assertEquals(1, k.readsOf(blocker))
    }

    @Test fun vmVendorValuesLoadWhileActionNodesAndSymlinksAreSkipped() = runBlocking {
        val vendor = "/proc/sys/vm/vendor_control"
        val action = "/proc/sys/vm/stat_refresh"
        k.file(vendor, "7")
        k.handler(action, FakeKernel.Handler.Blocks)
        k.file("/proc/sys/vm/dirty_ratio", "20")
        Files.createSymbolicLink(File(k.root, "proc/sys/vm/swappiness").toPath(),
            File(k.root, action.removePrefix("/")).toPath())
        val rooted = k.io(direct = false)
        val direct = KernelIo(HostShell(root = false), k.root.absolutePath)
        for (io in listOf(rooted, direct)) {
            val items = io.batch { TunableRepository(io).load(Memory.specs(io)) }
            assertEquals(mapOf(vendor to "7", "/proc/sys/vm/dirty_ratio" to "20"),
                items.associate { it.spec.path to it.value })
        }
        assertEquals(null to ReadIssue.INVALID, rooted.readUnverified(action))
        assertEquals(0, k.readsOf(action))
    }

    @Test fun aTimedOutBatchNamesTheStuckNodeAndKeepsTheRest() = runBlocking {
        k.file("/proc/sys/kernel/sched_rt_runtime_us", "950000")
        k.handler("/proc/sys/kernel/sched_child_runs_first", FakeKernel.Handler.Blocks)
        k.file("/proc/sys/kernel/sched_rt_period_us", "1000000")
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false, readTimeoutMs = 700)
        val paths = listOf("/proc/sys/kernel/sched_rt_runtime_us", "/proc/sys/kernel/sched_child_runs_first", "/proc/sys/kernel/sched_rt_period_us")
        val first = io.readMany(paths)
        assertEquals("950000", first[paths[0]])
        assertTrue(io.guard.quarantined(paths[1]))
        val second = io.readMany(paths)
        assertEquals("1000000", second[paths[2]])
        assertEquals("the stuck handler is not called again", 1, k.readsOf(paths[1]))
    }

    @Test fun aLateBatchRecordIsNotPermanentlyQuarantined() = runBlocking {
        val slowPath = "/proc/sys/kernel/sched_rt_runtime_us"
        val latePath = "/proc/sys/kernel/sched_child_runs_first"
        val nextPath = "/proc/sys/kernel/sched_rt_period_us"
        k.handler(slowPath, FakeKernel.Handler.Slow(420), "950000")
        k.handler(latePath, FakeKernel.Handler.Slow(350), "1")
        k.file(nextPath, "1000000")
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false,
            readTimeoutMs = 600, unverifiedTimeoutMs = 750)
        val sampled = io.readMany(listOf(slowPath, latePath, nextPath))
        assertEquals("950000", sampled[slowPath])
        assertNull(sampled[latePath])
        assertFalse(io.guard.quarantined(latePath))
        assertEquals("1000000", sampled[nextPath])
        assertEquals("1" to null, io.readUnverified(latePath))
    }

    @Test fun aLegacyBatchQuarantineIsRevalidatedForAKnownWaltGetter() = runBlocking {
        val path = "/proc/sys/walt/sched_min_task_util_for_uclamp"
        k.file(path, "100")
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false)
        io.guard.quarantine(listOf(path), "Read did not return within 5 s")
        val loaded = io.batch { TunableRepository(io).load(Sched.specs(io, Sched.Group.WALT)).single() }
        assertFalse(io.guard.quarantined(path))
        assertEquals("100", loaded.value)
        assertTrue(loaded.canApplyOnBoot)
    }

    @Test fun anAutomaticallyReadWaltValueCanBeSavedAndResolvedForBoot() = runBlocking {
        val path = "/sys/kernel/walt/window"
        k.file(path, "20000000")
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false)
        val repo = TunableRepository(io)
        val loaded = io.batch { repo.load(Sched.specs(io, Sched.Group.WALT)).single() }
        val spec = loaded.spec
        assertFalse(spec.deferred)
        assertEquals("20000000", loaded.value)
        assertTrue(loaded.canApplyOnBoot)
        assertEquals(spec.id, loaded.spec.id)
        val discovered = Sched.specs(io).single()
        assertEquals(spec.id, discovered.id)
        repo.applyAll(listOf(discovered to "22000000")) { _, result ->
            assertTrue(result is WriteOutcome.Applied)
        }
        assertEquals("22000000", k.read(path))
    }

    @Test fun waltPolicyCoversDiscoveredNamespacesAndPreservesActiveQuarantines() = runBlocking {
        val supported = mapOf(
            "/proc/sys/walt/sched_lib_name" to "",
            "/proc/sys/walt/input_boost/vendor_boost" to "1",
            "/proc/sys/kernel/sched_vendor_walt" to "2",
            "/proc/sys/kernel/walt_vendor" to "3",
            "/sys/kernel/walt/window" to "4",
            "/sys/module/walt/parameters/vendor_option" to "5",
            "/sys/module/sched_walt/parameters/vendor_option" to "6",
        )
        supported.forEach { (path, value) -> k.file(path, value) }
        val quarantined = "/sys/kernel/walt/stuck"
        val diagnostic = "/sys/kernel/walt/dump_stats"
        val unrelated = "/sys/kernel/oplus_scheduler/walt_option"
        listOf(quarantined, diagnostic, unrelated).forEach { k.file(it, "1") }

        val io = k.io(direct = false)
        io.guard.quarantine(listOf(quarantined), "Kernel read timed out")
        val rows = io.batch { TunableRepository(io).load(Sched.specs(io)) }.associateBy { it.spec.path }
        assertEquals(supported, rows.filterKeys { it in supported }.mapValues { it.value.value })
        assertTrue(rows.getValue(quarantined).spec.deferred)
        assertTrue(io.guard.quarantined(quarantined))
        assertEquals("1", rows.getValue(unrelated).value)
        assertFalse(diagnostic in rows)
    }

    @Test fun symlinkLoopsAndHugeTreesStayBounded() = runBlocking {
        for (i in 0 until 2_600) k.file("/proc/sys/kernel/sched_x$i", "$i")
        val params = File(k.root, "sys/module/migt/parameters").apply { mkdirs() }
        Files.createSymbolicLink(File(params, "loop").toPath(), params.toPath())
        val io = KernelIo(k.shell(), k.root.absolutePath, directReads = false)
        val nodes = io.scan(listOf("/proc/sys/kernel/sched_*", "/sys/module/migt/parameters/*"))
        assertEquals(KernelIo.SCAN_LIMIT, nodes.size)
        assertFalse(nodes.any { it.path.endsWith("/loop") })
    }

    @Test fun anInterruptedVendorReadIsQuarantinedAfterRestart() = runBlocking {
        val file = File(k.root, "node-safety.json")
        val guard = PersistentNodeGuard(file, "fixture kernel")
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val reading = launch { guard.journaled(listOf(blocker)) { started.complete(Unit); finished.await() } }
        started.await()
        try {
            // The process (or the whole device) stops here; a new process reads the journal.
            val restarted = PersistentNodeGuard(file, "fixture kernel")
            assertTrue(restarted.quarantined(blocker))
            assertFalse(PersistentNodeGuard(file, "different kernel").quarantined(blocker))
        } finally {
            finished.complete(Unit)
            reading.join()
        }
    }

    /** A root-side read stuck in uninterruptible sleep survives closing its shell. */
    private class StuckSession : RootSession {
        @Volatile var closed = false
        private val thread = Executors.newSingleThreadExecutor()
        override val isRoot = true
        override val isAlive get() = !closed // libsu reports a closed shell as dead even if its process is not
        override fun submit(script: String, out: MutableList<String>, err: MutableList<String>, done: (Int) -> Unit) {
            thread.execute { if (script != "hang") done(0) }
        }
        override fun close() { closed = true }
    }

    private class StuckSessions : RootSessions {
        var created = 0
        private var main: StuckSession? = null
        @Synchronized override fun main(): RootSession = main?.takeIf { it.isAlive } ?: StuckSession().also { main = it; created++ }
        @Synchronized override fun resetMain() { main?.close(); main = null }
        override fun dedicated(): RootSession = StuckSession().also { created++ }
        override fun suVisible() = true
    }

    @Test fun stuckKernelReadsDoNotMultiplyRootShells() = runBlocking {
        val sessions = StuckSessions()
        val p = LibsuPrivileged(sessions)
        repeat(8) { p.run("hang", timeoutMs = 50) }
        assertTrue("created ${sessions.created} root shells for 8 stuck reads", sessions.created <= 3)
    }

    @Test fun stuckDiscoveryNeverDelaysMonitoringOrWrites() = runBlocking {
        val sessions = StuckSessions()
        val p = LibsuPrivileged(sessions)
        val discovery = async { onLane(Lane.DISCOVERY) { p.run("hang", timeoutMs = 3_000) } }
        delay(50)
        val t0 = System.nanoTime()
        assertTrue(p.run("read").ok)
        assertTrue(onLane(Lane.INTERACTIVE) { p.run("write") }.ok)
        assertTrue("monitor and write lanes answered at once", (System.nanoTime() - t0) / 1_000_000 < 500)
        assertEquals(ShellResult.TIMEOUT, discovery.await().code)
    }
}
