package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.NodePolicy
import io.github.kernelpilot.kernel.Processes
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.monitor.ProcessTermination
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlFollowUpTest {
    private val kernel = FakeKernel()
    @After fun cleanup() { kernel.cleanup() }

    @Test fun vmWaltAndSsgSettingsLoadWithoutIndividualReads() = runTest {
        val walt = "/proc/sys/walt"
        val queue = "/sys/block/sda/queue"
        kernel.file("/proc/sys/vm/page_lock_unfairness", "5")
            .file("$walt/sched_coloc_busy_hyst_cpu_ns", "39000000 39000000")
            .file("$walt/input_boost/input_boost_ms", "5")
            .file("$queue/scheduler", "mq-deadline [ssg] none")
            .file("$queue/io_poll_delay", "0")
            .file("$queue/iosched/max_write_starvation", "2")
            .file("$queue/iosched/read_latency", "0: 1 2\n4: 1 2", writable = false)
        val shell = kernel.shell()
        val io = KernelIo(shell, kernel.root.absolutePath, directReads = false)
        val repo = TunableRepository(io)

        val vm = io.batch { repo.load(Memory.vmSpecs(io)) }.single()
        assertEquals("5", vm.value)
        assertEquals(Availability.WRITABLE, vm.availability)
        val waltRows = io.batch { repo.load(Sched.specs(io, Sched.Group.WALT)) }
        assertEquals(listOf("39000000 39000000", "5").sorted(), waltRows.mapNotNull { it.value }.sorted())
        assertEquals(NodePolicy.Access.READ, NodePolicy.access("$walt/sched_task_read_pid"))
        assertFalse(NodePolicy.allowsBoot("$walt/sched_task_read_pid"))
        assertEquals(NodePolicy.Access.NEVER, NodePolicy.access("/proc/sys/vm/stat_refresh"))

        val before = shell.log.size
        val ioRows = io.batch { repo.load(Block.ioschedSpecs(io, "sda") + Block.queueSpecs(io, "sda")) }
        assertEquals(2, shell.log.size - before)
        val values = ioRows.associateBy { it.spec.path }
        assertEquals("2", values.getValue("$queue/iosched/max_write_starvation").value)
        assertEquals("0", values.getValue("$queue/io_poll_delay").value)
        val latency = values.getValue("$queue/iosched/read_latency")
        assertEquals("0: 1 2\n4: 1 2", latency.value)
        assertEquals(Availability.READ_ONLY, latency.availability)
    }

    @Test fun qualcommDdrDistinguishesGlobalBoostAndClientLimits() = runTest {
        val base = "/sys/devices/system/cpu/bus_dcvs/DDR"
        val client = "$base/soc:qcom,memlat:ddr:gold"
        kernel.file("$base/cur_freq", "547000").file("$base/available_frequencies", "547000 768000 1555000")
            .file("$base/boost_freq", "547000").file("$base/hw_max_freq", "1555000", writable = false)
            .file("$client/min_freq", "547000").file("$client/max_freq", "1555000")
            .file("$base/unknown_client/min_freq", "3")
        val io = kernel.io(direct = false)
        val rows = io.batch { TunableRepository(io).load(Bus.specs(io)) }
        assertEquals(5, rows.size)
        assertEquals(Availability.WRITABLE, rows.single { it.spec.id == "ddr.boost" }.availability)
        assertEquals(Availability.READ_ONLY, rows.single { it.spec.id == "ddr.hw_max" }.availability)
        val min = rows.single { it.spec.id.startsWith("ddr.client.") && it.spec.id.endsWith(".min") }
        assertEquals("ddr.client.soc:qcom,memlat:ddr:gold.max", min.spec.pairId)
        assertFalse(min.canApplyOnBoot)
    }

    @Test fun qualcommBwmonUsesDiscoveredAddressesAndSeparateFrequencyTables() = runTest {
        val bus = "/sys/devices/system/cpu/bus_dcvs"
        val cpu = "$bus/DDR/13510000.qcom,bwmon-ddr"
        val cache = "$bus/LLCC/f080000.qcom,bwmon-llcc"
        val unknown = "$bus/LLCC/5000000.qcom,bwmon-other/hyst_length"
        kernel.file("$bus/DDR/cur_freq", "547000")
            .file("$bus/DDR/available_frequencies", "547000 1555000 4224000")
            .file("$bus/LLCC/available_frequencies", "300000 600000 1066000")
            .file("$bus/LLCC/cur_freq", "600000").file("$bus/L3/cur_freq", "1267200")
            .file("$bus/LLCC/hw_max_freq", "1066000", writable = false)
            .file("$bus/L3/available_frequencies", "1804800 307200 1267200")
            .file("$bus/L3_1/cur_freq", "0")
            .handler(unknown, FakeKernel.Handler.Fails("unexpected read"))
        for ((dir, min, max) in listOf(Triple(cpu, "547000", "4224000"), Triple(cache, "300000", "1066000"))) {
            kernel.file("$dir/min_freq", min).file("$dir/max_freq", max)
                .file("$dir/hyst_trigger_count", "3").file("$dir/hist_memory", "20").file("$dir/hyst_length", "5")
        }
        val shell = kernel.shell()
        val io = kernel.io(shell, direct = false)
        val repo = TunableRepository(io)
        val rows = io.batch { repo.load(Bus.specs(io)) }
        val byPath = rows.associateBy { it.spec.path }
        assertEquals(4, shell.log.size)
        assertEquals(0, kernel.readsOf(unknown))
        assertEquals(listOf("547000", "1555000", "4224000"), byPath.getValue("$cpu/min_freq").choices)
        val groups = rows.map { it.spec.group }.distinct()
        assertTrue(groups.indexOf("CPU bandwidth monitor") in 0 until groups.indexOf("LLCC bandwidth monitor"))
        val clocks = requireNotNull(Bus.discover(io)).clocks
        assertEquals(listOf(Bus.ClockDomain.LLCC, Bus.ClockDomain.L3), clocks.map { it.domain })
        assertEquals(listOf(600000L, 1267200L), clocks.map { it.khz(kernel.read(it.path)) })
        assertEquals(listOf(1066000L, 1804800L), clocks.map { it.maxKhz })
        assertTrue(clocks.all { byPath[it.path]?.availability == Availability.READ_ONLY })
        val min = byPath.getValue("$cache/min_freq")
        assertEquals(listOf("300000", "600000", "1066000"), min.choices)
        assertEquals(byPath.getValue("$cache/max_freq").spec.id, min.spec.pairId)
        assertEquals("300 MHz", min.display)
        assertEquals(Validation.Ok, repo.validate(min, "1066000"))
        assertTrue(repo.validate(min, "1555000") is Validation.Invalid)
        for (dir in listOf(cpu, cache)) {
            assertEquals("3", byPath.getValue("$dir/hyst_trigger_count").value)
            assertEquals("20", byPath.getValue("$dir/hist_memory").value)
            val length = byPath.getValue("$dir/hyst_length")
            assertEquals("5", length.value)
            assertEquals(Availability.WRITABLE, length.availability)
            assertEquals(Validation.Ok, repo.validate(length, "10"))
            assertTrue(repo.validate(length, "91") is Validation.Invalid)
            assertFalse(length.canApplyOnBoot)
        }
    }

    @Test fun legacyQualcommBandwidthIsNeverTreatedAsAClock() = runTest {
        val base = "/sys/class/devfreq/soc:qcom,cpu-llcc-ddr-bw"
        kernel.file("/sys/class/devfreq/kgsl-busmon/cur_freq", "920")
            .file("$base/cur_freq", "762").file("$base/min_freq", "762")
            .file("$base/max_freq", "1525").file("$base/available_frequencies", "762 1525")
        val io = kernel.io(direct = false)
        val nodes = requireNotNull(Bus.discover(io))
        assertTrue(nodes.isBandwidth)
        assertEquals("$base/cur_freq", nodes.cur)
        val rows = io.batch { TunableRepository(io).load(Bus.specs(io, nodes)) }
        val minimum = rows.single { it.spec.path == "$base/min_freq" }
        assertEquals("762 MiB/s", minimum.display)
        assertFalse(minimum.canApplyOnBoot)
    }

    @Test fun mediaTekDdrMaximumUsesTheHardwareTableWithoutDevfreqOrWritableControls() = runTest {
        kernel.file("/sys/kernel/thermal/dram_data_rate", "4266")
            .file("/sys/kernel/helio-dvfsrc/dvfsrc_ddr_opp_table", "800000000 10667000000 8533000000 \n")
        val nodes = requireNotNull(Bus.discover(kernel.io(direct = false)))
        assertTrue(nodes.hasPrimaryReading)
        assertEquals(10667L, nodes.maxDataRate)
        assertEquals(null, nodes.hardwareMax)
    }

    @Test fun mediaTekDdrMaximumUsesTheDramColumnOfBothDetailedTables() = runTest {
        val table = "/sys/bus/platform/devices/1c100000.dvfsrc:dvfsrc-helper/dvfsrc_opp_table"
        val header = "NUM_VCORE_OPP : 4\nNUM_DDR_OPP : 2\nNUM_DVFSRC_OPP : 2\n\n"
        kernel.file("/sys/kernel/thermal/dram_data_rate", "3200")
            .file(table, header + "[0  ]:750000, 9600  Mbps [4800]\n[1  ]:650000, 3200  Mbps [1600]")
        val io = kernel.io(direct = false)
        assertEquals(9600L, Bus.discover(io)?.maxDataRate)
        kernel.file(table, header + "[OPP0 ]: 750000   uv 8533000  kbps\n[OPP1 ]: 650000   uv 3200000  kbps")
        assertEquals(8533L, Bus.discover(io)?.maxDataRate)
    }

    @Test fun mediaTekDdrMaximumIgnoresVotesAndInvalidOrInconsistentTables() = runTest {
        val devfreq = "/sys/class/devfreq/mtk-dvfsrc-devfreq"
        kernel.file("/sys/kernel/thermal/dram_data_rate", "4266")
            .file("/sys/kernel/helio-dvfsrc/dvfsrc_ddr_opp_table", "6400000000 error")
            .file("$devfreq/cur_freq", "7500000000")
            .file("$devfreq/max_freq", "9000000000")
            .file("$devfreq/available_frequencies", "800000000 3200000000")
        val io = kernel.io(kernel.shell(root = false))
        val nodes = requireNotNull(Bus.discover(io))
        assertTrue(nodes.isDvfsrc)
        assertEquals(null, nodes.maxDataRate)
        kernel.file("$devfreq/available_frequencies", "800000000 3200000000 8533000000")
        assertEquals(8533L, Bus.discover(io)?.maxDataRate)
    }

    @Test fun mediaTekGkiUsesTelemetryAndItsOwnReleaseValue() = runTest {
        val dir = "/sys/bus/platform/devices/1c00f000.dvfsrc"
        val devfreq = "/sys/class/devfreq/mtk-dvfsrc-devfreq"
        val path = "$dir/dvfsrc_req_ddr_opp"
        kernel.file("/sys/kernel/thermal/dram_data_rate", "4266")
            .file("$dir/dvfsrc_opp_table", "NUM_VCORE_OPP : 4\nNUM_DDR_OPP : 3")
            .file("$dir/dvfsrc_ddr_opp_table", "600000000 800000000 1600000000")
            .file("$dir/of_node/required-opps", "\u0000\u0000\u0000\u0001\u0000\u0000\u0000\u0002")
            .file(path, "")
            .file("$devfreq/cur_freq", "800000000")
            .file("$devfreq/min_freq", "400000000")
            .file("$devfreq/available_frequencies", "400000000 800000000")
        val io = kernel.io(direct = false)
        val repo = TunableRepository(io)
        val rows = io.batch { repo.load(Bus.specs(io)) }
        assertEquals("4266", rows.single { it.spec.id == "ddr.rate" }.value)
        val floor = rows.single { it.spec.id == "ddr.opp_floor" }
        assertEquals(listOf("0", "1", "999"), floor.choices)
        for (request in floor.choices) {
            assertEquals(WriteOutcome.Applied(null), repo.apply(floor.spec, request))
            assertEquals(request, kernel.read(path))
        }
        assertEquals("400000000", kernel.read("$devfreq/min_freq"))
        assertFalse(rows.any { it.spec.id in setOf("ddr.current", "ddr.max", "ddr.min") })
    }

    @Test fun mediaTekClearsOldFloorWithoutChangingEitherGovernor() = runTest {
        val dir = "/sys/class/devfreq/mtk-dvfsrc-devfreq"
        kernel.file("$dir/cur_freq", "8528000000")
            .file("$dir/min_freq", "8528000000")
            .file("$dir/governor", "simple_ondemand")
            .file("$dir/userspace/set_freq", "8528000000")
        val io = kernel.io(direct = false)
        val repo = TunableRepository(io)
        val release = Bus.specs(io).single { it.id == "ddr.release_devfreq" }
        assertEquals(WriteOutcome.Applied(null), repo.apply(release, "0"))
        assertEquals("0", kernel.read("$dir/min_freq"))
        assertEquals("simple_ondemand", kernel.read("$dir/governor"))
        assertEquals("8528000000", kernel.read("$dir/userspace/set_freq"))

        kernel.file("$dir/min_freq", "8528000000").file("$dir/governor", "userspace")
        assertEquals(WriteOutcome.Applied(null), repo.apply(release, "0"))
        assertEquals("0", kernel.read("$dir/min_freq"))
        assertEquals("0", kernel.read("$dir/userspace/set_freq"))
        assertEquals("userspace", kernel.read("$dir/governor"))
    }

    @Test fun samsungMifUsesKilohertzAndASeparateRequest() = runTest {
        val dir = "/sys/class/devfreq/17000010.devfreq_mif"
        val exynos = "$dir/exynos_data"
        kernel.file("$dir/cur_freq", "421000").file("$dir/min_freq", "421000")
            .file("$dir/max_freq", "3172000").file("$dir/available_frequencies", "421000 845000 3172000")
            .file("$exynos/exynos_devfreq_get_freq", "    845000 Khz")
            .file("$exynos/debug_scaling_devfreq_min", "421000")
            .file("$exynos/debug_scaling_devfreq_max", "3172000")
            .file("/sys/class/devfreq/devfreq_mif_cpu0_memlat/cur_freq", "2700000")
            .file("/sys/class/devfreq/17000020.devfreq_int/exynos_data/exynos_devfreq_get_freq", "   533000 Khz")
            .file("/sys/class/devfreq/17000022.devfreq_intcam/exynos_data/exynos_devfreq_get_freq", "   400000 Khz")
        val io = kernel.io(direct = false)
        val nodes = requireNotNull(Bus.discover(io))
        val repo = TunableRepository(io)
        val rows = repo.load(Bus.specs(io, nodes)).associateBy { it.spec.id }
        assertEquals("MIF", nodes.name)
        val internalBus = nodes.clocks.single()
        assertEquals(Bus.ClockDomain.INT, internalBus.domain)
        assertEquals(533000L, internalBus.khz(kernel.read(internalBus.path)))
        assertTrue(rows.values.none { it.spec.path == internalBus.path })
        assertEquals("845 MHz", rows.getValue("mif.current").display)
        assertEquals("421 MHz", rows.getValue("mif.min").display)
        assertEquals(Availability.READ_ONLY, rows.getValue("mif.min").availability)
        assertEquals(WriteOutcome.Applied("0"), repo.apply(rows.getValue("mif.floor").spec, "0"))
        assertEquals("421000", kernel.read("$dir/min_freq"))
        assertEquals("0", kernel.read("$exynos/debug_scaling_devfreq_min"))
        assertEquals(421000L, nodes.hardwareMin)
        assertEquals(3172000L, nodes.hardwareMax)
        assertEquals(WriteOutcome.Applied("845000"), repo.apply(rows.getValue("mif.ceiling").spec, "845000"))
        assertEquals("845000", kernel.read("$exynos/debug_scaling_devfreq_max"))
        assertEquals("3172000", kernel.read("$dir/max_freq"))
        assertTrue(repo.apply(rows.getValue("mif.floor").spec, "3172000") is WriteOutcome.Failed)
        val ceiling = rows.getValue("mif.ceiling").spec
        val ignored = kernel.io(HostShell(intercept = { cmd ->
            if (cmd.startsWith("printf ") && " > " in cmd && ceiling.path in cmd) "true" else cmd
        }), direct = false)
        assertEquals(WriteOutcome.Overridden("421000", "845000"), TunableRepository(ignored).apply(ceiling, "421000"))
        val rejected = kernel.io(HostShell(intercept = { cmd ->
            if (cmd.startsWith("printf ") && " > " in cmd && ceiling.path in cmd)
                "echo 'driver rejected ceiling' >&2; exit 22" else cmd
        }), direct = false)
        assertEquals(WriteOutcome.Failed("driver rejected ceiling", 22), TunableRepository(rejected).apply(ceiling, "421000"))
    }

    @Test fun samsungDramControllerExposesItsOwnHzClock() = runTest {
        val dir = "/sys/class/devfreq/10c20000.memory-controller"
        kernel.file("$dir/device/of_node/compatible", "samsung,exynos5422-dmc\u0000")
            .file("$dir/cur_freq", "400000000")
            .file("$dir/min_freq", "200000000")
            .file("$dir/max_freq", "800000000")
            .file("$dir/available_frequencies", "200000000 400000000 800000000")
        val io = kernel.io(direct = false)
        val nodes = requireNotNull(Bus.discover(io))
        val repo = TunableRepository(io)
        val rows = repo.load(Bus.specs(io, nodes)).associateBy { it.spec.id }
        assertEquals("DRAM controller", nodes.name)
        assertEquals("400 MHz", rows.getValue("ddr.current").display)
        assertEquals(WriteOutcome.Applied("400000"), repo.apply(rows.getValue("ddr.min").spec, "400000000"))
        assertEquals("400000000", kernel.read("$dir/min_freq"))
    }

    @Test fun mediaTekWriteOnlyRequestHasReleaseChoiceAndNoReadback() = runTest {
        val dir = "/sys/devices/platform/10012000.dvfsrc/helio-dvfsrc"
        val path = "$dir/dvfsrc_req_ddr_opp"
        kernel.file("/sys/bus/platform/drivers/dramc_drv/dram_data_rate", "DRAM data rate = 2133")
            .file("$dir/dvfsrc_opp_table", "[OPP0 ]: 725000   uv 2133000  khz\n[OPP1 ]: 650000   uv 1600000  khz")
            .file("/proc/cpufreq/MT_CPU_DVFS_CCI/cpufreq_freq", "806000 KHz")
            .handler(path, FakeKernel.Handler.Fails("write-only"), content = "")
        val io = kernel.io(kernel.shell(), direct = false)
        val repo = TunableRepository(io)
        val nodes = requireNotNull(Bus.discover(io))
        assertEquals(2133L, nodes.maxDataRate)
        val clock = nodes.clocks.single()
        assertEquals(Bus.ClockDomain.CCI, clock.domain)
        assertEquals(806000L, clock.khz(kernel.read(clock.path)))
        val specs = Bus.specs(io, nodes)
        assertTrue(specs.none { it.path == clock.path })
        val request = io.batch { repo.load(specs).single { it.spec.writeOnly } }
        assertEquals(listOf("0", "1", "16"), request.choices)
        assertEquals(Availability.WRITABLE, request.availability)
        assertFalse(request.canApplyOnBoot)
        assertEquals(WriteOutcome.Applied(null), repo.apply(request.spec, "16"))
        assertEquals("16", kernel.read(path))
        assertEquals(0, kernel.readsOf(path))
    }

    @Test fun processKillEligibilityAllowsSystemProcessesWhileProtectingSelfInitAndKernelThreads() {
        val candidate = Processes.Row(410, "org.example.app:worker", 0f, 1024L, 500L, "S", 200, 1,
            uid = 10_033, category = Processes.Category.USER_APP)
        fun allowed(row: Processes.Row) = ProcessTermination.isCandidate(row, 10_025, 100)
        assertTrue(allowed(candidate))
        assertTrue(allowed(candidate.copy(category = Processes.Category.SYSTEM_APP)))
        assertTrue(allowed(candidate.copy(category = Processes.Category.SHARED_APP)))
        assertTrue(allowed(candidate.copy(uid = 1000, name = "surfaceflinger", category = Processes.Category.NATIVE)))
        assertTrue(allowed(candidate.copy(uid = 110_033)))
        assertFalse(allowed(candidate.copy(pid = 1, uid = 0, name = "init")))
        assertFalse(allowed(candidate.copy(pid = 2, uid = 0, name = "[kthreadd]")))
        assertFalse(allowed(candidate.copy(pid = 55, parentPid = 2, uid = 0, name = "[kworker/0:1]")))
        assertFalse(allowed(candidate.copy(pid = 100)))
        assertFalse(allowed(candidate.copy(uid = 10_025)))
        assertFalse(allowed(candidate.copy(state = "Z")))
        assertTrue(ProcessTermination.matchesPackage(candidate.name, "org.example.app", null))
        assertFalse(ProcessTermination.matchesPackage("org.example.app.fake", "org.example.app", null))
    }
}
