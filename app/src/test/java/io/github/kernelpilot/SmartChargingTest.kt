package io.github.kernelpilot

import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.monitor.ChargeClaim
import io.github.kernelpilot.monitor.ChargeController
import io.github.kernelpilot.monitor.ChargeOptions
import io.github.kernelpilot.monitor.ChargePolicy
import io.github.kernelpilot.monitor.ChargeSample
import io.github.kernelpilot.monitor.ChargeState
import io.github.kernelpilot.monitor.ChargeStatus
import io.github.kernelpilot.monitor.ChargingAccess
import io.github.kernelpilot.monitor.ChargingControl
import io.github.kernelpilot.monitor.ChargingDiscovery
import io.github.kernelpilot.monitor.ChargingHardware
import io.github.kernelpilot.monitor.ChargingKind
import io.github.kernelpilot.monitor.chargePreference
import io.github.kernelpilot.monitor.decodeCharging
import io.github.kernelpilot.ui.nav.BatteryMonitor
import io.github.kernelpilot.ui.nav.ChargingSettings
import io.github.kernelpilot.ui.nav.floatingShortcut
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartChargingTest {
    private val boot = "01234567-89ab-cdef-0123-456789abcdef"
    private val bootFile = "/proc/sys/kernel/random/boot_id"
    private val kernel = FakeKernel().file(bootFile, boot)
    private val shell = kernel.shell()
    private val battery = "/sys/class/power_supply/battery"
    private val slate = "$battery/batt_slate_mode"
    private val input = "$battery/input_suspend"
    private val bypass = "/sys/class/qcom-battery/bypass_charging_enable"
    private val pixel = "/sys/devices/platform/google,charger"
    private val start = "$pixel/charge_start_level"
    private val stop = "$pixel/charge_stop_level"
    private val present = "/sys/class/power_supply/usb/present"
    private val sample = ChargeSample(true, 80f, 35f, true, 0)
    private var state = ChargeState(ChargeOptions(limit = true), slate, boot)
    private val saved = mutableListOf<ChargeState>()
    private fun controller(root: HostShell = shell) = ChargeController(ChargingHardware(kernel.io(root, direct = false))) { old, next ->
        if (state != old) false else {
            state = decodeCharging(AppJson.encodeToString(ChargeState.serializer(), next))
            saved += state
            true
        }
    }

    @After fun cleanup() { kernel.cleanup() }

    @Test fun chargingIsLocalAndNavigatesUnderBatteryMonitor() {
        assertFalse(Settings.ALL.any { it.key == chargePreference.key })
        assertFalse(decodeCharging(null).needsService)
        assertEquals(ChargingSettings, floatingShortcut("charging_settings").route)
        assertEquals(BatteryMonitor, floatingShortcut("charging_settings").parent)
        assertNull(ChargingControl.find("/sys/class/power_supply/battery/arbitrary"))
    }

    @Test fun menuKeepsTheLastControlDuringRecheckAndDropsItOnFailureOrRootChange() = runTest {
        kernel.file(ChargingControl.SONY, "0")
        val hardware = ChargingHardware(kernel.io(shell))
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var checks = 0
        val menu = ChargingDiscovery { preferred ->
            if (++checks == 2) {
                started.complete(Unit)
                resume.await()
            }
            hardware.detect(preferred)
        }
        val sony = menu.refresh(null, prefetch = true)
        assertEquals(ChargingControl.SONY, sony.control?.path)
        assertEquals(sony, menu.refresh(ChargingControl.SONY, prefetch = true))
        assertNull(menu.cached(slate))
        val recheck = async { menu.refresh(null) }
        started.await()
        assertEquals(sony, menu.cached(null))
        shell.revoke()
        resume.complete(Unit)
        assertEquals(ChargingAccess.NO_ROOT, recheck.await().access)
        assertNull(menu.cached(null))
        shell.grant()
        assertEquals(sony, menu.refresh(null))
        menu.invalidate()
        assertNull(menu.cached(null))
    }

    @Test fun bypassLabelsAreReservedForDriversThatLeaveInputAvailable() {
        for (path in listOf(ChargingControl.SONY, bypass)) {
            assertEquals(R.string.charge_bypass_active, state.copy(path = path, status = ChargeStatus.MANUAL).statusLabel)
            assertEquals(R.string.charge_bypass_screen, state.copy(path = path, status = ChargeStatus.SCREEN).statusLabel)
            assertEquals(R.string.charge_paused_heat, state.copy(path = path, status = ChargeStatus.HOT).statusLabel)
        }
        assertEquals(R.string.charge_paused_manual, state.copy(status = ChargeStatus.MANUAL).statusLabel)
        assertEquals(R.string.charge_paused_screen, state.copy(status = ChargeStatus.SCREEN).statusLabel)
    }

    @Test fun discoveryChecksBootRootModePolarityAndCompletePairsWithoutWriting() = runTest {
        val hardware = ChargingHardware(kernel.io(shell))
        shell.revoke()
        assertEquals(ChargingAccess.NO_ROOT, hardware.detect().access)
        shell.grant()
        kernel.file(start, "0").file(slate, "2").file(bypass, "0", writable = false)
        assertEquals(ChargingAccess.READ_ONLY, hardware.detect().access)
        kernel.file("$battery/charging_enabled", "1")
        val enabled = requireNotNull(hardware.detect().control)
        assertEquals(0, enabled.pause)
        assertFalse(enabled.manual)
        kernel.file(slate, "0")
        assertEquals(ChargingKind.SLATE, hardware.detect().control?.kind)
        assertFalse(requireNotNull(ChargingControl.find(slate)).bypass)
        assertTrue(kernel.root.resolve(bypass.removePrefix("/")).setWritable(true))
        val dedicated = requireNotNull(hardware.detect().control)
        assertEquals(ChargingKind.BYPASS, dedicated.kind)
        assertTrue(dedicated.bypass)
        assertFalse(shell.log.any { it.startsWith("printf ") })
        kernel.file(bootFile, "bad id")
        assertEquals(ChargingAccess.NO_BOOT_ID, ChargingHardware(kernel.io(shell)).detect().access)
    }

    @Test fun independentHeatAndLevelLatchesNeedConfirmedCooldown() {
        val policy = ChargePolicy()
        state = state.copy(options = state.options.copy(thermal = true, screen = true))
        fun poll(level: Int, temperature: Float?, elapsed: Long, screen: Boolean = false): ChargeStatus {
            state = policy.decide(state, requireNotNull(state.control),
                ChargeSample(true, level.toFloat(), temperature, screen, elapsed)).state
            return state.status
        }
        assertEquals(ChargeStatus.LIMIT, poll(80, 39f, 0))
        assertEquals(ChargeStatus.HOT, poll(79, 40f, 1000))
        assertEquals(ChargeStatus.HOT, poll(79, 38f, 2000))
        assertEquals(ChargeStatus.HOT, poll(79, null, 13000))
        assertEquals(ChargeStatus.HOT, poll(79, 37f, 14000))
        assertEquals(ChargeStatus.HOT, poll(79, 37f, 23999))
        assertEquals(ChargeStatus.LIMIT, poll(79, 37f, 24000))
        assertEquals(ChargeStatus.SCREEN, poll(75, 37f, 25000, screen = true))
        assertEquals(ChargeStatus.WATCHING, poll(75, 37f, 26000))
        assertEquals(ChargeStatus.HOT, poll(83, 41f, 27000))
        state = state.copy(options = state.options.copy(fullOnce = true))
        assertEquals(ChargeStatus.HOT, poll(74, 41f, 28000))
        assertEquals(ChargeStatus.HOT, poll(74, 38f, 29000))
        assertEquals(ChargeStatus.FULL_ONCE, poll(83, 38f, 39000, screen = true))
    }

    @Test fun restartAdoptsPausedHardwareAndRestoresAtResumeEvenWithoutAnotherWrite() = runTest {
        kernel.file(slate, "0")
        controller().reconcile(state, sample)
        assertEquals(ChargeClaim(listOf(0), listOf(1)), saved.first().claim)
        assertTrue(state.claim?.verified == true)
        assertEquals("1", kernel.read(slate))
        val recovered = controller()
        recovered.reconcile(state, sample.copy(level = 77f))
        assertEquals("1", kernel.read(slate))
        recovered.reconcile(state, sample.copy(level = 75f))
        assertEquals("0", kernel.read(slate))
        assertNull(state.claim)
        assertEquals(2, shell.log.count { it.startsWith("printf ") })
    }

    @Test fun raisingTheStopLevelReleasesTheOldLimitAndHonorsTheNewOne() = runTest {
        kernel.file(ChargingControl.SONY, "0")
        val device = ChargingHardware(kernel.io(shell)).detect()
        val sony = requireNotNull(device.control)
        assertEquals(ChargingControl.SONY, sony.path)
        assertEquals(ChargingKind.PAUSE, sony.kind)
        assertTrue(sony.bypass && sony.manual)
        state = state.copy(path = ChargingControl.SONY)
        val controller = controller()
        controller.reconcile(state, sample)
        assertEquals("1", kernel.read(ChargingControl.SONY))
        state = state.edit(device) { it.copy(stop = 90) }
        controller.reconcile(state, sample)
        assertEquals("0", kernel.read(ChargingControl.SONY))
        controller.reconcile(state, sample.copy(level = 90f))
        assertEquals("1", kernel.read(ChargingControl.SONY))
    }

    @Test fun reconnectCannotBypassTheThermalCooldown() = runTest {
        kernel.file(slate, "0")
        state = state.copy(options = ChargeOptions(thermal = true))
        val controller = controller()
        controller.reconcile(state, sample.copy(temperature = 40f))
        controller.reconcile(state, sample.copy(temperature = 38f, elapsed = 1000))
        controller.reconcile(state, sample.copy(plugged = false, elapsed = 9000))
        assertEquals("0", kernel.read(slate))
        controller.reconcile(state, sample.copy(temperature = 38f, elapsed = 11000))
        assertEquals(ChargeStatus.HOT, state.status)
        assertEquals("1", kernel.read(slate))
        controller.reconcile(state, sample.copy(temperature = 38f, elapsed = 21000))
        assertEquals("0", kernel.read(slate))
    }

    @Test fun interruptedPauseIsReconciledAgainstCurrentPreferencesOnRestart() = runTest {
        kernel.file(slate, "1")
        state = state.copy(limited = true, claim = ChargeClaim(listOf(0), listOf(1)),
            options = state.options.copy(fullOnce = true))
        controller().reconcile(state, sample)
        assertEquals("0", kernel.read(slate))
        assertNull(state.claim)
        assertEquals(ChargeStatus.FULL_ONCE, state.status)
        controller().reconcile(state, sample.copy(plugged = false))
        assertFalse(state.options.fullOnce)
    }

    @Test fun bootChangeCannotRestoreAnOldClaimOrCarryOneTimeChoices() = runTest {
        kernel.file(slate, "1")
        state = state.copy(boot = "previous", limited = true, claim = ChargeClaim(listOf(0), listOf(1), true),
            options = state.options.copy(manual = true, fullOnce = true))
        val previous = state
        controller().reconcile(state, sample)
        assertFalse(state.needsService)
        assertEquals("1", kernel.read(slate))
        assertFalse(shell.log.any { it.startsWith("printf ") })
        val optedIn = previous.copy(options = previous.options.copy(onBoot = true)).forBoot(boot)
        assertTrue(optedIn.options.limit)
        assertFalse(optedIn.options.manual || optedIn.options.fullOnce || optedIn.limited)
        assertNull(optedIn.claim)
    }

    @Test fun globalBootSwitchAndRecoveryFileBlockReactivationButNeverBlockRestoration() = runTest {
        kernel.file(slate, "0")
        val persisted = state.copy(boot = "previous", options = ChargeOptions(limit = true, onBoot = true))
        state = persisted
        controller().reconcile(state, sample, bootEnabled = false)
        assertFalse(state.needsService)
        assertEquals("0", kernel.read(slate))
        state = persisted
        val blocked = HostShell { if ("kernelpilot_noboot" in it) "true" else it }
        controller(blocked).reconcile(state, sample)
        assertFalse(state.needsService)
        assertEquals("0", kernel.read(slate))
        state = persisted
        val allowed = HostShell { if ("kernelpilot_noboot" in it) "false" else it }
        controller(allowed).reconcile(state, sample)
        assertEquals("1", kernel.read(slate))
        state = state.disable()
        controller(blocked).reconcile(state, sample, bootEnabled = false)
        assertEquals("0", kernel.read(slate))
        assertFalse(state.needsService)
    }

    @Test fun inputSuspendUsesPhysicalPresenceAndUnplugReleasesIt() = runTest {
        state = state.copy(path = input)
        kernel.file(input, "0").file(present, "1")
        val controller = controller()
        controller.reconcile(state, sample)
        controller.reconcile(state, sample.copy(plugged = false, level = 79f))
        assertEquals("1", kernel.read(input))
        kernel.file(present, "0")
        controller.reconcile(state, sample.copy(plugged = false))
        assertEquals("0", kernel.read(input))
        assertNull(state.claim)
        assertEquals(ChargeStatus.WAITING, state.status)
    }

    @Test fun oneTimeFullChargeSurvivesDelayedOnlineReportAfterInputResumes() = runTest {
        kernel.file(input, "0").file(present, "1")
        state = state.copy(path = input)
        val controller = controller()
        controller.reconcile(state, sample)
        val offline = sample.copy(plugged = false)
        state = state.copy(options = state.options.copy(fullOnce = true))
        controller.reconcile(state, offline)
        assertNull(state.claim)
        assertEquals("0", kernel.read(input))
        controller.reconcile(state, offline)
        controller.reconcile(state, sample)
        assertEquals(ChargeStatus.FULL_ONCE, state.status)
        assertEquals("0", kernel.read(input))
        kernel.file(present, "0")
        controller.reconcile(state, offline)
        assertFalse(state.options.fullOnce)
    }

    @Test fun manualBypassClearsOnUnplugAndInvertedOplusSwitchIsRestoredOnDisable() = runTest {
        val oplus = "/sys/class/oplus_chg/battery/mmi_charging_enable"
        kernel.file(bypass, "0").file(oplus, "1")
        state = state.copy(path = bypass, options = ChargeOptions(manual = true))
        val controller = controller()
        controller.reconcile(state, sample)
        assertEquals("1", kernel.read(bypass))
        controller.reconcile(state, sample.copy(plugged = false))
        assertEquals("0", kernel.read(bypass))
        assertFalse(state.needsService)
        state = state.copy(path = oplus, options = ChargeOptions(limit = true))
        controller.reconcile(state, sample)
        assertEquals("0", kernel.read(oplus))
        state = state.disable()
        controller.reconcile(state, null)
        assertEquals("1", kernel.read(oplus))
        assertFalse(state.needsService)
    }

    @Test fun rediscoveryKeepsTheSelectedOemSwitchAndItsPolarity() = runTest {
        kernel.file(bypass, "0")
        val hardware = ChargingHardware(kernel.io(shell))
        val controller = controller()
        for ((path, normal) in listOf(
            "$battery/op_disable_charge" to 0,
            "$battery/charging_enabled" to 1,
            "/sys/devices/platform/lge-unified-nodes/charging_enable" to 1,
        )) {
            kernel.file(path, normal.toString())
            val selected = requireNotNull(hardware.detect(path).control)
            assertEquals(path, selected.path)
            assertFalse(selected.manual)
            assertFalse(selected.bypass)
            state = ChargeState(ChargeOptions(limit = true), path, boot)
            controller.reconcile(state, sample)
            assertEquals((1 - normal).toString(), kernel.read(path))
            state = state.disable()
            controller.reconcile(state, null)
            assertEquals(normal.toString(), kernel.read(path))
        }
        assertFalse(shell.log.any { it.startsWith("printf ") && bypass in it })
    }

    @Test fun everySupportedLayoutCanBeDiscoveredAloneAppliedAndRestored() = runTest {
        val enabledWhenCharging = setOf("charging_enabled", "charging_enable", "mmi_charging_enable")
        for (node in ChargingControl.known) {
            val fixture = FakeKernel().file(bootFile, boot)
            try {
                val original = when {
                    node.levels -> listOf(0, 100)
                    node.path.substringAfterLast('/') in enabledWhenCharging -> listOf(1)
                    else -> listOf(0)
                }
                node.paths.zip(original).forEach { (path, value) -> fixture.file(path, value.toString()) }
                val hardware = ChargingHardware(fixture.io(fixture.shell(), direct = false))
                val support = hardware.detect()
                assertEquals(node.path, node, support.control)
                state = ChargeState().edit(support) { it.copy(limit = true) }
                val controller = ChargeController(hardware) { before, after ->
                    assertEquals(state, before)
                    state = after
                    true
                }
                controller.reconcile(state, sample)
                assertTrue(node.path, state.claim?.verified == true)
                assertEquals(node.path, if (node.levels) listOf(75, 80) else listOf(1 - original.single()), hardware.read(node))
                state = state.disable()
                controller.reconcile(state, null)
                assertNull(node.path, state.claim)
                assertEquals(node.path, original, hardware.read(node))
            } finally {
                fixture.cleanup()
            }
        }
    }

    @Test fun preservesOtherControllersPausesAndStopsWhenTheDriverReverts() = runTest {
        kernel.file(slate, "1")
        controller().reconcile(state, sample)
        assertEquals(ChargeStatus.CONFLICT, state.status)
        assertNull(state.claim)
        assertEquals("1", kernel.read(slate))
        kernel.file(slate, "0")
        state = state.copy(options = ChargeOptions(limit = true))
        val controller = controller()
        controller.reconcile(state, sample)
        kernel.file(slate, "0")
        controller.reconcile(state, sample.copy(elapsed = 61_000L))
        assertEquals(ChargeStatus.CONFLICT, state.status)
        assertFalse(state.needsService)
        assertEquals("0", kernel.read(slate))
    }

    @Test fun failedRestoreRetainsClaimAndRetriesAfterRootReturns() = runTest {
        kernel.file(slate, "0")
        val controller = controller()
        controller.reconcile(state, sample)
        state = state.disable()
        shell.revoke()
        controller.reconcile(state, sample)
        assertEquals(ChargeStatus.RESTORE, state.status)
        assertTrue(state.needsService)
        shell.grant()
        controller.reconcile(state, sample.copy(elapsed = 61_000))
        assertEquals("0", kernel.read(slate))
        assertFalse(state.needsService)
    }

    @Test fun rootRecoveryChecksForAnExternalChangeEvenInsideTheCacheWindow() = runTest {
        kernel.file(slate, "0")
        val controller = controller()
        controller.reconcile(state, sample)
        shell.revoke()
        controller.reconcile(state, sample.copy(elapsed = 1000))
        assertEquals(ChargeStatus.RESTORE, state.status)
        kernel.file(slate, "0")
        shell.grant()
        controller.reconcile(state, sample.copy(elapsed = 2000))
        assertEquals(ChargeStatus.CONFLICT, state.status)
        assertNull(state.claim)
        assertEquals("0", kernel.read(slate))
    }

    @Test fun staleEditCannotPauseAfterTheUserDisabledChargingControl() = runTest {
        kernel.file(slate, "0")
        val stale = state
        state = state.disable()
        controller().reconcile(stale, sample)
        assertEquals("0", kernel.read(slate))
        assertFalse(state.needsService)
    }

    @Test fun pixelWritesStopFirstWhenNecessaryAndDoesNotOverrideDefender() = runTest {
        kernel.file(start, "90").file(stop, "100")
        state = state.copy(path = pixel)
        val controller = controller()
        controller.reconcile(state, sample.copy(level = 55f))
        assertEquals("75", kernel.read(start))
        assertEquals("80", kernel.read(stop))
        assertEquals(ChargeStatus.LEVELS, state.status)
        state = state.copy(options = state.options.copy(fullOnce = true))
        controller.reconcile(state, sample)
        assertEquals("100", kernel.read(stop))
        assertEquals("90", kernel.read(start))
        val writes = shell.log.filter { it.startsWith("printf ") }
        assertEquals(listOf(start, stop, stop, start), writes.map { if (start in it) start else stop })
        kernel.file(start, "65").file(stop, "70")
        state = state.copy(options = ChargeOptions(limit = true))
        controller.reconcile(state, sample)
        assertEquals(ChargeStatus.CONFLICT, state.status)
        assertEquals("70", kernel.read(stop))
    }

    @Test fun rejectedPixelStopRollsBackFirstWriteAndReportsFailure() = runTest {
        kernel.file(start, "0").file(stop, "100")
        state = state.copy(path = pixel)
        val rejected = HostShell { if (it.startsWith("printf ") && stop in it) "exit 1" else it }
        controller(rejected).reconcile(state, sample)
        assertEquals("0", kernel.read(start))
        assertEquals("100", kernel.read(stop))
        assertEquals(ChargeStatus.FAILED, state.status)
        assertFalse(state.needsService)
    }

    @Test fun pixelAcceptsNumericPaddingAndLeavesAnExternallyReplacedPairAlone() = runTest {
        kernel.file(start, "000").file(stop, "100")
        state = state.copy(path = pixel)
        val padded = HostShell { command ->
            if (command.startsWith("printf ")) command.replace("'75'", "'075'").replace("'80'", "'080'")
            else command
        }
        val controller = controller(padded)
        controller.reconcile(state, sample)
        assertEquals(ChargeStatus.LEVELS, state.status)
        assertEquals("075", kernel.read(start))
        assertEquals("080", kernel.read(stop))
        kernel.file(stop, "85")
        state = state.disable()
        controller.reconcile(state, null)
        assertEquals(ChargeStatus.CONFLICT, state.status)
        assertEquals("075", kernel.read(start))
        assertEquals("85", kernel.read(stop))
    }

    @Test fun restoreOfBothPixelValuesSurvivesFailureAfterTheFirstWrite() = runTest {
        kernel.file(start, "90").file(stop, "100")
        state = state.copy(path = pixel)
        controller().reconcile(state, sample)
        state = state.disable()
        val rejected = HostShell { if (it.startsWith("printf ") && start in it) "exit 1" else it }
        controller(rejected).reconcile(state, sample)
        assertEquals("75", kernel.read(start))
        assertEquals("100", kernel.read(stop))
        assertEquals(ChargeStatus.RESTORE, state.status)
        assertTrue(state.needsService)
        controller().reconcile(state, sample.copy(elapsed = 61_000))
        assertEquals("90", kernel.read(start))
        assertEquals("100", kernel.read(stop))
        assertFalse(state.needsService)
    }

    @Test fun retryingOneUnreadableDisconnectDoesNotDisableTheRule() = runTest {
        kernel.file(input, "0")
        state = state.copy(path = input)
        val controller = controller()
        controller.reconcile(state, sample)
        val unplugged = sample.copy(plugged = false)
        kernel.file(input, "")
        controller.reconcile(state, unplugged)
        assertEquals(ChargeStatus.RESTORE, state.status)
        kernel.file(input, "1")
        controller.reconcile(state, unplugged.copy(elapsed = 1000))
        assertEquals("0", kernel.read(input))
        assertEquals(ChargeStatus.WAITING, state.status)
        assertTrue(state.options.limit)
    }

    @Test fun repeatedUnverifiableDisconnectsStopInputSuspendFeedback() = runTest {
        kernel.file(input, "0")
        state = state.copy(path = input)
        val controller = controller()
        repeat(2) { index ->
            controller.reconcile(state, sample.copy(elapsed = index * 2000L))
            assertEquals("1", kernel.read(input))
            controller.reconcile(state, sample.copy(plugged = false, elapsed = index * 2000L + 500))
            assertEquals("0", kernel.read(input))
        }
        assertEquals(ChargeStatus.DISCONNECT, state.status)
        assertFalse(state.needsService)
    }

    @Test fun invalidSettingsAndIncompatibleControlsAreRejected() {
        val thresholds = requireNotNull(ChargingControl.find(pixel))
        assertFalse(ChargeOptions(resume = 80).valid(thresholds))
        assertFalse(ChargeOptions(thermal = true).valid(thresholds))
        assertFalse(ChargeOptions(screen = true).valid(requireNotNull(ChargingControl.find(input))))
        assertTrue(ChargeOptions(screen = true).valid(requireNotNull(ChargingControl.find(ChargingControl.SONY))))
    }
}
