package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.Misc
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Validation
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Kernel layouts modelled on real devices; paths and formats follow the drivers cited in docs/KERNEL_COMPATIBILITY.md. */
class KernelBackendTest {
    private val k = FakeKernel()
    @After fun tearDown() { k.cleanup() }

    private fun policy(n: Int, cpus: String, freqs: List<Long>, gov: String = "schedutil") {
        val d = "/sys/devices/system/cpu/cpufreq/policy$n"
        k.file("$d/related_cpus", cpus).file("$d/affected_cpus", cpus)
            .file("$d/cpuinfo_max_freq", "${freqs.max()}").file("$d/cpuinfo_min_freq", "${freqs.min()}")
            .file("$d/scaling_max_freq", "${freqs.max()}").file("$d/scaling_min_freq", "${freqs.min()}")
            .file("$d/scaling_available_frequencies", freqs.joinToString(" ") + " ")
            .file("$d/scaling_governor", gov).file("$d/scaling_available_governors", "schedutil performance powersave")
            .file("$d/$gov/rate_limit_us", "500").file("$d/$gov/hispeed_freq", "${freqs[1]}")
    }

    /** Snapdragon 8 Gen 2 (SM8550, 5.15 GKI): 3+4+1 CPUs in policy0/3/7. */
    private fun sm8550() {
        k.file("/sys/devices/system/cpu/possible", "0-7")
        policy(0, "0 1 2", listOf(307200, 672000, 2016000))
        policy(3, "3 4 5 6", listOf(499200, 1785600, 2803200))
        policy(7, "7", listOf(595200, 1363200, 3187200))
    }

    @Test fun modernPolicyTopology() = runTest {
        sm8550()
        val t = Cpu.topology(k.io())
        assertEquals(listOf("Little", "Big", "Prime"), t.clusters.map { it.name })
        assertEquals(listOf(listOf(0, 1, 2), listOf(3, 4, 5, 6), listOf(7)), t.clusters.map { it.cpus })
        assertEquals("policy3", t.clusterOf(5)!!.key)
        assertEquals(3187200L, t.clusters.last().maxKhz)
    }

    @Test fun exynos2400KeepsBothMiddlePoliciesAndTheTenthCore() = runTest {
        k.file("${Cpu.BASE}/possible", "0-9")
        policy(0, "0 1 2 3", listOf(400000, 1959000))
        policy(4, "4 5 6", listOf(672000, 2592000))
        policy(7, "7 8", listOf(672000, 2900000))
        policy(9, "9", listOf(672000, 3210000))

        val topology = Cpu.topology(k.io())
        assertEquals((0..9).toList(), topology.possible)
        assertEquals(listOf(0, 0, 0, 0, 4, 4, 4, 7, 7, 9).map { "policy$it" },
            topology.possible.map { topology.clusterOf(it)?.key })
        assertEquals(listOf("Little", "Mid", "Big", "Prime"), topology.clusters.map { it.name })
        assertEquals(listOf(0, 4, 7, 9).map { "cpu.policy$it.max" },
            topology.clusters.flatMap(Cpu::freqSpecs).filter { it.isMax }.map { it.id })
    }

    @Test fun hotplugWritesLockedCpuAndRestoresReadOnlyMode() = runTest {
        val path = Cpu.onlinePath(7)
        k.file(path, "0", writable = false)
        val file = k.root.resolve(path.removePrefix("/")).toPath()
        val mode = java.nio.file.attribute.PosixFilePermissions.fromString("r--r--r--")
        java.nio.file.Files.setPosixFilePermissions(file, mode)
        val io = k.io(HostShell { script ->
            if ("opened=0" !in script) script else {
                val denied = script.replaceFirst("} 3>\"\$node\"", "} 3>\"\$node/first-open\"")
                "stat() { command stat -c '%a:0' \"\$3\"; }\n$denied"
            }
        })
        val spec = Cpu.hotplugSpecs(io, CpuTopology(listOf(7), emptyList())).single()
        val repo = TunableRepository(io)
        assertEquals(Availability.WRITABLE, repo.load(listOf(spec)).single().availability)
        for (value in listOf("1", "0")) {
            assertEquals(WriteOutcome.Applied(value), repo.apply(spec, value))
            assertEquals(value, k.read(path))
            assertEquals(mode, java.nio.file.Files.getPosixFilePermissions(file))
        }
    }

    @Test fun onlineMaskTracksCpusWithoutHotplugNodesAndExternalChanges() = runTest {
        val cpus = listOf(0, 2, 5, 6)
        k.file("${Cpu.BASE}/online", "0,5-6")
        val io = k.io()
        assertEquals(mapOf(0 to true, 2 to false, 5 to true, 6 to true), Cpu.onlineStates(io, cpus))
        k.file("${Cpu.BASE}/online", "0,2,6")
        assertEquals(mapOf(0 to true, 2 to true, 5 to false, 6 to true), Cpu.onlineStates(io, cpus))
    }

    @Test fun onlineStateFallsBackToPerCpuNodesAndProcStat() = runTest {
        k.file(Cpu.onlinePath(4), "0").file(Cpu.onlinePath(7), "1")
        val io = k.io()
        val cpus = listOf(0, 4, 6, 7)
        assertEquals(mapOf(4 to false, 7 to true), Cpu.onlineStates(io, cpus))

        k.file("/proc/stat", "cpu 100 0 0 390\ncpu0 60 0 0 240\ncpu7 40 0 0 150\n")
        assertEquals(mapOf(0 to true, 4 to false, 6 to false, 7 to true), Cpu.onlineStates(io, cpus))
    }

    /** Legacy 3.10 (msm8996-era): per-CPU cpufreq dirs, offline CPUs have none. */
    @Test fun legacyPerCpuTopologyWithOfflineCores() = runTest {
        k.file("/sys/devices/system/cpu/possible", "0-3")
        for (c in 0..3) k.file("/sys/devices/system/cpu/cpu$c/topology/core_siblings_list", if (c < 2) "0-1" else "2-3")
        for (c in listOf(0, 2)) {
            val d = "/sys/devices/system/cpu/cpu$c/cpufreq"
            k.file("$d/related_cpus", if (c == 0) "0 1" else "2 3").file("$d/cpuinfo_max_freq", if (c == 0) "1593600" else "2150400")
                .file("$d/cpuinfo_min_freq", "307200").file("$d/scaling_cur_freq", "307200")
                .file("$d/stats/time_in_state", "307200 10\n1593600 20\n" + if (c == 2) "2150400 5\n" else "")
        }
        // cpu1 and cpu3 hotplugged off: their cpufreq dirs are absent.
        val t = Cpu.topology(k.io())
        assertEquals(2, t.clusters.size)
        assertEquals("cpu0", t.clusters[0].key)
        assertEquals("/sys/devices/system/cpu/cpu2/cpufreq", t.clusters[1].dir)
        assertEquals(listOf(2, 3), t.clusters[1].cpus)
        assertEquals(listOf(307200L, 1593600L, 2150400L), t.clusters[1].frequencies) // from time_in_state when no available list
    }

    @Test fun governorTunablesPerPolicy() = runTest {
        sm8550()
        val io = k.io()
        val c = Cpu.topology(io).clusters.first()
        k.file("${c.dir}/schedutil/rtg_boost_freq", "1000000")
        val specs = Cpu.governorSpecs(io, c).associateBy { it.id.substringAfterLast('.') }
        assertEquals(setOf("Rate limit us", "Hispeed freq", "RTG boost freq"), specs.values.map { it.label }.toSet())
        assertEquals("cpu.policy0.gov.schedutil.hispeed_freq", specs.getValue("hispeed_freq").id)
        assertEquals("${c.dir}/schedutil/hispeed_freq", specs.getValue("hispeed_freq").path)
    }

    @Test fun activeVendorGovernorLoadsReadableTunables() = runTest {
        sm8550()
        val io = k.io(HostShell(), direct = false)
        val cluster = Cpu.topology(io).clusters.first()
        val governorDir = "/sys/devices/system/cpu/cpufreq/vendor_sched"
        k.file("${cluster.dir}/scaling_governor", "vendor_sched")
            .file("$governorDir/vendor_delay", "7000")
            .file("$governorDir/boostpulse", "1")
        val specs = Cpu.governorSpecs(io, cluster)
        val setting = TunableRepository(io).load(specs).single()
        assertEquals("$governorDir/vendor_delay", setting.spec.path)
        assertFalse(setting.spec.deferred)
        assertEquals("7000", setting.value)
    }

    @Test fun minMaxOrderingAvoidsInvalidIntermediateState() = runTest {
        sm8550()
        val shell = HostShell()
        val io = k.io(shell)
        val repo = TunableRepository(io)
        val c = Cpu.topology(io).clusters[1]
        val (max, min) = Cpu.freqSpecs(c)
        // Current range 499200..2803200, lower max first would break: new min 1785600 > new max? No - choose a raise:
        k.file("${c.dir}/scaling_max_freq", "499200").file("${c.dir}/scaling_min_freq", "499200")
        shell.log.clear()
        repo.applyAll(listOf(min to "1785600", max to "2803200"))
        val writes = shell.log.filter { it.startsWith("printf") }
        assertTrue(writes[0].contains("scaling_max_freq")) // raise max before min
        assertEquals("1785600", k.read("${c.dir}/scaling_min_freq"))
        assertEquals("2803200", k.read("${c.dir}/scaling_max_freq"))
    }

    @Test fun validationUsesKernelSupportedValues() = runTest {
        sm8550()
        val io = k.io()
        val repo = TunableRepository(io)
        val t = repo.load(Cpu.freqSpecs(Cpu.topology(io).clusters[0])).first()
        assertEquals(Validation.Ok, repo.validate(t, "672000"))
        assertTrue(repo.validate(t, "700000") is Validation.Invalid)
        assertTrue(repo.validate(t, "1; reboot") is Validation.Invalid)
        assertTrue(repo.validate(t, "") is Validation.Invalid)
    }

    @Test fun writeReadbackDetectsOverride() = runTest {
        sm8550()
        // A "thermal service" clamps every write of 2016000 to 1459200.
        val shell = HostShell { s -> s.replace("'2016000'", "'1459200'") }
        val io = k.io(shell)
        val repo = TunableRepository(io)
        k.file("/sys/devices/system/cpu/cpufreq/policy0/scaling_available_frequencies", "307200 672000 1459200 2016000")
        val c = Cpu.topology(io).clusters[0]
        val out = repo.apply(Cpu.freqSpecs(c)[0], "2016000")
        assertTrue(out is WriteOutcome.Overridden)
        assertEquals("1459200", (out as WriteOutcome.Overridden).effective)
    }

    @Test fun missingNodeAndRootDenied() = runTest {
        sm8550()
        val repo = TunableRepository(k.io())
        val c = Cpu.topology(k.io()).clusters[0]
        val ghost = Cpu.freqSpecs(c)[0].copy(path = "/sys/nope/scaling_max_freq")
        assertTrue(repo.apply(ghost, "672000") is WriteOutcome.Failed)

        val noRoot = HostShell(root = false)
        val repo2 = TunableRepository(k.io(noRoot))
        val t = repo2.load(Cpu.freqSpecs(c)).first()
        assertEquals(Availability.NEEDS_ROOT, t.availability)
        assertEquals(WriteOutcome.NoRoot, repo2.apply(t.spec, "672000"))
    }

    @Test fun readOnlyNodeIsNotOfferedForWriting() = runTest {
        k.file("/sys/module/pstore/parameters/compress", "deflate", writable = false)
        val io = k.io()
        val specs = Misc.specs(io, kernelAtLeast518 = true)
        val t = TunableRepository(io).load(specs).single()
        assertEquals("deflate", t.value)
        // Root in this test is the host user: a 0444 node reads back as not writable.
        assertEquals(Availability.READ_ONLY, t.availability)
    }

    @Test fun rootBatchReadReturnsNullForMissing() = runTest {
        k.file("/proc/sys/vm/swappiness", "60")
        val r = k.io(direct = false).readMany(listOf("/proc/sys/vm/swappiness", "/proc/sys/vm/missing"))
        assertEquals("60", r["/proc/sys/vm/swappiness"]); assertNull(r["/proc/sys/vm/missing"])
    }

    @Test fun gpuAdreno() = runTest {
        val d = "/sys/class/kgsl/kgsl-3d0"
        k.file("$d/gpuclk", "220000000").file("$d/max_gpuclk", "680000000").file("$d/gpu_busy_percentage", "12 %")
            .file("$d/gpu_available_frequencies", "680000000 545000000 220000000 124800000")
            .file("$d/devfreq/governor", "msm-adreno-tz").file("$d/devfreq/available_governors", "msm-adreno-tz performance powersave")
            .file("$d/devfreq/max_freq", "680000000").file("$d/devfreq/min_freq", "124800000").file("$d/idle_timer", "80")
        val io = k.io()
        val n = Gpu.discover(io)!!
        assertEquals(GpuAdapter.KGSL, n.adapter)
        assertEquals(12f, Gpu.parseBusy(n, io.read(n.busy!!))!!, 0.01f)
        assertEquals(220_000L, Gpu.parseFreqKhz(io.read(n.curFreq!!), null))
        val ids = Gpu.specs(io, n).map { it.id }
        assertTrue(ids.containsAll(listOf("gpu.max", "gpu.min", "gpu.gov", "gpu.kgsl.idle_timer")))
    }

    @Test fun gpuPixelMali() = runTest {
        val d = "/sys/class/misc/mali0/device"
        k.file("$d/cur_freq", "151000").file("$d/scaling_max_freq", "848000").file("$d/scaling_min_freq", "151000")
            .file("$d/available_frequencies", "151000 302000 848000").file("$d/utilization", "7")
            .file("$d/governor", "quickstep").file("$d/available_governors", "basic quickstep")
        val n = Gpu.discover(k.io())!!
        assertEquals(GpuAdapter.PIXEL_MALI, n.adapter)
        assertEquals(151_000L, Gpu.parseFreqKhz("151000", null))
        assertEquals(listOf(151_000L, 302_000L, 848_000L), Gpu.availableKhz("151000 302000 848000"))
    }

    @Test fun gpuExynosAndMediatek() = runTest {
        k.file("/sys/kernel/gpu/gpu_clock", "260").file("/sys/kernel/gpu/gpu_busy", "35%")
        assertEquals(GpuAdapter.EXYNOS, Gpu.discover(k.io())!!.adapter)
        k.cleanup()
        val m = FakeKernel()
        m.file("/sys/class/devfreq/13000000.mali/cur_freq", "390000000").file("/sys/kernel/ged/hal/gpu_utilization", "41 59 0")
            .file("/proc/gpufreqv2/gpufreq_status", "[GPU   OPP] Index: 12, Freq: 650000, Volt: 62500")
        val n = Gpu.discover(m.io())!!
        assertEquals(GpuAdapter.MEDIATEK_GED, n.adapter)
        assertEquals(41f, Gpu.parseBusy(n, "41 59 0")!!, 0.01f)
        // devfreq can stay pinned on MediaTek; gpufreqv2 status wins.
        assertEquals(650_000L, Gpu.parseFreqKhz("390000000", "[GPU   OPP] Index: 12, Freq: 650000, Volt: 62500"))
        m.cleanup()
    }

    @Test fun standaloneGedUsesOnlyRealReadings() = runTest {
        val freq = "/sys/kernel/ged/hal/current_freqency"
        val load = "/sys/kernel/ged/hal/gpu_utilization"
        k.file(freq, "5 390000").file(load, "0 0 100")
        val io = k.io(HostShell(root = false))
        val gpu = Gpu.discover(io)!!
        assertEquals(GpuAdapter.MEDIATEK_GED, gpu.adapter)
        assertEquals(390_000L, Gpu.freqToSample(freq, io.read(freq)))
        assertEquals(0f, Gpu.parseBusy(gpu, load, io.read(load))!!, 0f)
        assertNull(Gpu.freqToSample(freq, "5 0"))
        assertNull(Gpu.freqToSample("/proc/gpufreqv2/gpufreq_status", "[STACK OPP] Index: 3, Freq: 567000"))
        assertNull(Gpu.parseBusy(gpu, load, "Operation not permitted: code 1"))
        assertEquals(690_000L, Gpu.freqToSample("/proc/gpufreq/gpufreq_var_dump", "g_cur_opp_freq = 690000"))
    }

    @Test fun ddrRangeStartsAtZero() {
        assertEquals(0f, Bus.usage(547_000, 547_000, 4_224_000))
        assertEquals(50f, Bus.usage(2_385_500, 547_000, 4_224_000))
        assertEquals(100f, Bus.usage(4_224_000, 547_000, 4_224_000))
        assertNull(Bus.usage(547_000, 547_000, 547_000))
    }

    @Test fun mediaTekFloorUsesTheV2IndexAndRejectsCrossingTheCeiling() = runTest {
        val hal = "/sys/kernel/ged/hal"
        val table = "/proc/gpufreqv2/gpu_working_opp_table"
        k.file(table, "[0] freq: 950000, volt: 75000\n[1] freq: 650000, volt: 70000\n[2] freq: 350000, volt: 65000")
            .file("$hal/total_gpu_freq_level_count", "3")
            .file("$hal/custom_upbound_gpu_freq", "1")
            .file("$hal/custom_boost_gpu_freq", "2")
        val io = k.io()
        val floor = MediaTek.specs(io).single { it.id == "mtk.ged.floor" }
        assertEquals("650 MHz", floor.valueLabels["1"])
        assertTrue(TunableRepository(io).apply(floor, "0") is WriteOutcome.Failed)
        assertTrue(TunableRepository(io).apply(floor, "1") is WriteOutcome.Applied)
        assertEquals("1", k.read("$hal/custom_boost_gpu_freq"))
        k.file("$hal/total_gpu_freq_level_count", "2")
        assertFalse(MediaTek.specs(io).any { it.id == "mtk.ged.floor" })
    }

    @Test fun mediaTekGedLimitsRespectDualDomainFixedOppState() = runTest {
        val hal = "/sys/kernel/ged/hal"
        val fixed = "/proc/gpufreqv2/fix_target_opp_index"
        k.file("/proc/gpufreqv2/gpu_working_opp_table", "[0] freq: 950000, volt: 75000\n[1] freq: 650000, volt: 70000\n[2] freq: 350000, volt: 65000")
            .file("/proc/gpufreqv2/stack_working_opp_table", "[0] freq: 950000, volt: 75000\n[1] freq: 650000, volt: 70000\n[2] freq: 350000, volt: 65000")
            .file("$hal/total_gpu_freq_level_count", "3")
            .file("$hal/custom_upbound_gpu_freq", "0")
            .file("$hal/custom_boost_gpu_freq", "2")
            .file(fixed, "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled")
        val io = k.io()
        val repo = TunableRepository(io)
        val specs = MediaTek.specs(io).associateBy { it.id }
        assertEquals(listOf("-1", "0", "1", "2"), specs.getValue("mtk.gpu.fixed").staticChoices)
        val floor = specs.getValue("mtk.ged.floor")
        val ceiling = specs.getValue("mtk.ged.cap")
        assertEquals(WriteOutcome.Applied("1"), repo.apply(floor, "1"))
        assertEquals(WriteOutcome.Applied("1"), repo.apply(ceiling, "1"))

        k.file(fixed, "[GPUFREQ-DEBUG] fix GPU/STACK OPP index: 1/3")
        val locked = WriteOutcome.Failed("Release the fixed GPU frequency first")
        assertEquals(locked, repo.apply(floor, "2"))
        assertEquals(locked, repo.apply(ceiling, "0"))

        k.file(fixed, "Unrecognized driver response")
        val unknown = WriteOutcome.Failed("Could not verify whether the GPU frequency is fixed")
        assertEquals(unknown, repo.apply(floor, "2"))
        assertEquals(unknown, repo.apply(ceiling, "0"))
        assertEquals("1", k.read(floor.path))
        assertEquals("1", k.read(ceiling.path))
    }

    @Test fun mediaTekGedLimitsReadTheIndexBeforeGoyaCommandHistory() = runTest {
        val hal = "/sys/kernel/ged/hal"
        val floorPath = "$hal/custom_boost_gpu_freq"
        val capPath = "$hal/custom_upbound_gpu_freq"
        val history = "requested: 2, applied: 2"
        k.file("/proc/gpufreqv2/gpu_working_opp_table", "[00] freq: 950000, volt: 75000\n[01] freq: 700000, volt: 70000\n[02] freq: 400000, volt: 65000")
            .file("/proc/gpufreqv2/stack_working_opp_table", "[00] freq: 900000, volt: 75000\n[01] freq: 650000, volt: 70000\n[02] freq: 350000, volt: 65000")
            .file("/proc/gpufreqv2/fix_target_opp_index", "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled")
            .file("$hal/total_gpu_freq_level_count", "3")
            .file(floorPath, "2\n$history")
            .file(capPath, "0\n$history")
        val io = k.io(HostShell { script ->
            if (script.startsWith("printf ") && (script.endsWith("$floorPath'") || script.endsWith("$capPath'"))) {
                script.replace("printf '%s\\n' ", "printf '%s\\n%s\\n' ")
                    .replace(" > ", " '$history' > ")
            } else script
        })
        val specs = MediaTek.specs(io).associateBy { it.id }
        val floor = specs.getValue("mtk.ged.floor")
        val cap = specs.getValue("mtk.ged.cap")
        val repo = TunableRepository(io)
        assertEquals("650 MHz", floor.valueLabels["1"])
        assertEquals("650 MHz", cap.valueLabels["1"])
        assertEquals("2", floor.reader?.read(io))
        assertEquals("0", cap.reader?.read(io))
        assertEquals(WriteOutcome.Applied("1"), repo.apply(floor, "1"))
        assertEquals("1\n$history", k.read(floorPath))
        assertEquals(WriteOutcome.Failed("Maximum GPU frequency must be at or above the minimum"), repo.apply(cap, "2"))
        assertEquals(WriteOutcome.Applied("1"), repo.apply(cap, "1"))
        assertEquals("1\n$history", k.read(capPath))
    }

    @Test fun dualDomainFixedGpuUsesTheDriverDefaultStackTarget() = runTest {
        val fixed = "/proc/gpufreqv2/fix_target_opp_index"
        val disabled = "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled"
        k.file("/proc/gpufreqv2/gpu_working_opp_table", "[0] freq: 990000, volt: 75000\n[1] freq: 770000, volt: 73000")
            .file("/proc/gpufreqv2/stack_working_opp_table", "[0] freq: 900000, volt: 75000\n[1] freq: 720000, volt: 73000")
            .file(fixed, disabled)
        val shell = HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$fixed'")) {
                val result = if ("'-1'" in script) disabled else "[GPUFREQ-DEBUG] fix GPU/STACK OPP index: 1/1"
                "printf '%s\\n' '$result' > '${k.root}$fixed'"
            } else script
        }
        val io = k.io(shell)
        val lock = MediaTek.specs(io).single { it.id == "mtk.gpu.fixed" }
        assertEquals("720 MHz", lock.valueLabels["1"])
        assertEquals(WriteOutcome.Applied("1"), TunableRepository(io).apply(lock, "1"))
        assertTrue(shell.log.any { it.startsWith("printf ") && "'1' > " in it && it.endsWith("$fixed'") })
        assertEquals(WriteOutcome.Applied("-1"), TunableRepository(io).apply(lock, "-1"))
    }

    @Test fun cgroupControlsUseTheActualGroupAndDetectedInterface() = runTest {
        k.file("/dev/cpuset/audio-app/cpus", "0-3")
            .file("/dev/cpuset/foreground/window/cpus", "2-5")
            .file("/dev/cpuctl/top-app/cpu.uclamp.min", "0.00")
            .file("/dev/cpuctl/top-app/cpu.uclamp.max", "max")
        val masks = Cgroups.specs(k.io(), Cgroups.Category.CPUSETS)
        assertEquals(setOf("audio-app", "foreground/window"), masks.map { it.group }.toSet())
        assertEquals(listOf("top-app", "top-app"), Cgroups.specs(k.io(), Cgroups.Category.UCLAMP).map { it.group })
        assertTrue(Cgroups.specs(k.io(), Cgroups.Category.SCHEDTUNE).isEmpty())
    }

    @Test fun schedulerCpuSharesUsePopulatedCpuControllerGroups() = runTest {
        val top = "/dev/cpuctl/top-app/cpu.shares"
        val nested = "/dev/cpuctl/foreground/window/cpu.shares"
        k.file(top, "1024").file(nested, "512")
            .file("/dev/cpuctl/background/cpu.shares", "")
            .file("/dev/cpuctl/system-background/cpu.uclamp.min", "0.00")
            .file("/sys/fs/cgroup/foreground/cpu.weight", "100")
        val io = k.io()
        val repo = TunableRepository(io)
        val category = Cgroups.Category.CPU_SHARES
        val rows = io.batch { repo.load(Cgroups.schedulerSpecs(io).filter(category::owns)) }
        assertEquals(listOf("top-app", "foreground/window"), rows.map { it.spec.group })
        assertEquals(mapOf(top to "1024", nested to "512"), rows.associate { it.spec.path to it.value })
        assertEquals(rows.map { it.spec.id }, Cgroups.specs(io).filter(category::owns).map { it.id })
        assertTrue(repo.apply(rows.first().spec, "1") is WriteOutcome.Failed)
        assertEquals(WriteOutcome.Applied("768"), repo.apply(rows.first().spec, "768"))
        assertEquals("768", k.read(top))
        assertEquals("512", k.read(nested))
    }

    @Test fun segmentIndexedLegacyGedDoesNotRequireOptionalModuleParameters() = runTest {
        val hal = "/sys/kernel/ged/hal"
        k.file(MediaTek.LEGACY_OPP, """
            [0] freq = 900000, volt = 75000, vsram = 85000, gpufreq_power = 1000
            [1] freq = 720000, volt = 71000, vsram = 80000, gpufreq_power = 800
            [2] freq = 400000, volt = 62000, vsram = 75000, gpufreq_power = 500
        """.trimIndent()).file("$hal/total_gpu_freq_level_count", "3")
            .file("$hal/custom_upbound_gpu_freq", "0").file("$hal/custom_boost_gpu_freq", "2")
        val io = k.io()
        val floor = MediaTek.specs(io).single { it.id == "mtk.ged.floor" }
        assertEquals("720 MHz", floor.valueLabels["1"])
        assertEquals(WriteOutcome.Applied("1"), TunableRepository(io).apply(floor, "1"))
        assertEquals("0", k.read("$hal/custom_upbound_gpu_freq"))
    }

    @Test fun legacyGedCalibratesBothLevelDirectionsFromKernelFrequencies() = runTest {
        val hal = "/sys/kernel/ged/hal"
        val floor = "$hal/custom_boost_gpu_freq"
        val cap = "$hal/custom_upbound_gpu_freq"
        val floorKhz = "/sys/module/ged/parameters/gpu_cust_boost_freq"
        val capKhz = "/sys/module/ged/parameters/gpu_cust_upbound_freq"
        k.file(MediaTek.LEGACY_OPP, "[0] freq = 900000, volt = 75000\n[1] freq = 720000, volt = 73000\n[2] freq = 550000, volt = 70000\n[3] freq = 400000, volt = 65000")
            .file("/proc/gpufreq/gpufreq_var_dump", "g_cur_gpu_freq = 550000\ngpu_loading = 22")
            .file("$hal/total_gpu_freq_level_count", "4")
            .file(floorKhz, "400000").file(capKhz, "900000")
        val io = k.io()
        for (reversed in listOf(false, true)) {
            k.file(floor, if (reversed) "0" else "3")
                .file(cap, if (reversed) "3" else "0")
            val gpu = Gpu.discover(io)!!
            assertEquals(listOf(400_000L, 550_000L, 720_000L, 900_000L), gpu.hardwareFrequencies)
            assertEquals(550_000L, Gpu.freqToSample(gpu.frequencyPaths.first(), io.read(gpu.frequencyPaths.first())))
            assertEquals(22f, Gpu.parseBusy(gpu, io.read(gpu.busy!!))!!, 0f)
            val specs = Gpu.controlSpecs(io, gpu).associateBy { it.id }
            val level = if (reversed) "2" else "1"
            assertEquals("720 MHz", specs.getValue("mtk.ged.floor").valueLabels[level])
            assertEquals("720 MHz", specs.getValue("mtk.ged.cap").valueLabels[level])
            assertEquals(WriteOutcome.Applied(level), TunableRepository(io).apply(specs.getValue("mtk.ged.floor"), level))
            assertEquals(level, k.read(floor))
        }
        k.file(floorKhz, "999999")
        assertFalse(MediaTek.specs(io).any { it.id == "mtk.ged.floor" || it.id == "mtk.ged.cap" })
    }

    @Test fun legacyFixedGpuAndMaliPowerPolicyUseTheirOwnReadbacks() = runTest {
        val fixed = "/proc/gpufreq/gpufreq_opp_freq"
        val policy = "/sys/class/misc/mali0/device/power_policy"
        k.file(MediaTek.LEGACY_OPP, "[0] freq = 687000, volt = 75000\n[1] freq = 470000, volt = 65000")
            .file(fixed, "Keeping OPP frequency is disabled")
            .file(policy, "[coarse_demand] always_on")
        val io = k.io(HostShell { script ->
            when {
                script.startsWith("printf ") && script.endsWith("$fixed'") ->
                    if ("'0'" in script) "printf '%s\\n' 'Keeping OPP frequency is disabled' > '${k.root}$fixed'; exit 1"
                    else "printf '%s\\n' 'Keeping OPP frequency is enabled' '[1] freq = 470000, volt = 65000' > '${k.root}$fixed'"
                script.startsWith("printf ") && script.endsWith("$policy'") -> {
                    val state = if ("'always_on'" in script) "coarse_demand [always_on]" else "[coarse_demand] always_on"
                    "printf '%s\\n' '$state' > '${k.root}$policy'"
                }
                else -> script
            }
        })
        val specs = MediaTek.specs(io).associateBy { it.id }
        val lock = specs.getValue("mtk.gpu.fixed")
        val power = specs.getValue("mtk.gpu.power_policy")
        val repo = TunableRepository(io)
        assertEquals(listOf("-1", "687000", "470000"), lock.staticChoices)
        assertEquals(WriteOutcome.Applied("470000"), repo.apply(lock, "470000"))
        assertEquals("[coarse_demand] always_on", k.read(policy))
        assertEquals(WriteOutcome.Applied("-1"), repo.apply(lock, "-1"))
        assertEquals("GPU power", power.group)
        assertEquals("always_on", power.switchOnChoice)
        assertEquals(WriteOutcome.Applied("always_on"), repo.apply(power, "always_on"))
        assertEquals(WriteOutcome.Applied("coarse_demand"), repo.apply(power, "coarse_demand"))
        assertEquals("[coarse_demand] always_on", k.read(policy))
        k.file(policy, "coarse_demand [demand] always_on")
        val multiplePolicies = MediaTek.specs(io).single { it.id == power.id }
        assertNull(multiplePolicies.switchOnChoice)
        assertEquals(listOf("coarse_demand", "demand", "always_on"), repo.load(listOf(multiplePolicies)).single().choices)
    }

    @Test fun vendorSchedulerDiscoversMigtAndUnderstandsOplusScalarControls() = runTest {
        val assist = "/proc/oplus_scheduler/sched_assist"
        val enabled = "$assist/sched_assist_enabled"
        k.file("/sys/module/migt/parameters/boost_enable", "1")
            .file("/proc/sys/fbg/frame_boost_enabled", "1")
            .file("/sys/module/cpufreq_bouncing/parameters/decay", "2")
            .file("/sys/module/cpufreq_bouncing/parameters/trace", "must never load")
            .file("/proc/eas_opt/iowait_config/iowait_apply_ticks", "iowait_apply_ticks=4")
            .file("/sys/devices/system/cpu/sched_ctl/sched_util_est_ctrl", "1")
            .file(enabled, "enabled=3")
            .file("$assist/sched_assist_scene", "scene=16")
            .file("$assist/ux_task", "403")
        val io = k.io(HostShell { script ->
            if (script.startsWith("printf ") && script.endsWith("$enabled'")) {
                "printf '%s\\n' 'enabled=2' > '${k.root}$enabled'"
            } else script
        })
        val specs = Sched.specs(io, Sched.Group.VENDOR).associateBy { it.path.substringAfterLast('/') }
        assertEquals(setOf("boost_enable", "frame_boost_enabled", "iowait_apply_ticks", "decay",
            "sched_util_est_ctrl", "sched_assist_enabled", "sched_assist_scene"), specs.keys)
        assertFalse(specs.getValue("frame_boost_enabled").deferred)
        assertFalse(specs.getValue("decay").deferred)
        assertEquals("Xiaomi MIGT", Sched.vendorSection(specs.getValue("boost_enable").path))
        val control = specs.getValue("sched_assist_enabled")
        assertEquals("3", control.reader?.read(io))
        assertEquals(WriteOutcome.Applied("2"), TunableRepository(io).apply(control, "2"))
        assertTrue(specs.getValue("sched_assist_scene").readOnly)
    }

    @Test fun mediaTekControlsRequireRecognizedReadback() = runTest {
        val fixed = "/proc/gpufreqv2/fix_target_opp_index"
        k.file(fixed, "[GPUFREQ-DEBUG] fix GPU OPP index is disabled")
            .file("/proc/gpufreqv2/gpu_working_opp_table", "[00] freq: 950000, volt: 90000\n[01] freq: 400000, volt: 70000")
            .file("/sys/kernel/ged/hal/dcs_mode", "DCS Policy is disabled")
            .file("/proc/ppm/policy_status", "[6] PPM_POLICY_SYS_BOOST: disabled\n[4] PPM_POLICY_THERMAL: enabled")
        val specs = MediaTek.specs(k.io()).associateBy { it.id }
        assertEquals(listOf("-1", "0", "1"), specs.getValue("mtk.gpu.fixed").staticChoices)
        assertNull(specs["mtk.ged.dcs"])
        assertFalse(specs.keys.any { it.startsWith("mtk.ppm.") })
        val ppm = MediaTek.ppmSpecs(k.io()).associateBy { it.id }
        assertEquals("1", ppm.getValue("mtk.ppm.PPM_POLICY_THERMAL").reader?.read(k.io()))
        k.file(fixed, "[GPUFREQ-DEBUG] fix GPU/STACK OPP index is disabled")
        assertNull(MediaTek.specs(k.io()).firstOrNull { it.id == "mtk.gpu.fixed" })
    }

    @Test fun mediaTekVoltageOffsetsRequireLocalCalibrationAndAreExcludedFromAutomation() = runTest {
        val bank = "/proc/eem/EEM_DET_L"
        val offset = "$bank/eem_offset"
        k.file("$bank/eem_debug", "[L] enable (0)")
            .file("$bank/eem_status", "bank = 0, feature:7, T(33000) - (80000) - (80)")
            .file("$bank/eem_cur_volt", "80000\n[0],eem = [35], pmic = [40], volt = [80000]\npolicy:0, addExtra:0")
            .file(offset, "1")
        val io = k.io()
        val repo = TunableRepository(io)
        val settings = Eem.specs(io)
        val spec = settings.single { it.path == offset }
        assertEquals("800 mV", repo.load(settings).first { it.spec.label == "Current voltage" }.value)
        assertFalse(spec.allowBoot)
        assertFalse(spec.readOnly)
        repo.applyAll(listOf(spec to "0"))
        assertEquals("1", k.read(offset))
        assertTrue(repo.apply(spec, "2147483648") is WriteOutcome.Failed)
        assertEquals(WriteOutcome.Applied("-50"), repo.apply(spec, "-50"))
        assertEquals("-50", k.read(offset))
        assertEquals(WriteOutcome.Applied("0"), repo.apply(spec, "0"))
        val firmwarePath = "/proc/eem/eem_en"
        k.file(firmwarePath, "kernel:1, EB:0")
        val firmware = Eem.specs(io)
        assertTrue(firmware.single { it.path == offset }.readOnly)
        val flag = firmware.single { it.path == firmwarePath }
        assertTrue(flag.readOnly)
        assertEquals(Availability.DEFERRED, repo.load(listOf(flag)).single().availability)
        val manualFlag = requireNotNull(repo.loadManual(flag).first)
        assertEquals("kernel:1, EB:0", manualFlag.value)
        assertFalse(manualFlag.canApplyOnBoot)
    }

    @Test fun mediaTekEffectiveLimitsUseTheCorrectClockDomain() = runTest {
        val driver = "/proc/gpufreqv2"
        val status = "[GPU   OPP] Index: 0, Freq: 1350000, Volt: 80000\n" +
            "[STACK OPP] Index: 1, Freq: 850000, Volt: 80000\n" +
            "[PPM Ceiling] LimitIndex: 1, Limiter: 3, Priority: 7\n" +
            "[PPM Floor] LimitIndex: 2, Limiter: 0, Priority: 9"
        k.file("$driver/gpufreq_status", status)
            .file("$driver/gpu_working_opp_table", "[00] freq: 1350000, volt: 80000\n[01] freq: 1300000, volt: 77000")
            .file("$driver/stack_working_opp_table", "[00] freq: 910000, volt: 80000\n[01] freq: 850000, volt: 77000\n[02] freq: 600000, volt: 70000")
        val node = requireNotNull(Gpu.discover(k.io()))
        assertEquals(1350000L, Gpu.freqToSample("$driver/gpufreq_status", status))
        assertEquals(listOf(1300000L, 1350000L), node.hardwareFrequencies)
        assertEquals(850000L, Gpu.stackClock(status))
        assertEquals(850000L to 600000L, Gpu.effectiveLimits(node, status, null))
        val sampled = mapOf(Gpu.STATUS to status)
        assertEquals(Gpu.MonitorLimits(stackMaxKhz = 850000L, stackMinKhz = 600000L),
            Gpu.monitorLimits(node, sampled))
        val withoutStackTable = node.copy(stackOpps = emptyMap())
        assertEquals(Gpu.MonitorLimits(), Gpu.monitorLimits(withoutStackTable, sampled))
        val suspendedStatus = status.replace("Index: 1, Freq: 850000", "Index: -1, Freq: 0")
        assertEquals(Gpu.MonitorLimits(),
            Gpu.monitorLimits(withoutStackTable, mapOf(Gpu.STATUS to suspendedStatus)))
        val coreStatus = status.lineSequence().filterNot { it.startsWith("[STACK OPP]") }.joinToString("\n")
        assertEquals(Gpu.MonitorLimits(maxKhz = 1300000L),
            Gpu.monitorLimits(withoutStackTable, mapOf(Gpu.STATUS to coreStatus)))
        assertEquals(900000L, Gpu.freqToSample("/proc/gpufreq/gpufreq_var_dump",
            "g_cur_opp_idx = 0, g_cur_opp_freq = 900000, g_cur_opp_volt = 72500"))
    }

    @Test fun discoverySkipsActionNodesAndBoundsUnknownSettings() = runTest {
        k.file("/proc/sys/vm/stat_refresh", "1").file("/proc/sys/vm/swappiness", "60")
            .file("/proc/sys/vm/oversized", "9".repeat(5000))
            .file("/proc/sys/kernel/sched_rt_runtime_us", "950000")
            .file("/sys/kernel/walt/window", "20000000")
            .file("/sys/kernel/walt/stats", "one\ntwo")
        val io = k.io(HostShell(), direct = false)
        val vm = Memory.vmSpecs(io).associateBy { it.id }
        assertEquals(setOf("vm.swappiness"), vm.keys)
        val walt = io.batch { TunableRepository(io).load(Sched.specs(io, Sched.Group.WALT)) }.associateBy { it.spec.path }
        assertEquals(2, walt.size)
        assertEquals("20000000", walt.getValue("/sys/kernel/walt/window").value)
        assertEquals(Availability.READ_ONLY, walt.getValue("/sys/kernel/walt/stats").availability)
        assertEquals(listOf("sched.sched_rt_runtime_us"), Sched.specs(io, Sched.Group.GENERAL).map { it.id })
    }

    @Test fun kcompressdRequiresAnExplicitRead() = runTest {
        val path = "/proc/sys/vm/kcompressd"
        k.file(path, "1").file("/proc/sys/vm/swappiness", "60")
        val io = k.io(HostShell(), direct = false)
        val specs = Memory.vmSpecs(io).associateBy { it.id }
        val setting = specs.getValue("vm.kcompressd")
        assertTrue(setting.deferred)
        assertFalse(io.prefetchReadable(path))
        assertNull(io.read(path))
        assertNull(TunableRepository(io).load(listOf(setting)).single().value)
        assertEquals(mapOf("/proc/sys/vm/swappiness" to "60"), io.readGlob(listOf("/proc/sys/vm/*")))
    }

    @Test fun rootedWakeupCountersLoadWithoutDebugfsOrPerSourceCommands() = runTest {
        val base = "/sys/class/wakeup"
        k.file("$base/wakeup8/name", "wlan radio\n")
            .file("$base/wakeup8/active_count", "6\n")
            .file("$base/wakeup8/total_time_ms", "80\n")
            .file("$base/wakeup9/name", "partial source\n")
        val shell = HostShell()
        val sample = io.github.kernelpilot.kernel.Wakelocks.read(k.io(shell))
        assertEquals(io.github.kernelpilot.kernel.Wakelocks.Status.AVAILABLE, sample.status)
        assertEquals(listOf(io.github.kernelpilot.kernel.Wakelocks.Source("wlan radio", 80, 6)), sample.sources)
        assertEquals(1, shell.log.size)
    }

    @Test fun noGpuIsNull() = runTest { assertNull(Gpu.discover(k.io())) }

    @Test fun blockDevicesAreFilteredBySchedulerCapabilities() = runTest {
        for (d in listOf("sda", "sdb", "mmcblk1", "dm-0", "loop0")) k.file("/sys/block/$d/queue/scheduler", "[mq-deadline] kyber none")
        k.file("/sys/block/loop0/queue/scheduler", "[none] mq-deadline ssg")
        k.file("/sys/block/zram0/queue/scheduler", "none").file("/sys/block/ram0/queue/read_ahead_kb", "128")
        k.file("/sys/block/sda/queue/read_ahead_kb", "128").file("/sys/block/sda/queue/iosched/fifo_batch", "16")
        val io = k.io()
        val visible = listOf("dm-0", "loop0", "mmcblk1", "sda", "sdb")
        assertEquals(visible, Block.devices(io))
        assertEquals(listOf("ram0", "zram0"), Block.devices(io, hidden = true))
        org.junit.Assert.assertTrue(Block.schedulerIfPresent(io, "zram0").single().readOnly)
        assertEquals(emptyList<TunableSpec>(), Block.schedulerIfPresent(io, "ram0"))
        assertEquals(listOf("io.sda.q.read_ahead_kb"), Block.queueSpecs(io, "sda").map { it.id })
        assertEquals("io.sda.iosched.mq-deadline.fifo_batch", Block.ioschedSpecs(io, "sda").single().id)

        val rows = TunableRepository(io).load(Block.schedulerSpecs(io))
        assertEquals(visible, rows.map { it.spec.group }.sorted())
        val loop = rows.single { it.spec.group == "loop0" }
        assertEquals("none", loop.value)
        assertEquals(listOf("none", "mq-deadline", "ssg"), loop.choices)
        for (row in rows) {
            k.file(row.spec.path, "[none] mq-deadline")
        }
        val disabled = TunableRepository(io).load(Block.schedulerSpecs(io))
        assertEquals(visible, disabled.map { it.spec.group }.sorted())
    }

    @Test fun ioMenuUsesDeviceNamesRegardlessOfSchedulerChoices() = runTest {
        k.file("/sys/block/sda/queue/scheduler", "none")
            .file("/sys/block/sdz/queue/scheduler", "[none] mq-deadline")
            .file("/sys/block/mmcblk0/queue/read_ahead_kb", "128")
        for (name in listOf("dm-0", "loop0", "nvme0n1", "sdaa", "zram0")) {
            k.file("/sys/block/$name/queue/scheduler", "[none] mq-deadline")
        }
        val io = k.io()
        val rows = TunableRepository(io).load(Block.menuSchedulerSpecs(io))
        assertEquals(listOf("mmcblk0", "sda", "sdz"), rows.map { it.spec.group })
        assertNull(rows[0].value)
        assertEquals(Availability.READ_ONLY, rows[1].availability)
        assertEquals(listOf("none", "mq-deadline"), rows[2].choices)
    }

    @Test fun zramAndVm() = runTest {
        k.file("/sys/block/zram0/disksize", "3794796544").file("/sys/block/zram0/comp_algorithm", "lzo [lz4] zstd")
            .file("/proc/swaps", "Filename Type Size Used Priority\n/dev/block/zram0 partition 3705852 3000000 32767")
            .file("/proc/sys/vm/swappiness", "100").file("/proc/sys/vm/min_free_kbytes", "11584")
        val io = k.io()
        val ts = TunableRepository(io).load(Memory.zramSpecs(io) + Memory.vmSpecs(io)).associateBy { it.spec.id }
        assertEquals("1", ts["zram.enabled"]!!.value)
        assertEquals("lz4", ts["zram.algorithm"]!!.value)
        assertEquals("3619 MiB", ts["zram.size"]!!.display)
        assertEquals("11584 KiB", ts["vm.min_free_kbytes"]!!.display)
        assertTrue(TunableRepository(io).validate(ts["vm.swappiness"]!!, "250") is Validation.Invalid)
    }

    @Test fun ddrBusDiscovery() = runTest {
        k.file("/sys/devices/system/cpu/bus_dcvs/DDR/cur_freq", "547000").file("/sys/devices/system/cpu/bus_dcvs/DDR/available_frequencies", "547000 4224000")
        assertEquals("DDR", Bus.discover(k.io())!!.name)
        k.cleanup()
        val t = FakeKernel().file("/sys/class/devfreq/17000010.devfreq_mif/cur_freq", "421000")
            .file("/sys/class/devfreq/soc:qcom,cpu-cpu-llcc-bw/cur_freq", "762")
        val n = Bus.discover(t.io())!!
        assertEquals("MIF", n.name)
        assertEquals(421000L, n.normalise(421000))
        assertTrue(!n.isBandwidth)
        t.cleanup()
    }

    @Test fun dashboardKernelDetailsKeepOnlyTheReleaseCompilerLinkerAndBuildTimestamp() {
        val raw = "Linux version 5.15.225-vendor-g5e96669f-ab123456 (builder@host) " +
            "(Android (+pgo, +bolt, +lto, +mlgo, based on r563880c) clang version 21.0.0 " +
            "(https://android.googlesource.com/toolchain/llvm-project 5e96669f), LLD 21.0.0 (/build/llvm)) " +
            "#1 SMP PREEMPT Wed Nov  5 01:36:39 UTC 2026"
        assertEquals(KernelInfo.BuildDetails("5.15.225-vendor", "21.0.0", "21.0.0", "Nov 5, 2026\n01:36:39 UTC", "Android"),
            KernelInfo.buildDetails(raw))
        assertEquals(KernelInfo.BuildDetails("6.6.90", "19.0.1", null, null, "Proton"),
            KernelInfo.buildDetails("Linux version 6.6.90 (builder@host) (Proton clang version 19.0.1) #1"))
        assertEquals(KernelInfo.BuildDetails("4.14.190-custom", null, null, null),
            KernelInfo.buildDetails("Linux version 4.14.190-custom (gcc version 4.9.4) #3"))
        assertEquals(KernelInfo.BuildDetails("6.1.57-custom-2026-11-25", null, null, null),
            KernelInfo.buildDetails("6.1.57-custom-2026-11-25"))
        assertEquals(KernelInfo.BuildDetails("6.6.90-custom", "19.0.1", "19.0.2", "2026-11-25\n01:36:39 UTC"),
            KernelInfo.buildDetails("Linux version 6.6.90-custom (clang version 19.0.1, LLD 19.0.2) #1 2026-11-25T01:36:39Z"))
        assertEquals(KernelInfo.BuildDetails("6.6.90", null, null, "Nov 25, 2026\n01:36:39"),
            KernelInfo.buildDetails("Linux version 6.6.90 #1 Wed Nov 25 01:36:39 2026"))
        assertEquals(KernelInfo.BuildDetails("6.6.90", null, null, "2026-11-25"),
            KernelInfo.buildDetails("Linux version 6.6.90 #1 2026-11-25"))
    }

    @Test fun dashboardKernelDetailsAcceptCommonBuildTimestampFormats() {
        val scarlet = "Linux version 5.4.305-openela-Scarlet-v8.0-beta1-112648-g59ac5beae4df " +
            "(Tashar@Nebula) (Neutron clang version 24.0.0git, Neutron LLD 24.0.0) #1 SMP PREEMPT Tue Dec 8 18:12:51 +06 2026"
        assertEquals("Dec 8, 2026\n18:12:51 +06", KernelInfo.buildDetails(scarlet).compiledOn)

        val stamps = listOf(
            "Tue Dec  8 18:12:51 +0600 2026" to "Dec 8, 2026\n18:12:51 +0600",
            "Tue Dec 8 18:12:51 -03:30 2026" to "Dec 8, 2026\n18:12:51 -03:30",
            "Tue Dec 8 18:12:51 2026 UTC" to "Dec 8, 2026\n18:12:51 UTC",
            "Dec 8 6:12:51 PM GMT+06 2026" to "Dec 8, 2026\n6:12:51 PM GMT+06",
            "Tue, 8 Dec 2026 18:12:51 +0600" to "Dec 8, 2026\n18:12:51 +0600",
            "2026-12-08T18:12:51.123+06" to "2026-12-08\n18:12:51.123 +06",
            "2026-12-08 18:12:51 UTC" to "2026-12-08\n18:12:51 UTC",
        )
        for ((stamp, expected) in stamps) {
            assertEquals(stamp, expected, KernelInfo.buildDetails("Linux version 6.6.90 #1 $stamp").compiledOn)
        }
        assertNull(KernelInfo.buildDetails("Linux version 6.6.90 #1 SMP PREEMPT Tue Dec 8 18:12:51 +06").compiledOn)
        assertNull(KernelInfo.buildDetails("Linux version 6.6.90 (clang version 19.0.1 2026-12-08) #1").compiledOn)
    }

    @Test fun rootRevokedMidSession() = runTest {
        sm8550()
        val shell = HostShell()
        val repo = TunableRepository(k.io(shell))
        val spec = Cpu.freqSpecs(Cpu.topology(k.io(shell)).clusters[0])[2]
        shell.revoke()
        assertEquals(WriteOutcome.NoRoot, repo.apply(spec, "performance"))
        assertNotNull(spec)
    }
}
