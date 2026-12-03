package io.github.kernelpilot

import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.flash.BootSlot
import io.github.kernelpilot.flash.BootSlotControl
import io.github.kernelpilot.flash.BootSlotRestriction
import io.github.kernelpilot.flash.BootSlotVisibility
import io.github.kernelpilot.flash.NextBootAvailability
import io.github.kernelpilot.flash.SlotFlag
import io.github.kernelpilot.flash.SnapshotMergeStatus
import io.github.kernelpilot.flash.SwitchOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BootSlotControlTest {

    private class FakeBootctlEnv(
        var numberSlots: String = "2",
        var currentSlot: Int = 0,
        var activeBootSlot: Int? = 0,
        var bootable: MutableMap<Int, Pair<Int, Pair<String, String>>> = mutableMapOf(
            0 to (0 to ("" to "")),
            1 to (0 to ("" to "")),
        ),
        var successful: MutableMap<Int, Pair<Int, Pair<String, String>>> = mutableMapOf(
            0 to (0 to ("" to "")),
            1 to (0 to ("" to "")),
        ),
        var mergeStatusOut: String = "none",
        var mergeStatusCode: Int = 0,
        var mergeStatusErr: String = "",
        var activeBootSlotCode: Int = 0,
        var activeBootSlotErr: String = "",
        var setSlotCode: Int = 0,
        var setSlotErr: String = "",
        var applySetSlot: Boolean = true,
        var bootctlInstalled: Boolean = true,
        var numberSlotsCode: Int = 0,
        var numberSlotsErr: String = "",
        var onBeforeSetSlot: (() -> Unit)? = null,
    ) {
        val dir: File = Files.createTempDirectory("kp-bootctl").toFile()
        val sysRoot: File = File(dir, "sysroot").apply { mkdirs() }
        private val binDir: File = File(dir, "bin").apply { mkdirs() }
        private val stateDir: File = File(dir, "state").apply { mkdirs() }
        val logFile: File = File(dir, "bootctl.log")

        fun syncStateFiles() {
            File(stateDir, "num_slots_out").writeText(numberSlots)
            File(stateDir, "num_slots_rc").writeText(numberSlotsCode.toString())
            File(stateDir, "num_slots_err").writeText(numberSlotsErr)
            File(stateDir, "current_slot").writeText(currentSlot.toString())
            File(stateDir, "active_slot_out").writeText(activeBootSlot?.toString().orEmpty())
            File(stateDir, "active_slot_rc").writeText(activeBootSlotCode.toString())
            File(stateDir, "active_slot_err").writeText(activeBootSlotErr)
            for (slot in listOf(0, 1)) {
                val (bRc, bPair) = bootable.getValue(slot)
                File(stateDir, "bootable_${slot}_rc").writeText(bRc.toString())
                File(stateDir, "bootable_${slot}_out").writeText(bPair.first)
                File(stateDir, "bootable_${slot}_err").writeText(bPair.second)
                val (sRc, sPair) = successful.getValue(slot)
                File(stateDir, "success_${slot}_rc").writeText(sRc.toString())
                File(stateDir, "success_${slot}_out").writeText(sPair.first)
                File(stateDir, "success_${slot}_err").writeText(sPair.second)
            }
            File(stateDir, "merge_out").writeText(mergeStatusOut)
            File(stateDir, "merge_rc").writeText(mergeStatusCode.toString())
            File(stateDir, "merge_err").writeText(mergeStatusErr)
            File(stateDir, "set_rc").writeText(setSlotCode.toString())
            File(stateDir, "set_err").writeText(setSlotErr)
            File(stateDir, "apply_set").writeText(if (applySetSlot) "1" else "0")

            val script = File(binDir, "bootctl")
            if (bootctlInstalled) {
                script.writeText(
                    """
                    #!/bin/sh
                    S=${q(stateDir.absolutePath)}
                    echo "$*" >> ${q(logFile.absolutePath)}
                    case "$1" in
                      get-number-slots)
                        rc=$(cat "${'$'}S/num_slots_rc")
                        out=$(cat "${'$'}S/num_slots_out")
                        err=$(cat "${'$'}S/num_slots_err")
                        [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        exit "${'$'}rc"
                        ;;
                      get-current-slot)
                        cat "${'$'}S/current_slot"
                        printf '\n'
                        exit 0
                        ;;
                      get-active-boot-slot)
                        rc=$(cat "${'$'}S/active_slot_rc")
                        out=$(cat "${'$'}S/active_slot_out")
                        err=$(cat "${'$'}S/active_slot_err")
                        [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        exit "${'$'}rc"
                        ;;
                      is-slot-bootable)
                        rc=$(cat "${'$'}S/bootable_${'$'}2_rc")
                        out=$(cat "${'$'}S/bootable_${'$'}2_out")
                        err=$(cat "${'$'}S/bootable_${'$'}2_err")
                        [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        exit "${'$'}rc"
                        ;;
                      is-slot-marked-successful)
                        rc=$(cat "${'$'}S/success_${'$'}2_rc")
                        out=$(cat "${'$'}S/success_${'$'}2_out")
                        err=$(cat "${'$'}S/success_${'$'}2_err")
                        [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        exit "${'$'}rc"
                        ;;
                      get-snapshot-merge-status)
                        rc=$(cat "${'$'}S/merge_rc")
                        out=$(cat "${'$'}S/merge_out")
                        err=$(cat "${'$'}S/merge_err")
                        [ -n "${'$'}out" ] && printf '%s\n' "${'$'}out"
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        exit "${'$'}rc"
                        ;;
                      set-active-boot-slot)
                        rc=$(cat "${'$'}S/set_rc")
                        err=$(cat "${'$'}S/set_err")
                        apply=$(cat "${'$'}S/apply_set")
                        [ -n "${'$'}err" ] && printf '%s\n' "${'$'}err" >&2
                        if [ "${'$'}rc" -eq 0 ] && [ "${'$'}apply" = "1" ]; then
                          printf '%s' "$2" > "${'$'}S/active_slot_out"
                        fi
                        exit "${'$'}rc"
                        ;;
                      *)
                        printf 'Unknown command\n' >&2
                        exit 64
                        ;;
                    esac
                    """.trimIndent() + "\n",
                )
                script.setExecutable(true)
            } else {
                script.delete()
            }
        }

        fun writeSysFile(relativePath: String, content: String) {
            val file = File(sysRoot, relativePath.removePrefix("/"))
            file.parentFile?.mkdirs()
            file.writeText(content)
        }

        fun shell(root: Boolean = true): HostShell {
            syncStateFiles()
            val pathPrefix = if (bootctlInstalled) {
                "PATH=${q(binDir.absolutePath)}:\$PATH\n"
            } else {
                // Avoid picking up the host OS's /usr/bin/bootctl (systemd-boot on Arch Linux).
                "PATH=${q(binDir.absolutePath)}\n"
            }
            return HostShell(
                root = root,
                prelude = { pathPrefix },
                intercept = { script ->
                    if ("set-active-boot-slot" in script) {
                        onBeforeSetSlot?.invoke()
                        syncStateFiles()
                    }
                    script
                },
            )
        }

        fun calls(): List<String> = if (logFile.isFile) logFile.readLines().filter { it.isNotBlank() } else emptyList()

        fun cleanup() {
            dir.deleteRecursively()
        }
    }

    private fun abProps(slotSuffix: String = "_a", virtualAb: Boolean = true): (String) -> String = { name ->
        when (name) {
            "ro.boot.slot_suffix" -> slotSuffix
            "ro.build.ab_update" -> "true"
            "ro.virtual_ab.enabled" -> if (virtualAb) "true" else "false"
            else -> ""
        }
    }

    @Test
    fun runningA_switchToB_andSwitchBackWithoutRebooting() = runTest {
        val env = FakeBootctlEnv(currentSlot = 0, activeBootSlot = 0)
        try {
            val shell = env.shell()
            val control = BootSlotControl(shell, propReader = abProps("_a"), sysRoot = env.sysRoot.absolutePath)

            // Running A, next boot A
            val initial = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, initial.visibility)
            assertEquals(BootSlot.A, initial.runningSlot)
            assertEquals(BootSlot.A, initial.nextBootSlot)
            assertEquals(NextBootAvailability.KNOWN, initial.nextBootAvailability)
            assertFalse(initial.rebootPending)
            assertEquals(SlotFlag.TRUE, initial.info(BootSlot.A).bootable)
            assertEquals(SlotFlag.TRUE, initial.info(BootSlot.B).bootable)
            assertNull(initial.restriction)

            // Switch A -> B with authoritative readback
            val switched = control.switchSlot(BootSlot.B)
            assertTrue("Expected Verified, got $switched", switched is SwitchOutcome.Verified)
            val afterB = (switched as SwitchOutcome.Verified).state
            assertEquals(BootSlot.A, afterB.runningSlot)
            assertEquals(BootSlot.B, afterB.nextBootSlot)
            assertTrue(afterB.rebootPending)

            // Selecting B again is a no-op (no duplicate set-active-boot-slot)
            val dupCallsBefore = env.calls().count { it.startsWith("set-active-boot-slot") }
            val redundant = control.switchSlot(BootSlot.B)
            assertTrue(redundant is SwitchOutcome.AlreadySelected)
            assertEquals(dupCallsBefore, env.calls().count { it.startsWith("set-active-boot-slot") })

            // Switch back B -> A without rebooting
            val switchedBack = control.switchSlot(BootSlot.A)
            assertTrue("Expected Verified, got $switchedBack", switchedBack is SwitchOutcome.Verified)
            val afterA = (switchedBack as SwitchOutcome.Verified).state
            assertEquals(BootSlot.A, afterA.runningSlot)
            assertEquals(BootSlot.A, afterA.nextBootSlot)
            assertFalse(afterA.rebootPending)

            // get-number-slots was cached after the first successful discovery
            assertEquals(1, env.calls().count { it == "get-number-slots" })
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun runningB_switchToA_andSwitchBackToB() = runTest {
        val env = FakeBootctlEnv(currentSlot = 1, activeBootSlot = 1)
        try {
            val control = BootSlotControl(env.shell(), propReader = abProps("_b"), sysRoot = env.sysRoot.absolutePath)

            val initial = control.refresh()
            assertEquals(BootSlot.B, initial.runningSlot)
            assertEquals(BootSlot.B, initial.nextBootSlot)
            assertFalse(initial.rebootPending)
            assertEquals(BootSlot.A, initial.defaultSelection())

            val toA = control.switchSlot(BootSlot.A) as SwitchOutcome.Verified
            assertEquals(BootSlot.B, toA.state.runningSlot)
            assertEquals(BootSlot.A, toA.state.nextBootSlot)
            assertTrue(toA.state.rebootPending)
            assertEquals(BootSlot.B, toA.state.defaultSelection())

            val backToB = control.switchSlot(BootSlot.B) as SwitchOutcome.Verified
            assertEquals(BootSlot.B, backToB.state.runningSlot)
            assertEquals(BootSlot.B, backToB.state.nextBootSlot)
            assertFalse(backToB.state.rebootPending)
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun confirmedAOnlyDevicesAreHidden() = runTest {
        // Case 1: A-only properties without root does not invoke shell and hides section.
        val noRootShell = HostShell(root = false)
        val aOnlyProps: (String) -> String = { "" }
        val controlNoRoot = BootSlotControl(noRootShell, propReader = aOnlyProps)
        val s1 = controlNoRoot.refresh()
        assertEquals(BootSlotVisibility.HIDDEN, s1.visibility)
        assertTrue(noRootShell.log.isEmpty())

        // Case 2: Rooted A-only device where get-number-slots returns 1 hides section.
        val env = FakeBootctlEnv(numberSlots = "1")
        try {
            val controlRoot = BootSlotControl(env.shell(root = true), propReader = aOnlyProps, sysRoot = env.sysRoot.absolutePath)
            val s2 = controlRoot.refresh()
            assertEquals(BootSlotVisibility.HIDDEN, s2.visibility)
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun missingBootctlAndRootFailuresHandledGracefully() = runTest {
        // Unavailable/denied root on A/B device still shows running slot from props and requests root cleanly.
        val env = FakeBootctlEnv(currentSlot = 0, activeBootSlot = 0)
        try {
            val shell = env.shell(root = false)
            val control = BootSlotControl(shell, propReader = abProps("_a"), sysRoot = env.sysRoot.absolutePath)
            val denied = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, denied.visibility)
            assertEquals(BootSlot.A, denied.runningSlot)
            assertNull(denied.nextBootSlot)
            assertEquals(NextBootAvailability.UNAVAILABLE, denied.nextBootAvailability)
            assertEquals(BootSlotRestriction.RootDenied, denied.restriction)

            // Recovers after root is granted without restart.
            shell.grant()
            control.invalidateCapabilities()
            val granted = control.refresh()
            assertEquals(BootSlot.A, granted.nextBootSlot)
            assertNull(granted.restriction)
        } finally {
            env.cleanup()
        }

        // Missing bootctl binary on rooted A/B device
        val missingEnv = FakeBootctlEnv(bootctlInstalled = false)
        try {
            val control = BootSlotControl(missingEnv.shell(root = true), propReader = abProps("_a"), sysRoot = missingEnv.sysRoot.absolutePath)
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.A, state.runningSlot)
            assertNull(state.nextBootSlot)
            assertEquals(BootSlotRestriction.BootctlMissing, state.restriction)
        } finally {
            missingEnv.cleanup()
        }

        // SELinux restriction on HAL communication surfaces HalUnavailable and does not hide A/B card
        val selinuxEnv = FakeBootctlEnv(
            numberSlots = "",
            numberSlotsCode = 70,
            numberSlotsErr = "avc: denied { find } for service=android.hardware.boot.IBootControl/default",
        )
        try {
            val control = BootSlotControl(selinuxEnv.shell(root = true), propReader = abProps("_a"), sysRoot = selinuxEnv.sysRoot.absolutePath)
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.A, state.runningSlot)
            assertNull(state.nextBootSlot)
            assertTrue(state.restriction is BootSlotRestriction.HalUnavailable)
        } finally {
            selinuxEnv.cleanup()
        }
    }

    @Test
    fun unsupportedHalCommandsDoNotAssumeRunningEqualsNextBoot() = runTest {
        // Legacy A/B (HAL 1.0): neither get-active-boot-slot nor get-snapshot-merge-status is supported.
        val env = FakeBootctlEnv(
            currentSlot = 0,
            activeBootSlot = null,
            activeBootSlotCode = 64,
            activeBootSlotErr = "Unknown command: get-active-boot-slot",
            mergeStatusCode = 64,
            mergeStatusOut = "",
            mergeStatusErr = "Unknown command: get-snapshot-merge-status",
        )
        try {
            val control = BootSlotControl(
                env.shell(),
                propReader = abProps("_a", virtualAb = false),
                sysRoot = env.sysRoot.absolutePath,
            )
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.A, state.runningSlot)
            // Never assume nextBootSlot == runningSlot when query is unsupported!
            assertNull(state.nextBootSlot)
            assertEquals(NextBootAvailability.UNSUPPORTED, state.nextBootAvailability)
            assertEquals(SnapshotMergeStatus.UNSUPPORTED, state.mergeStatus)
            // Legacy A/B is NOT blocked when get-snapshot-merge-status is unsupported.
            assertNull(state.restriction)

            // Switching on HAL 1.0 returns Unverified instead of fabricating verified readback.
            val outcome = control.switchSlot(BootSlot.B)
            assertTrue("Expected Unverified, got $outcome", outcome is SwitchOutcome.Unverified)
            assertNull((outcome as SwitchOutcome.Unverified).state.nextBootSlot)

            // Subsequent refresh skips cached unsupported subcommands.
            val activeCallsBefore = env.calls().count { it == "get-active-boot-slot" }
            val mergeCallsBefore = env.calls().count { it == "get-snapshot-merge-status" }
            control.refresh()
            assertEquals(activeCallsBefore, env.calls().count { it == "get-active-boot-slot" })
            assertEquals(mergeCallsBefore, env.calls().count { it == "get-snapshot-merge-status" })
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun distinguishesNegativeBootabilityFromCommandFailures() {
        // Legitimate TRUE results
        assertEquals(SlotFlag.TRUE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(0, emptyList(), emptyList())))
        assertEquals(SlotFlag.TRUE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(0, listOf("1"), emptyList())))
        assertEquals(SlotFlag.TRUE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(0, listOf("true"), emptyList())))

        // Legitimate FALSE results across HIDL (empty + EX_SOFTWARE 70), AIDL ("0" + 70), vendor exit 1 / exit 0+"0"
        assertEquals(SlotFlag.FALSE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(70, emptyList(), emptyList())))
        assertEquals(SlotFlag.FALSE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(70, listOf("0"), emptyList())))
        assertEquals(SlotFlag.FALSE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(1, emptyList(), emptyList())))
        assertEquals(SlotFlag.FALSE, BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(0, listOf("0"), emptyList())))

        // Command / HAL / SELinux failures must NOT be misclassified as FALSE
        assertEquals(
            SlotFlag.UNKNOWN,
            BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(70, emptyList(), listOf("Error calling isSlotBootable()"))),
        )
        assertEquals(
            SlotFlag.UNKNOWN,
            BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(70, emptyList(), listOf("avc: denied { call }"))),
        )
        assertEquals(
            SlotFlag.UNKNOWN,
            BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(69, emptyList(), listOf("Permission denied"))),
        )
        assertEquals(
            SlotFlag.UNSUPPORTED,
            BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(64, emptyList(), listOf("Usage: bootctl ..."))),
        )
        assertEquals(
            SlotFlag.UNKNOWN,
            BootSlotControl.parseSlotFlag(BootSlotControl.CmdOutput(126, emptyList(), emptyList())),
        )
    }

    @Test
    fun otaAndSnapshotMergeStatesBlockSwitching() = runTest {
        // 1. Merging snapshot blocks
        val mergingEnv = FakeBootctlEnv(mergeStatusOut = "merging")
        try {
            val control = BootSlotControl(mergingEnv.shell(), propReader = abProps("_a", virtualAb = true), sysRoot = mergingEnv.sysRoot.absolutePath)
            val s = control.refresh()
            assertEquals(BootSlotRestriction.SnapshotMerging, s.restriction)
            assertTrue(control.switchSlot(BootSlot.B) is SwitchOutcome.Blocked)
            assertEquals(0, mergingEnv.calls().count { it.startsWith("set-active-boot-slot") })
        } finally {
            mergingEnv.cleanup()
        }

        // 2. Snapshotted pending OTA blocks
        val snapEnv = FakeBootctlEnv(mergeStatusOut = "snapshotted")
        try {
            val control = BootSlotControl(snapEnv.shell(), propReader = abProps("_a", virtualAb = true), sysRoot = snapEnv.sysRoot.absolutePath)
            assertEquals(BootSlotRestriction.SnapshotPending, control.refresh().restriction)
        } finally {
            snapEnv.cleanup()
        }

        // 3. Unverifiable Virtual A/B merge status conservatively blocks on VAB devices
        val unverifiableVab = FakeBootctlEnv(mergeStatusOut = "unknown")
        try {
            val control = BootSlotControl(unverifiableVab.shell(), propReader = abProps("_a", virtualAb = true), sysRoot = unverifiableVab.sysRoot.absolutePath)
            assertEquals(BootSlotRestriction.VirtualAbStatusUnverifiable, control.refresh().restriction)
        } finally {
            unverifiableVab.cleanup()
        }

        // 4. Active update_engine operation (> 0) blocks
        val otaActiveEnv = FakeBootctlEnv()
        try {
            otaActiveEnv.writeSysFile("/data/misc/update_engine/prefs/update-state-next-operation", "42\n")
            val control = BootSlotControl(otaActiveEnv.shell(), propReader = abProps("_a"), sysRoot = otaActiveEnv.sysRoot.absolutePath)
            assertEquals(BootSlotRestriction.OtaInProgress, control.refresh().restriction)
        } finally {
            otaActiveEnv.cleanup()
        }

        // 5. Completed OTA in current boot (matching boot_id) blocks; old boot_id does not block
        val otaCompletedEnv = FakeBootctlEnv()
        try {
            otaCompletedEnv.writeSysFile("/proc/sys/kernel/random/boot_id", "boot-uuid-1234\n")
            otaCompletedEnv.writeSysFile("/data/misc/update_engine/prefs/update-completed-on-boot-id", "boot-uuid-1234\n")
            val control = BootSlotControl(otaCompletedEnv.shell(), propReader = abProps("_a"), sysRoot = otaCompletedEnv.sysRoot.absolutePath)
            assertEquals(BootSlotRestriction.OtaPendingReboot, control.refresh().restriction)

            otaCompletedEnv.writeSysFile("/data/misc/update_engine/prefs/update-completed-on-boot-id", "previous-boot-uuid\n")
            assertNull(control.refresh().restriction)
        } finally {
            otaCompletedEnv.cleanup()
        }

        // 6. Leftover files under /metadata/ota/snapshots do not false-positive when HAL reports mergeStatus=none
        val snapFilesEnv = FakeBootctlEnv(mergeStatusOut = "none")
        try {
            snapFilesEnv.writeSysFile("/metadata/ota/snapshots/system_b", "cow")
            val control = BootSlotControl(snapFilesEnv.shell(), propReader = abProps("_a"), sysRoot = snapFilesEnv.sysRoot.absolutePath)
            assertNull(control.refresh().restriction)
        } finally {
            snapFilesEnv.cleanup()
        }

        // 7. Active flash operation blocks
        val flashBusyEnv = FakeBootctlEnv()
        try {
            var busy = true
            val control = BootSlotControl(
                flashBusyEnv.shell(),
                propReader = abProps("_a"),
                flashBusy = { busy },
                sysRoot = flashBusyEnv.sysRoot.absolutePath,
            )
            assertEquals(BootSlotRestriction.FlashInProgress, control.refresh().restriction)
            busy = false
            assertNull(control.refresh().restriction)
        } finally {
            flashBusyEnv.cleanup()
        }
    }

    @Test
    fun rechecksSafetyImmediatelyBeforeExecutingSwitch() = runTest {
        val env = FakeBootctlEnv(currentSlot = 0, activeBootSlot = 0, mergeStatusOut = "none")
        try {
            val control = BootSlotControl(env.shell(), propReader = abProps("_a"), sysRoot = env.sysRoot.absolutePath)
            assertNull(control.refresh().restriction)

            // OTA merge starts AFTER initial screen load, BEFORE user confirms switch.
            env.mergeStatusOut = "merging"
            env.syncStateFiles()

            val outcome = control.switchSlot(BootSlot.B)
            assertTrue("Expected Blocked, got $outcome", outcome is SwitchOutcome.Blocked)
            assertEquals(BootSlotRestriction.SnapshotMerging, (outcome as SwitchOutcome.Blocked).restriction)
            assertEquals(0, env.calls().count { it.startsWith("set-active-boot-slot") })
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun unbootableDestinationRequiresExplicitConfirmation() = runTest {
        val env = FakeBootctlEnv(
            currentSlot = 0,
            activeBootSlot = 0,
            bootable = mutableMapOf(
                0 to (0 to ("" to "")),
                1 to (70 to ("" to "")), // Slot B explicitly unbootable (HIDL BoolResult::FALSE)
            ),
        )
        try {
            val control = BootSlotControl(env.shell(), propReader = abProps("_a"), sysRoot = env.sysRoot.absolutePath)
            val state = control.refresh()
            assertEquals(SlotFlag.FALSE, state.info(BootSlot.B).bootable)

            // Without explicit confirmation, switching is refused without executing bootctl.
            val refused = control.switchSlot(BootSlot.B, confirmUnbootable = false)
            assertTrue(refused is SwitchOutcome.ConfirmationRequired)
            assertEquals(0, env.calls().count { it.startsWith("set-active-boot-slot") })

            // With explicit confirmation, switching executes and verifies readback.
            val confirmed = control.switchSlot(BootSlot.B, confirmUnbootable = true)
            assertTrue(confirmed is SwitchOutcome.Verified)
            assertEquals(BootSlot.B, (confirmed as SwitchOutcome.Verified).state.nextBootSlot)
        } finally {
            env.cleanup()
        }
    }

    @Test
    fun failedSetAndReadbackMismatchNeverReportSuccess() = runTest {
        // 1. set-active-boot-slot returns non-zero error
        val failEnv = FakeBootctlEnv(
            currentSlot = 0,
            activeBootSlot = 0,
            setSlotCode = 70,
            setSlotErr = "Error setting active boot slot: HAL rejected",
        )
        try {
            val control = BootSlotControl(failEnv.shell(), propReader = abProps("_a"), sysRoot = failEnv.sysRoot.absolutePath)
            control.refresh()
            val outcome = control.switchSlot(BootSlot.B)
            assertTrue("Expected Failed, got $outcome", outcome is SwitchOutcome.Failed)
            assertEquals(BootSlot.A, (outcome as SwitchOutcome.Failed).state.nextBootSlot)
            assertFalse(outcome.state.rebootPending)
        } finally {
            failEnv.cleanup()
        }

        // 2. set-active-boot-slot exits 0, but authoritative readback still reports Slot A
        val mismatchEnv = FakeBootctlEnv(
            currentSlot = 0,
            activeBootSlot = 0,
            setSlotCode = 0,
            applySetSlot = false,
        )
        try {
            val control = BootSlotControl(mismatchEnv.shell(), propReader = abProps("_a"), sysRoot = mismatchEnv.sysRoot.absolutePath)
            control.refresh()
            val outcome = control.switchSlot(BootSlot.B)
            assertTrue("Expected VerificationMismatch, got $outcome", outcome is SwitchOutcome.VerificationMismatch)
            val mismatch = outcome as SwitchOutcome.VerificationMismatch
            assertEquals(BootSlot.B, mismatch.requested)
            assertEquals(BootSlot.A, mismatch.observed)
            assertFalse(mismatch.state.rebootPending)
        } finally {
            mismatchEnv.cleanup()
        }
    }

    @Test
    fun preventsConcurrentSwitchRequestsAndCoalescesRefreshes() = runTest {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var runCount = 0

        val fakePriv = object : Privileged {
            override val state: StateFlow<RootState> = MutableStateFlow(RootState.GRANTED)
            override suspend fun ensure(): Boolean = true
            override suspend fun run(script: String, timeoutMs: Long): ShellResult {
                runCount++
                if (runCount == 1) {
                    started.complete(Unit)
                    release.await()
                }
                return ShellResult(
                    code = 0,
                    out = listOf(
                        "@@BOOTCTL /system/bin/bootctl",
                        "@@RC num_slots 0",
                        "@@OUT_BEGIN num_slots", "2", "@@OUT_END num_slots",
                        "@@RC current_slot 0",
                        "@@OUT_BEGIN current_slot", "0", "@@OUT_END current_slot",
                        "@@RC active_slot 0",
                        "@@OUT_BEGIN active_slot", "0", "@@OUT_END active_slot",
                        "@@RC bootable_0 0",
                        "@@RC bootable_1 0",
                        "@@RC success_0 0",
                        "@@RC success_1 0",
                        "@@RC merge_status 0",
                        "@@OUT_BEGIN merge_status", "none", "@@OUT_END merge_status",
                    ),
                    err = emptyList(),
                )
            }
        }

        val control = BootSlotControl(fakePriv, propReader = abProps("_a"))

        // Coalesced refreshes only run a single root query.
        val r1 = async { control.refresh() }
        started.await()
        val r2 = async { control.refresh() }
        release.complete(Unit)
        assertEquals(BootSlot.A, r1.await().runningSlot)
        assertEquals(BootSlot.A, r2.await().runningSlot)
        assertEquals(1, runCount)

        // Concurrent switch returns Busy while a switch is already in flight.
        val switchStarted = CompletableDeferred<Unit>()
        val switchRelease = CompletableDeferred<Unit>()
        val blockingPriv = object : Privileged {
            override val state: StateFlow<RootState> = MutableStateFlow(RootState.GRANTED)
            override suspend fun ensure(): Boolean = true
            override suspend fun run(script: String, timeoutMs: Long): ShellResult {
                if ("set-active-boot-slot" in script) {
                    switchStarted.complete(Unit)
                    switchRelease.await()
                    return ShellResult(0, emptyList(), emptyList())
                }
                return ShellResult(
                    code = 0,
                    out = listOf(
                        "@@BOOTCTL /system/bin/bootctl",
                        "@@RC num_slots 0",
                        "@@OUT_BEGIN num_slots", "2", "@@OUT_END num_slots",
                        "@@RC current_slot 0",
                        "@@OUT_BEGIN current_slot", "0", "@@OUT_END current_slot",
                        "@@RC active_slot 0",
                        "@@OUT_BEGIN active_slot", if (switchRelease.isCompleted) "1" else "0", "@@OUT_END active_slot",
                        "@@RC bootable_0 0",
                        "@@RC bootable_1 0",
                        "@@RC success_0 0",
                        "@@RC success_1 0",
                        "@@RC merge_status 0",
                        "@@OUT_BEGIN merge_status", "none", "@@OUT_END merge_status",
                    ),
                    err = emptyList(),
                )
            }
        }
        val concurrentControl = BootSlotControl(blockingPriv, propReader = abProps("_a"))
        val firstSwitch = async { concurrentControl.switchSlot(BootSlot.B) }
        switchStarted.await()
        val secondSwitch = concurrentControl.switchSlot(BootSlot.A)
        assertEquals(SwitchOutcome.Busy, secondSwitch)
        switchRelease.complete(Unit)
        assertTrue(firstSwitch.await() is SwitchOutcome.Verified)
    }

    @Test
    fun fallsBackFromBrokenHidlBootctlToAidlHelperOrWorkingBinary() = runTest {
        // Case 1: Device bootctl fails with "Error getting bootctrl v1.0 module." (HIDL mismatch),
        // while the bundled AIDL helper succeeds for both queries and switching.
        val brokenEnv = FakeBootctlEnv(
            numberSlots = "",
            numberSlotsCode = 70,
            numberSlotsErr = "Error getting bootctrl v1.0 module.",
        )
        val aidlEnv = FakeBootctlEnv(currentSlot = 0, activeBootSlot = 0)
        try {
            aidlEnv.syncStateFiles()
            val aidlBin = File(aidlEnv.dir, "bin/bootctl")
            val control = BootSlotControl(
                brokenEnv.shell(root = true),
                propReader = abProps("_a", virtualAb = true),
                sysRoot = brokenEnv.sysRoot.absolutePath,
                aidlHelperPath = aidlBin.absolutePath,
            )
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.A, state.runningSlot)
            assertEquals(BootSlot.A, state.nextBootSlot)
            assertNull(state.restriction)

            val switched = control.switchSlot(BootSlot.B)
            assertTrue("Expected Verified via AIDL helper, got $switched", switched is SwitchOutcome.Verified)
            assertEquals(BootSlot.B, (switched as SwitchOutcome.Verified).state.nextBootSlot)
            assertTrue(brokenEnv.calls().isEmpty())
            assertTrue(aidlEnv.calls().any { it == "set-active-boot-slot 1" })
        } finally {
            brokenEnv.cleanup()
            aidlEnv.cleanup()
        }

        // Case 2: On a HIDL-only device, AIDL helper returns EX_UNAVAILABLE (69) and falls back
        // to the device's working bootctl binary.
        val hidlEnv = FakeBootctlEnv(currentSlot = 1, activeBootSlot = 1)
        val unavailableHelperDir = Files.createTempDirectory("kp-no-aidl").toFile()
        try {
            val noAidlHelper = File(unavailableHelperDir, "libkernelpilot_bootctl.so").apply {
                writeText("#!/bin/sh\necho 'AIDL Boot Control HAL unavailable' >&2\nexit 69\n")
                setExecutable(true)
            }
            val control = BootSlotControl(
                hidlEnv.shell(root = true),
                propReader = abProps("_b", virtualAb = false),
                sysRoot = hidlEnv.sysRoot.absolutePath,
                aidlHelperPath = noAidlHelper.absolutePath,
            )
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.B, state.runningSlot)
            assertEquals(BootSlot.B, state.nextBootSlot)
            assertNull(state.restriction)
        } finally {
            hidlEnv.cleanup()
            unavailableHelperDir.deleteRecursively()
        }

        // Case 3: Broken HIDL v1.0 binary earlier in PATH does not mask a working bootctl later in PATH.
        val workingEnv = FakeBootctlEnv(currentSlot = 0, activeBootSlot = 0)
        val brokenDir = Files.createTempDirectory("kp-broken-bootctl").toFile()
        try {
            workingEnv.syncStateFiles()
            File(brokenDir, "bootctl").apply {
                writeText("#!/bin/sh\necho 'Error getting bootctrl v1.0 module.' >&2\nexit 70\n")
                setExecutable(true)
            }
            val workingBinDir = File(workingEnv.dir, "bin")
            val shell = HostShell(
                root = true,
                prelude = { "PATH=${q(brokenDir.absolutePath)}:${q(workingBinDir.absolutePath)}:\$PATH\n" },
            )
            val control = BootSlotControl(
                shell,
                propReader = abProps("_a", virtualAb = true),
                sysRoot = workingEnv.sysRoot.absolutePath,
            )
            val state = control.refresh()
            assertEquals(BootSlotVisibility.VISIBLE, state.visibility)
            assertEquals(BootSlot.A, state.runningSlot)
            assertEquals(BootSlot.A, state.nextBootSlot)
            assertNull(state.restriction)
        } finally {
            workingEnv.cleanup()
            brokenDir.deleteRecursively()
        }
    }
}
