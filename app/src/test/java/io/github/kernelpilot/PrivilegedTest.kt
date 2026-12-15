package io.github.kernelpilot

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.LibsuPrivileged
import io.github.kernelpilot.core.shell.RootSession
import io.github.kernelpilot.core.shell.RootSessions
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.monitor.DeviceChargeIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/**
 * A shell that runs one job at a time on its own thread, like libsu. Scripts are "sleep N"
 * (completes after N ms), "hang" (never completes) or anything else (completes at once).
 * Closing it stops the running job without a result, as killing a real shell does.
 */
private class FakeSession(override val isRoot: Boolean) : RootSession {
    @Volatile var closed = false
    val ran = java.util.Collections.synchronizedList(ArrayList<String>())
    val submitted = CompletableDeferred<Unit>()
    private val thread = Executors.newSingleThreadExecutor()
    override val isAlive get() = !closed
    override fun submit(script: String, out: MutableList<String>, err: MutableList<String>, done: (Int) -> Unit) {
        submitted.complete(Unit)
        thread.execute {
            if (closed) return@execute
            if (script == "shell stops") {
                close()
                done(-1) // libsu JOB_NOT_EXECUTED
                return@execute
            }
            val ms = if (script == "hang") Long.MAX_VALUE else script.removePrefix("sleep ").toLongOrNull() ?: 0
            val end = System.currentTimeMillis() + ms.coerceAtMost(60_000)
            while (System.currentTimeMillis() < end) { if (closed) return@execute; Thread.sleep(5) }
            if (closed) return@execute
            ran += script; out.add(script); done(0)
        }
    }
    override fun close() { closed = true }
}

private class FakeSessions(@Volatile var granted: Boolean, @Volatile var suVisible: Boolean = true) : RootSessions {
    @Volatile var dedicatedAvailable = true
    var main: FakeSession? = null
    var mainCreated = 0
    var resets = 0
    val dedicated = java.util.Collections.synchronizedList(ArrayList<FakeSession>())
    @Synchronized override fun main(): RootSession? {
        main?.takeIf { it.isAlive }?.let { return it }
        mainCreated++
        return FakeSession(granted).also { main = it }
    }
    @Synchronized override fun resetMain() { resets++; main?.close(); main = null }
    override fun dedicated(): RootSession? = if (granted && dedicatedAvailable) FakeSession(true).also { dedicated += it } else null
    override fun suVisible() = suVisible
}

class PrivilegedTest {
    @Test fun streamingConsumesOutputWithoutRetainingItOrChangingInstallerOutput() = runBlocking {
        val root = LibsuPrivileged(FakeSessions(granted = true))
        val lines = mutableListOf<String>()
        val dump = root.stream("history", 5_000) { lines += it }
        assertTrue(dump.ok)
        assertTrue(dump.out.isEmpty())
        val installer = root.runLong("installer", 5_000) { lines += it }
        assertEquals(listOf("installer"), installer.out)
        assertEquals(listOf("history", "installer"), lines)
    }

    @Test fun customReadsShareAnIsolatedWorker() = runBlocking {
        val sessions = FakeSessions(granted = true)
        val root = LibsuPrivileged(sessions)
        assertTrue(root.ensure())
        val kernel = io.github.kernelpilot.core.io.KernelIo(root)
        onLane(Lane.CUSTOM) {
            repeat(3) { kernel.readManual("/sys/module/example/parameters/foo", checkMode = true) }
        }
        assertEquals(3, sessions.dedicated.single().ran.size)
        kernel.readUnverified("/sys/module/example/parameters/foo")
        assertEquals(2, sessions.dedicated.size)
    }


    @Test fun shortReadTimeoutNeverKillsALongOperation() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        val long = async { p.runLong("sleep 600", timeoutMs = 5_000) }
        delay(50)
        // A hung monitoring read times out and closes its shell ...
        assertEquals(ShellResult.TIMEOUT, p.run("hang", timeoutMs = 100).code)
        // ... and many concurrent short reads keep working on a fresh shared shell meanwhile.
        val reads = (1..20).map { async { p.run("sleep 5", timeoutMs = 2_000) } }
        assertTrue(reads.all { it.await().ok })
        val r = long.await()
        assertTrue("long operation must finish, got ${r.code}", r.ok)
        assertEquals(listOf("sleep 600"), s.dedicated.single().ran)
    }

    @Test fun aDiscoveryShellExitIsLocalAndTheNextCommandGetsAReplacement() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        assertTrue(p.run("monitor before").ok)
        val stopped = onLane(Lane.DISCOVERY) { p.run("shell stops") }
        assertEquals(ShellResult.SHELL_EXIT, stopped.code)
        assertEquals(RootState.GRANTED, p.state.value)
        assertTrue(p.run("monitor after").ok)
        assertEquals(1, s.mainCreated)
        assertTrue(onLane(Lane.DISCOVERY) { p.run("discovery after") }.ok)
        assertEquals(2, s.dedicated.size)
    }

    @Test fun anUnavailableWorkerDoesNotCloseAnotherLane() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        assertTrue(onLane(Lane.DISCOVERY) { p.run("discover") }.ok)
        s.dedicatedAvailable = false
        val failed = onLane(Lane.INTERACTIVE) { p.run("interactive") }
        assertEquals(ShellResult.SHELL_EXIT, failed.code)
        assertEquals(RootState.GRANTED, p.state.value)
        assertTrue(onLane(Lane.DISCOVERY) { p.run("discover again") }.ok)
        assertFalse(s.dedicated.single().closed)
    }

    @Test fun waitingInTheQueueIsNotAnExecutionTimeout() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s, queueMs = 100)
        val first = async { p.run("sleep 400", timeoutMs = 2_000) }
        delay(30)
        val second = p.run("sleep 1", timeoutMs = 2_000)
        assertEquals(ShellResult.BUSY, second.code)
        assertTrue(first.await().ok)
        assertFalse("queue wait must not close the shared shell", s.main!!.closed)
        assertEquals(1, s.mainCreated)
    }

    @Test fun queuedReadNeverEntersItsJournal() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s, queueMs = 100)
        assertTrue(p.ensure())
        val shell = requireNotNull(s.main)
        val first = async { p.run("sleep 400", timeoutMs = 2_000) }
        withTimeout(2_000) { shell.submitted.await() }
        var journaled = false
        val second = p.runGuarded("sleep 1", timeoutMs = 500, dedicated = false) { execute ->
            journaled = true
            execute()
        }
        assertEquals(ShellResult.BUSY, second.code)
        assertFalse(journaled)
        assertTrue(first.await().ok)
    }

    @Test fun cancelledCallerKeepsTheQueueUntilItsCommandEnds() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        assertTrue(p.ensure())
        val firstShell = requireNotNull(s.main)
        val job = launch { p.run("sleep 400", timeoutMs = 2_000) }
        withTimeout(2_000) { firstShell.submitted.await() }
        job.cancel()
        // Had the queue been released early, this command's 300 ms would include the 350 ms left above.
        val next = p.run("sleep 10", timeoutMs = 300)
        assertTrue("got ${next.code}", next.ok)
        assertTrue("the cancelled command ran to completion", s.main!!.ran.contains("sleep 400"))
    }

    @Test fun cancelledLongOperationIsNotInterrupted() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        val job = launch { p.runLong("sleep 300", timeoutMs = 5_000) }
        delay(50); job.cancel()
        withTimeoutOrNull(2_000) { while (s.dedicated.single().ran.isEmpty()) delay(20) }
        assertEquals(listOf("sleep 300"), s.dedicated.single().ran)
        withTimeoutOrNull(1_000) { while (!s.dedicated.single().closed) delay(20) }
        assertTrue("its shell is closed once it ends", s.dedicated.single().closed)
    }

    @Test fun deniedThenGrantedThroughGrantButton() = runBlocking {
        val s = FakeSessions(granted = false, suVisible = true)
        val p = LibsuPrivileged(s)
        assertFalse(p.ensure())
        assertEquals(RootState.DENIED, p.state.value)
        assertEquals("the non-root fallback shell is never kept", 1, s.resets)
        // Commands after a denial neither prompt again nor start shells.
        assertEquals(ShellResult.NO_ROOT, p.run("sleep 1").code)
        assertFalse(p.ensure())
        assertEquals(1, s.mainCreated)
        // Root granted in the manager, then Grant: a fresh shell is asked for.
        s.granted = true
        assertTrue(p.request())
        assertEquals(RootState.GRANTED, p.state.value)
        assertEquals(2, s.mainCreated)
        assertTrue(p.run("sleep 1").ok)
    }

    @Test fun suHiddenUntilAllowedIsUnavailableNotDenied() = runBlocking {
        val s = FakeSessions(granted = false, suVisible = false) // KernelSU/APatch before the app is allowed
        val p = LibsuPrivileged(s)
        assertFalse(p.ensure())
        assertEquals(RootState.UNAVAILABLE, p.state.value)
        s.granted = true; s.suVisible = true
        assertTrue(p.request())
        assertEquals(RootState.GRANTED, p.state.value)
    }

    @Test fun revokedRootIsDetectedWhenTheShellRestarts() = runBlocking {
        val s = FakeSessions(granted = true)
        val p = LibsuPrivileged(s)
        assertTrue(p.run("sleep 1").ok)
        s.granted = false
        assertEquals(ShellResult.TIMEOUT, p.run("hang", timeoutMs = 50).code) // the shell dies
        assertEquals(ShellResult.NO_ROOT, p.run("sleep 1").code)
        assertEquals(RootState.DENIED, p.state.value)
        s.granted = true
        assertTrue(p.request())
        assertTrue(p.run("sleep 1").ok)
    }

    @Test fun batteryGaugeTimeoutBudgetIsIndependentOfTemperatureReads() = runBlocking {
        val sessions = FakeSessions(granted = true)
        val root = LibsuPrivileged(sessions)
        assertTrue(root.ensure())
        val io = DeviceChargeIo(root) { null }
        io.read("/sys/class/power_supply/battery/charge_counter", root = true, keep = true)
        val worker = sessions.dedicated.single()
        assertTrue(worker.ran.single().contains("charge_counter"))
        root.closeLane(Lane.BATTERY)
        assertTrue(worker.closed)
        assertTrue(root.run("temperature").ok)
        io.read("/sys/class/power_supply/battery/charge_counter", root = true, keep = true)
        assertEquals(2, sessions.dedicated.size)
        onLane(Lane.BATTERY) {
            repeat(3) { assertEquals(ShellResult.TIMEOUT, root.run("hang", timeoutMs = 50).code) }
            assertEquals(ShellResult.BUSY, root.run("gauge").code)
        }
        assertTrue(root.run("temperature").ok)
        assertEquals(listOf("temperature", "temperature"), sessions.main!!.ran)
        assertEquals(0, sessions.resets)
    }
}
