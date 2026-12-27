package io.github.kernelpilot

import android.app.AppOpsManager
import io.github.kernelpilot.boot.finishBootBroadcast
import io.github.kernelpilot.boot.recoverBootAccess
import io.github.kernelpilot.boot.startBootForeground
import io.github.kernelpilot.core.SpecialUseAccess
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.monitor.MonitorSetup
import io.github.kernelpilot.monitor.MonitorSetupState
import io.github.kernelpilot.monitor.MonitorStartIpc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BootAccessTest {
    private val denial = SecurityException("Requires android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
    private val uid = 1_010_123
    private val write = "cmd appops set 1010123 FOREGROUND_SERVICE_SPECIAL_USE allow"
    private val skip = "[ -e /data/local/tmp/kernelpilot_noboot ]"

    // Simulate the AppOp independently of the shell exit code.
    private class BootRoot : Privileged by HostShell() {
        override val state = MutableStateFlow(RootState.GRANTED)
        val commands = mutableListOf<String>()
        var mode = AppOpsManager.MODE_IGNORED
        var skipBoot = false
        var applyWrite = true
        var onWrite: suspend () -> Unit = {}
        var requests = 0

        override suspend fun ensure() = state.value == RootState.GRANTED
        override suspend fun request(): Boolean {
            requests++
            return ensure()
        }

        override suspend fun run(script: String, timeoutMs: Long): ShellResult {
            commands += script
            val code = when {
                script.contains("kernelpilot_noboot") -> if (skipBoot) 0 else 1
                script.startsWith("cmd appops set ") -> {
                    onWrite()
                    if (applyWrite) mode = AppOpsManager.MODE_ALLOWED
                    0
                }
                else -> error("Unexpected command: $script")
            }
            return ShellResult(code, emptyList(), emptyList())
        }
    }

    private suspend fun repair(root: BootRoot, enabled: () -> Boolean = { true }) =
        recoverBootAccess(root, { enabled() }) {
            SpecialUseAccess.recover(root, uid, { root.mode }, { enabled() })
        }

    @Test fun bootAloneRepairsItsUidAndPromotesBeforeApplying() = runTest {
        val root = BootRoot()
        val starts = mutableListOf<Boolean>()
        val started = startBootForeground(false, { repair(root) }) { retry ->
            starts += retry
            if (root.mode != AppOpsManager.MODE_ALLOWED) throw denial
        }
        assertTrue(started)
        assertEquals(listOf(false, true), starts)
        assertEquals(listOf(skip, write), root.commands)
    }

    @Test fun normalStartupAndUnrelatedDenialsNeverRequestRepair() = runTest {
        val unexpected = suspend { error("Unnecessary root request") }
        assertTrue(startBootForeground(false, unexpected) { assertFalse(it) })
        assertFalse(startBootForeground(false, unexpected) { throw SecurityException("Other permission") })
        // A retry at launch consumes the service's single retry as well.
        assertFalse(startBootForeground(true, unexpected) { throw denial })
    }

    @Test fun persistentDenialOrFailedVerificationStopsBeforeBootWrites() = runTest {
        for (verified in listOf(false, true)) {
            val root = BootRoot().apply { applyWrite = verified }
            var attempts = 0
            assertFalse(startBootForeground(false, { repair(root) }) {
                attempts++
                throw denial
            })
            assertEquals(if (verified) 2 else 1, attempts)
            assertEquals(listOf(skip, write), root.commands)
        }
    }

    @Test fun disabledBootMissingRootOrSkipFileCannotChangeTheAppOp() = runTest {
        val root = BootRoot()
        assertFalse(repair(root) { false })
        root.state.value = RootState.DENIED
        assertFalse(repair(root))
        assertEquals(0, root.requests)
        assertTrue(root.commands.isEmpty())
        root.state.value = RootState.GRANTED
        root.skipBoot = true
        assertFalse(repair(root))
        assertEquals(listOf(skip), root.commands)
    }

    @Test fun lateRootCanRepairButSwitchingOffWhileWaitingCancelsRecovery() = runTest {
        for (keepEnabled in listOf(true, false)) {
            val root = BootRoot().apply { state.value = RootState.UNAVAILABLE }
            var enabled = true
            val result = async { repair(root) { enabled } }
            testScheduler.advanceTimeBy(4_999)
            assertFalse(result.isCompleted)
            enabled = keepEnabled
            root.state.value = RootState.GRANTED
            assertEquals(keepEnabled, result.await())
            assertEquals(if (keepEnabled) listOf(skip, write) else emptyList<String>(), root.commands)
        }
    }

    @Test fun disablingDuringRepairSuppressesThePromotionRetry() = runTest {
        var enabled = true
        val root = BootRoot().apply { onWrite = { enabled = false } }
        var attempts = 0
        assertFalse(startBootForeground(false, { repair(root) { enabled } }) {
            attempts++
            throw denial
        })
        assertEquals(1, attempts)
        assertEquals(listOf(skip, write), root.commands)
    }

    @Test fun denialWhileWaitingForRootStopsWithoutRequestingItAgain() = runTest {
        val root = BootRoot().apply { state.value = RootState.UNAVAILABLE }
        val result = async { repair(root) }
        testScheduler.advanceTimeBy(1_000)
        root.state.value = RootState.DENIED
        assertFalse(result.await())
        assertEquals(0, root.requests)
        assertTrue(root.commands.isEmpty())
    }

    @Test fun simultaneousBootAndMonitorDenialsShareOneVerifiedWrite() = runTest {
        for (bootFirst in listOf(true, false)) {
            val root = BootRoot()
            val release = CompletableDeferred<Unit>()
            root.onWrite = { release.await() }
            val setup = MonitorSetupState()
            var monitorStarts = 0
            suspend fun monitor(): Boolean {
                setup.start(setup.begin(), false, { reply ->
                    monitorStarts++
                    reply(if (root.mode == AppOpsManager.MODE_ALLOWED) MonitorStartIpc.STARTED else MonitorStartIpc.ACCESS_DENIED)
                }) { SpecialUseAccess.recover(root, uid, { root.mode }, { true }) }
                return setup.status.value == MonitorSetup.CLEAR
            }
            suspend fun boot() = startBootForeground(false, { repair(root) }) {
                if (root.mode != AppOpsManager.MODE_ALLOWED) throw denial
            }
            val first = async { if (bootFirst) boot() else monitor() }
            testScheduler.runCurrent()
            val second = async { if (bootFirst) monitor() else boot() }
            testScheduler.runCurrent()
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            assertEquals(1, root.commands.count { it == write })
            release.complete(Unit)
            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals(2, monitorStarts)
            assertEquals(1, root.commands.count { it == write })
        }
    }

    @Test fun bootLaunchKeepsTheBroadcastActiveWhenMonitoringIsOff() = runTest {
        val root = BootRoot()
        val release = CompletableDeferred<Unit>()
        root.onWrite = { release.await() }
        val monitorOff = launch {}
        val boot = async { startBootForeground(false, { repair(root) }) { if (!it) throw denial } }
        var finishes = 0
        val broadcast = launch { finishBootBroadcast(monitorOff, boot) { finishes++ } }
        testScheduler.advanceTimeBy(2_000)
        assertEquals(0, finishes)
        release.complete(Unit)
        broadcast.join()
        assertTrue(boot.await())
        assertEquals(1, finishes)
    }

    @Test fun slowBootRecoveryCannotExtendTheBroadcastOrLoseItsRetry() = runTest {
        val root = BootRoot().apply { state.value = RootState.UNAVAILABLE }
        val monitorOff = launch {}
        val boot = async { startBootForeground(false, { repair(root) }) { if (!it) throw denial } }
        var finishes = 0
        val broadcast = launch { finishBootBroadcast(monitorOff, boot) { finishes++ } }
        broadcast.join()
        assertEquals(8_000L, testScheduler.currentTime)
        assertEquals(1, finishes)
        assertTrue(boot.isActive)
        root.state.value = RootState.GRANTED
        assertTrue(boot.await())
        assertEquals(listOf(skip, write), root.commands)
        assertEquals(1, finishes)
    }
}
