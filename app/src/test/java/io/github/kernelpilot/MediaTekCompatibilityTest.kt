package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class MediaTekCompatibilityTest {
    private val kernel = FakeKernel()
    private val floor = "/sys/kernel/ged/hal/custom_boost_gpu_freq"
    private val ceiling = "/sys/kernel/ged/hal/custom_upbound_gpu_freq"
    private val count = "/sys/kernel/ged/hal/total_gpu_freq_level_count"
    private val limits = "/proc/gpufreqv2/limit_table"

    @After fun cleanup() { kernel.cleanup() }

    @Test fun lockedLegacyGedRestoresModeBeforeWritingTheOppIndex() = runTest {
        kernel.file(floor, "2", writable = false).file(ceiling, "0").file(count, "3")
            .file(MediaTek.LEGACY_OPP, """
                [0] freq = 950000, volt = 81875, vsram = 91875, gpufreq_power = 1435
                [1] freq = 850000, volt = 70000, vsram = 85000, gpufreq_power = 1005
                [2] freq = 299000, volt = 61250, vsram = 85000, gpufreq_power = 242
            """.trimIndent())
        val permissions = File(kernel.root, floor.removePrefix("/")).toPath()
        Files.setPosixFilePermissions(permissions, PosixFilePermissions.fromString("r--r--r--"))
        val shell = HostShell { script ->
            if ("opened=0" !in script) script else {
                // Model the kernfs permission check independently of the host user's privileges.
                val denyFirstOpen = script.replaceFirst("} 3>\"${'$'}node\"", "} 3>\"${'$'}node/first-open\"")
                """
                    stat() { command stat -c '%a:0' "${'$'}3"; }
                    printf() {
                        [ "${'$'}(command stat -c '%a' ${q(permissions.toString())})" = 444 ] || return 42
                        command printf "${'$'}@"
                    }
                """.trimIndent() + "\n" + denyFirstOpen
            }
        }
        val io = kernel.io(shell)
        val spec = MediaTek.specs(io).single { it.id == "mtk.ged.floor" }
        assertEquals("850 MHz", spec.valueLabels["1"])
        assertEquals(WriteOutcome.Applied("1"), TunableRepository(io).apply(spec, "1"))
        assertEquals("r--r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(permissions)))
        assertEquals("1", kernel.read(floor))
        assertEquals("0", kernel.read(ceiling))
    }

    @Test fun gedStoreErrorsNeverTriggerASecondWriteOrChmod() = runTest {
        kernel.file(floor, "2")
        val shell = HostShell { script ->
            if ("opened=0" !in script) script else """
                printf() { echo 'driver rejected the write' >&2; return 42; }
                chmod() { echo 'unexpected chmod' >&2; return 43; }
            """.trimIndent() + "\n" + script
        }
        val result = kernel.io(shell).writeGedFloorIndex("1")
        assertEquals(WriteOutcome.Failed("driver rejected the write", 42), result)
    }

    @Test fun modernFloorVerifiesThePowerHalSlotAndRecognizesCompetingCeilings() = runTest {
        kernel.file(floor, "2").file(ceiling, "0").file(count, "3")
            .file(MediaTek.OPP, """
                [00] freq: 950000, volt: 81875, vsram: 91875
                [01] freq: 850000, volt: 70000, vsram: 85000
                [02] freq: 299000, volt: 61250, vsram: 85000
            """.trimIndent())
        fun state(powerHalFloor: Int, thermalCeiling: Int) = """
            [id] [name] [priority] [ceiling] [floor] [c_enable] [f_enable]
            0 SEGMENT 9 0 2 1 1
            4 THERMAL_AP 6 $thermalCeiling -1 1 1
            13 POWERHAL 2 -1 $powerHalFloor 1 1
            14 FIXCMD 2 -1 -1 1 1
        """.trimIndent()
        var readback = state(1, -1)
        val shell = HostShell { script ->
            if ("opened=0" !in script) script else
                script + "\nstatus=${'$'}?; [ \"${'$'}status\" = 0 ] || exit \"${'$'}status\"; printf '%s\\n' ${q(readback)} > ${q("${kernel.root}$limits")}"
        }
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        kernel.file(limits, state(2, -1))
        val spec = MediaTek.specs(io).single { it.id == "mtk.ged.floor" }
        assertEquals(WriteOutcome.Applied("1"), repo.apply(spec, "1"))
        readback = state(2, -1)
        assertEquals(WriteOutcome.Overridden("1", "2"), repo.apply(spec, "1"))
        readback = state(1, 2)
        assertEquals(WriteOutcome.Overridden("1", null), repo.apply(spec, "1"))
        readback = state(-1, 2)
        assertEquals(WriteOutcome.Applied("2"), repo.apply(spec, "2"))
        readback = ""
        assertEquals(WriteOutcome.Failed("Could not verify the minimum GPU frequency"), repo.apply(spec, "1"))
        assertFalse(shell.log.any { "/proc/gpufreqv2/gpufreq_status" in it })
    }

    @Test fun independentStackFloorSurvivesPowerHalChangesAndCanBeReleased() = runTest {
        val fixed = "/proc/gpufreqv2/fix_target_opp_index"
        kernel.file(MediaTek.OPP, "[0] freq: 999000, volt: 75000\n[1] freq: 777000, volt: 70000")
            .file(MediaTek.STACK_OPP, """
                [0] freq: 950000, volt: 75000
                [1] freq: 850000, volt: 70000
                [2] freq: 299000, volt: 65000
            """.trimIndent())
            .file(count, "3")
            .file(ceiling, "0")
            .file(floor, "2", writable = false)
            .file(fixed, "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled")

        fun state(request: Int, cap: Int = -1, vendor: Int = 2) = """
            [id] [name] [priority] [ceiling] [floor] [c_enable] [f_enable]
            0 SEGMENT 9 0 2 1 1
            4 THERMAL_AP 6 $cap -1 1 1
            5 THERMAL_EB 6 -1 -1 1 1
            6 SRAMRC 5 -1 -1 1 1
            7 BATT_OC 4 -1 -1 1 1
            8 BATT_PERCENT 4 -1 -1 1 1
            9 LOW_BATT 4 -1 -1 1 1
            12 POWERHAL 2 -1 $vendor 1 1
            13 FIXCMD 2 0 $request 1 1
        """.trimIndent()
        kernel.file(limits, state(-1))
        var honor = true
        val shell = HostShell { script ->
            when {
                script.startsWith("printf ") && script.endsWith("$limits'") && !honor -> "true"
                script.startsWith("printf ") && script.endsWith("$limits'") -> {
                    val next = if ("'set 13 -3 -2'" in script) state(-1, cap = 2) else state(1)
                    "printf '%s\\n' ${q(next)} > ${q("${kernel.root}$limits")}"
                }
                else -> script
            }
        }
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        val controls = MediaTek.specs(io)
        val spec = controls.single { it.id == "mtk.ged.floor" }
        val cap = controls.single { it.id == "mtk.ged.cap" }
        assertEquals(limits, spec.path)
        assertEquals("850 MHz", spec.valueLabels["1"])
        assertEquals("2", repo.load(listOf(spec)).single().value)
        assertFalse(spec.allowBoot)
        assertEquals(WriteOutcome.Applied("1"), repo.apply(spec, "1"))
        assertTrue(shell.log.any { "'set 13 -3 1'" in it && it.endsWith("$limits'") })
        assertEquals("2", kernel.read(floor))
        assertEquals("0", kernel.read(ceiling))
        kernel.file(limits, state(1, vendor = -1))
        assertEquals("1", repo.load(listOf(spec)).single().value)
        assertTrue(repo.apply(cap, "2") is WriteOutcome.Failed)

        kernel.file(limits, state(1, cap = 2))
        val before = shell.log.count { "'set 13" in it }
        assertEquals(WriteOutcome.Overridden("0", "1"), repo.apply(spec, "0"))
        assertEquals(before, shell.log.count { "'set 13" in it })
        assertEquals(WriteOutcome.Applied("2"), repo.apply(spec, "2"))
        assertTrue(shell.log.any { "'set 13 -3 -2'" in it })
        assertTrue("13 FIXCMD 2 0 -1 1 1" in kernel.read(limits))
        assertTrue("4 THERMAL_AP 6 2 -1 1 1" in kernel.read(limits))

        // The old GED floor getter can still report a higher boost after FIXCMD is released.
        assertTrue(File(kernel.root, floor.removePrefix("/")).setWritable(true))
        kernel.file(floor, "0")
        assertEquals(WriteOutcome.Applied("2"), repo.apply(cap, "2"))
        assertEquals("2", kernel.read(ceiling))
        assertTrue("13 FIXCMD 2 0 -1 1 1" in kernel.read(limits))
        // A missing limiter snapshot leaves the original verified GED path available.
        kernel.file(floor, "2", writable = false)
        kernel.file(limits, "")
        assertEquals(WriteOutcome.Applied("1"), repo.apply(cap, "1"))

        kernel.file(limits, state(-1))
        honor = false
        assertEquals(WriteOutcome.Overridden("1", "2"), repo.apply(spec, "1"))
        assertFalse(shell.log.any { "/proc/gpufreqv2/gpufreq_status" in it || "chmod" in it })
    }

    @Test fun ppmUsesFreshPolicyIdAndFormattedReadbackOnlyForVerifiedControls() = runTest {
        val enabled = "/proc/ppm/enabled"
        val status = "/proc/ppm/policy_status"
        val dump = "/proc/ppm/dump_policy_list"
        fun policies(id: Int, enabled: String) = "[4] PPM_POLICY_THERMAL: enabled\n" +
            "[$id] PPM_POLICY_SYS_BOOST: $enabled\n\nUsage: echo <idx> <1/0> > /proc/ppm/policy_status"
        kernel.file(enabled, "ppm is enabled\n")
            .file(status, policies(6, "disabled"))
            .file(dump, "[6] PPM_POLICY_SYS_BOOST (priority: 1)")
        var honorPolicyWrite = true
        val shell = HostShell { script ->
            when {
                script.startsWith("printf ") && script.endsWith("$enabled'") ->
                    "printf '%s\\n' 'ppm is disabled' > ${q("${kernel.root}$enabled")}"
                script.startsWith("printf ") && script.endsWith("$status'") && honorPolicyWrite ->
                    "printf '%s\\n' ${q(policies(12, "enabled"))} > ${q("${kernel.root}$status")}"
                script.startsWith("printf ") && script.endsWith("$status'") -> "true"
                else -> script
            }
        }
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        val specs = MediaTek.ppmSpecs(io)
        val byId = specs.associateBy { it.id }
        val global = byId.getValue("mtk.ppm.enabled")
        val boost = byId.getValue("mtk.ppm.PPM_POLICY_SYS_BOOST")
        assertFalse(shell.log.any { it.startsWith("printf ") })
        assertFalse(specs.any { it.path == dump || it.allowBoot })
        assertTrue(repo.load(specs).all { it.availability == Availability.WRITABLE })
        kernel.file(status, policies(12, "disabled"))
        assertEquals(WriteOutcome.Applied("1"), repo.apply(boost, "1"))
        assertTrue(shell.log.any { it.startsWith("printf ") && "'12 1' > " in it && it.endsWith("$status'") })
        honorPolicyWrite = false
        assertEquals(WriteOutcome.Overridden("0", "1"), repo.apply(boost, "0"))
        assertEquals(WriteOutcome.Applied("0"), repo.apply(global, "0"))
        assertEquals("1", byId.getValue("mtk.ppm.PPM_POLICY_THERMAL").reader?.read(io))

        val denied = MediaTek.ppmSpecs(kernel.io(HostShell(root = false)))
        assertTrue(denied.isNotEmpty())
        assertTrue(denied.all { it.readOnly && it.writer == null })
        kernel.file(status, "[4] PPM_POLICY_THERMAL: enabled\n[4] PPM_POLICY_SYS_BOOST: enabled")
        assertTrue(MediaTek.ppmSpecs(io).filter { it.path == status }.all { it.readOnly })
        assertNull(MediaTek.ppmSpecs(io).firstOrNull { it.path == dump })
    }
}
