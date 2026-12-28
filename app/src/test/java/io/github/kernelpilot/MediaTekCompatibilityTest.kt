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
        assertEquals("850 MHz", cap.valueLabels["1"])
        // Equal row counts alone cannot identify the target of GED's ceiling.
        kernel.file(MediaTek.OPP, kernel.read(MediaTek.OPP) + "\n[2] freq: 350000, volt: 65000")
        assertEquals("850 MHz", MediaTek.specs(io).single { it.id == "mtk.ged.cap" }.valueLabels["1"])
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

    @Test fun gedKpiToggleSwitchesTimerBasedAndForceLoadingBaseAcrossGenerations() = runTest {
        val kpi = "/sys/module/ged/parameters/is_GED_KPI_enabled"
        val timer = "/sys/module/ged/parameters/g_gpu_timer_based_emu"
        val forceLb = "/sys/kernel/ged/hal/force_loading_base"

        // 6.1 / 6.6 (Rothko MT6989 / Goya): force_loading_base uses 1/0.
        kernel.file(kpi, "1").file(timer, "0").file(forceLb, "force_loading_base is disabled")
        var honorTimer = true
        val shell = HostShell { script ->
            when {
                script.startsWith("printf ") && script.endsWith("$forceLb'") -> {
                    val state = if ("'0'" in script) "force_loading_base is disabled" else "force_loading_base is enabled"
                    "printf '%s\\n' '$state' > ${q("${kernel.root}$forceLb")}"
                }
                script.startsWith("printf ") && script.endsWith("$timer'") && !honorTimer -> "true"
                else -> script
            }
        }
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        val spec = MediaTek.specs(io).single { it.id == "mtk.ged.kpi" }
        assertEquals("1", repo.load(listOf(spec)).single().value)
        assertEquals(WriteOutcome.Applied("0"), repo.apply(spec, "0"))
        assertEquals("0", kernel.read(kpi))
        assertEquals("1", kernel.read(timer))
        assertEquals("force_loading_base is enabled", kernel.read(forceLb))
        assertEquals("0", repo.load(listOf(spec)).single().value)

        // Re-enabling restores is_GED_KPI_enabled, force_loading_base, and g_gpu_timer_based_emu.
        assertEquals(WriteOutcome.Applied("1"), repo.apply(spec, "1"))
        assertEquals("1", kernel.read(kpi))
        assertEquals("0", kernel.read(timer))
        assertEquals("force_loading_base is disabled", kernel.read(forceLb))
        assertEquals("1", repo.load(listOf(spec)).single().value)

        // Stale partial state (KPI=0 while timer policy still active) reports active until all nodes switch.
        kernel.file(kpi, "0").file(timer, "0").file(forceLb, "force_loading_base is disabled")
        assertEquals("1", repo.load(listOf(spec)).single().value)
        honorTimer = false
        assertEquals(WriteOutcome.Overridden("0", "1"), repo.apply(spec, "0"))

        // 6.12 (Warhol): force_loading_base requires 256 (bit 8) instead of 1, and MFRC active state is untouched.
        honorTimer = true
        kernel.file(kpi, "1").file(timer, "0").file(forceLb, "force_loading_base & MFRC dvfs policy is disabled")
        val warholShell = HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$forceLb'")) {
                val state = when {
                    "'256'" in script -> "force_loading_base is enabled"
                    "'0'" in script -> "force_loading_base & MFRC dvfs policy is disabled"
                    else -> ""
                }
                "printf '%s\\n' '$state' > ${q("${kernel.root}$forceLb")}"
            } else script
        }
        val warholIo = kernel.io(warholShell)
        val warholRepo = TunableRepository(warholIo)
        val warholSpec = MediaTek.specs(warholIo).single { it.id == "mtk.ged.kpi" }
        assertEquals(WriteOutcome.Applied("0"), warholRepo.apply(warholSpec, "0"))
        assertTrue(warholShell.log.any { "'256' > " in it && it.endsWith("$forceLb'") })
        assertEquals("force_loading_base is enabled", kernel.read(forceLb))
        assertEquals(WriteOutcome.Applied("1"), warholRepo.apply(warholSpec, "1"))
        assertEquals("force_loading_base & MFRC dvfs policy is disabled", kernel.read(forceLb))

        // Active MFRC mode must not be overwritten.
        kernel.file(kpi, "1").file(timer, "0").file(forceLb, "MFRC dvfs policy is enabled , MFRC dvfs margin 20")
        val mfrcSpec = MediaTek.specs(warholIo).single { it.id == "mtk.ged.kpi" }
        assertEquals(WriteOutcome.Applied("0"), warholRepo.apply(mfrcSpec, "0"))
        assertEquals("MFRC dvfs policy is enabled , MFRC dvfs margin 20", kernel.read(forceLb))
        assertEquals("1", kernel.read(timer))
        assertEquals("0", kernel.read(kpi))

        // Legacy 4.14 without ENABLE_TIMER_BACKUP boots with KPI=1 and timer_based_emu=1.
        File(kernel.root, forceLb.removePrefix("/")).delete()
        kernel.file(kpi, "1").file(timer, "1")
        val legacySpec = MediaTek.specs(kernel.io()).single { it.id == "mtk.ged.kpi" }
        assertEquals("1", TunableRepository(kernel.io()).load(listOf(legacySpec)).single().value)
    }

    @Test fun fixedGpuFrequencyHandlesActiveCapsDualIndexFallbackAndLegacyV2Strings() = runTest {
        val fixed = "/proc/gpufreqv2/fix_target_opp_index"
        val disabledDual = "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled"
        kernel.file(MediaTek.OPP, """
            [00] freq: 1352000, volt:  90000, vsram:  75000
            [01] freq: 1352000, volt:  90000, vsram:  75000
            [02] freq:  520000, volt:  60000, vsram:  75000
            [03] freq:  260000, volt:  50000, vsram:  75000
        """.trimIndent())
            .file(MediaTek.STACK_OPP, """
                [00] freq: 1300000, volt:  85000, vsram:  75000
                [01] freq:  988000, volt:  75000, vsram:  75000
                [02] freq:  260000, volt:  50000, vsram:  75000
                [03] freq:  260000, volt:  50000, vsram:  75000
            """.trimIndent())
            .file(count, "4")
            .file(ceiling, "1") // Active vendor/user ceiling must not block DVFS_FIX_OPP.
            .file("/sys/module/ged/parameters/gpu_cust_upbound_freq", "988000")
            .file(fixed, disabledDual)

        // Simulate a dual-buck driver that requires "<gpu> <stack>" (and "-1 -1" to release).
        val dualOnlyShell = HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$fixed'")) {
                when {
                    "'1 1' > " in script -> "printf '%s\\n' '[GPUFREQ-DEBUG] fix GPU/STACK OPP index: 1/1' > ${q("${kernel.root}$fixed")}"
                    "'-1 -1' > " in script -> "printf '%s\\n' '$disabledDual' > ${q("${kernel.root}$fixed")}"
                    else -> "exit 22"
                }
            } else script
        }
        val io = kernel.io(dualOnlyShell)
        val repo = TunableRepository(io)
        val lock = MediaTek.specs(io).single { it.id == "mtk.gpu.fixed" }
        assertEquals("1300 MHz", lock.valueLabels["0"])
        assertEquals("988 MHz", lock.valueLabels["1"])
        assertEquals("260 MHz (GPU 520 MHz)", lock.valueLabels["2"])
        assertEquals("260 MHz (GPU 260 MHz)", lock.valueLabels["3"])

        assertEquals(WriteOutcome.Applied("1"), repo.apply(lock, "1"))
        assertTrue(dualOnlyShell.log.any { "'1 1' > " in it && it.endsWith("$fixed'") })
        assertEquals(WriteOutcome.Applied("-1"), repo.apply(lock, "-1"))
        assertTrue(dualOnlyShell.log.any { "'-1 -1' > " in it && it.endsWith("$fixed'") })

        // Shorter GPU table than STACK table clamps GPU OPP index directly to avoid EINVAL.
        kernel.file(MediaTek.OPP, "[00] freq: 1352000, volt: 90000\n[01] freq: 780000, volt: 70000")
            .file(fixed, disabledDual)
        val clampShell = HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$fixed'") && "'1 3' > " in script) {
                "printf '%s\\n' '[GPUFREQ-DEBUG] fix GPU/STACK OPP index: 1/3' > ${q("${kernel.root}$fixed")}"
            } else script
        }
        val clampIo = kernel.io(clampShell)
        val clampLock = MediaTek.specs(clampIo).single { it.id == "mtk.gpu.fixed" }
        assertEquals(WriteOutcome.Applied("3"), TunableRepository(clampIo).apply(clampLock, "3"))
        assertTrue(clampShell.log.any { "'1 3' > " in it && it.endsWith("$fixed'") })

        // 5.15 (corot) uses "[GPUFREQ-DEBUG] fix OPP index is disabled".
        File(kernel.root, MediaTek.STACK_OPP.removePrefix("/")).delete()
        kernel.file(fixed, "[GPUFREQ-DEBUG] fix OPP index is disabled")
        val corotShell = HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$fixed'")) {
                val out = if ("'-1'" in script) "[GPUFREQ-DEBUG] fix OPP index is disabled" else "[GPUFREQ-DEBUG] fix OPP index: 1"
                "printf '%s\\n' '$out' > ${q("${kernel.root}$fixed")}"
            } else script
        }
        val corotIo = kernel.io(corotShell)
        val corotLock = MediaTek.specs(corotIo).single { it.id == "mtk.gpu.fixed" }
        assertEquals(WriteOutcome.Applied("1"), TunableRepository(corotIo).apply(corotLock, "1"))
        assertEquals(WriteOutcome.Applied("-1"), TunableRepository(corotIo).apply(corotLock, "-1"))
    }

    @Test fun legacyGedUsesIndependentBottomFloorWhenGedBridgeIsAvailable() = runTest {
        val opps = listOf("950000", "850000", "299000")
        val helper = File(kernel.root, "libkernelpilot_ged.so").apply { writeText("") }
        kernel.file(floor, "2", writable = false)
            .file(ceiling, "0")
            .file(count, "3")
            .file("/sys/module/ged/parameters/gpu_cust_boost_freq", "299000")
            .file("/sys/module/ged/parameters/gpu_cust_upbound_freq", "950000")
            .file(MediaTek.GED_BRIDGE, "")
            .file(MediaTek.BOTTOM_KHZ, "299000")
            .file(MediaTek.LEGACY_OPP, """
                [0] freq = 950000, volt = 81875, vsram = 91875, gpufreq_power = 1435
                [1] freq = 850000, volt = 70000, vsram = 85000, gpufreq_power = 1005
                [2] freq = 299000, volt = 61250, vsram = 85000, gpufreq_power = 242
            """.trimIndent())

        val gedCalls = mutableListOf<Int>()
        val helperPrefix = "${q(helper.absolutePath)} boost-gpu-freq "
        val capKhzPath = "/sys/module/ged/parameters/gpu_cust_upbound_freq"
        val shell = HostShell { script ->
            if (script.startsWith(helperPrefix)) {
                val level = script.removePrefix(helperPrefix).trim().toInt()
                gedCalls += level
                val khz = opps[(opps.size - 1) - level]
                return@HostShell "printf '%s\\n' ${q(khz)} > ${q("${kernel.root}${MediaTek.BOTTOM_KHZ}")}"
            }
            if (script.startsWith("printf ") && script.endsWith("$ceiling'")) {
                val idx = opps.indices.firstOrNull { "'$it' > " in script }
                if (idx != null) {
                    return@HostShell "$script && printf '%s\\n' ${q(opps[idx])} > ${q("${kernel.root}$capKhzPath")}"
                }
            }
            script
        }
        val io = kernel.io(shell, gedExecutable = helper)
        val repo = TunableRepository(io)
        val specs = MediaTek.specs(io).associateBy { it.id }
        val floorSpec = specs.getValue("mtk.ged.floor")
        val capSpec = specs.getValue("mtk.ged.cap")

        assertEquals("2", repo.load(listOf(floorSpec)).single().value)
        assertEquals(WriteOutcome.Applied("1"), repo.apply(floorSpec, "1"))
        assertEquals(listOf(1), gedCalls)
        assertEquals("850000", kernel.read(MediaTek.BOTTOM_KHZ))

        // Transient PowerHAL boost/reset on custom_boost_gpu_freq neither resets the floor nor blocks cap.
        assertTrue(File(kernel.root, floor.removePrefix("/")).setWritable(true))
        kernel.file(floor, "0", writable = false)
            .file("/sys/module/ged/parameters/gpu_cust_boost_freq", "950000")
        assertEquals("1", repo.load(listOf(floorSpec)).single().value)
        assertEquals(WriteOutcome.Applied("1"), repo.apply(capSpec, "1"))
        assertTrue(repo.apply(capSpec, "2") is WriteOutcome.Failed)

        assertTrue(File(kernel.root, floor.removePrefix("/")).setWritable(true))
        kernel.file(floor, "2", writable = false)
            .file("/sys/module/ged/parameters/gpu_cust_boost_freq", "299000")
        assertEquals("1", repo.load(listOf(floorSpec)).single().value)
        assertEquals(WriteOutcome.Applied("2"), repo.apply(floorSpec, "2"))
        assertEquals(listOf(1, 0), gedCalls)
        assertFalse(shell.log.any { "chmod" in it })
    }
}
