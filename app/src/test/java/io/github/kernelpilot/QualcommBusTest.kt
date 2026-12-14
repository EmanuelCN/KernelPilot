package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.profiles.ProfileApplier
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class QualcommBusTest {
    @Test fun dcvsDiscoveriesAndControlsAreIndependentPerDomain() = runTest {
        val kernel = FakeKernel()
        try {
            val base = "/sys/devices/system/cpu/bus_dcvs"
            val llcc = "$base/LLCC"
            val l3 = "$base/L3"
            val client = "$l3/soc:qcom,memlat:l3:prime"
            kernel.file("$llcc/cur_freq", "600000").file("$llcc/available_frequencies", "300000 600000")
                .file("$llcc/boost_freq", "300000").file("$llcc/hw_max_freq", "600000")
                .file("$l3/cur_freq", "0").file("$l3/available_frequencies", "307200 1267200")
                .file("$l3/hw_min_freq", "307200").file("$l3/boost_freq", "0")
                .file("$client/min_freq", "307200").file("$client/max_freq", "1267200")
                .file("$client/ipm_ceil", "1200").file("$l3/memlat/adaptive_low_freq", "307200")
                .file("$l3/memlat/adaptive_high_freq", "0")
                .file("$base/memlat_settings/sample_ms", "16")
                .file("/sys/devices/system/cpu/cpu0/cache/index2/level", "2")
            val io = kernel.io(direct = false)
            val nodes = requireNotNull(Bus.discover(io))
            assertNull(nodes.cur)
            assertEquals(listOf(Bus.ClockDomain.LLCC, Bus.ClockDomain.L3), nodes.clocks.map { it.domain })
            assertEquals(307200L, nodes.clocks.last().minKhz)
            val repo = TunableRepository(io)
            val rows = io.batch { repo.load(Bus.specs(io, nodes)) }.associateBy { it.spec.path }
            assertEquals(Availability.READ_ONLY, rows.getValue("$llcc/hw_max_freq").availability)
            assertEquals(Availability.READ_ONLY, rows.getValue("$l3/cur_freq").availability)
            assertEquals("0 kHz", rows.getValue("$l3/memlat/adaptive_high_freq").display)
            assertFalse("$l3/boost_freq" in rows)
            assertEquals(listOf("300000", "600000"), rows.getValue("$llcc/boost_freq").choices)
            assertEquals(listOf("307200", "1267200"), rows.getValue("$client/min_freq").choices)
            assertTrue(repo.validate(rows.getValue("$client/ipm_ceil"), "0") is Validation.Invalid)
            assertTrue(repo.apply(rows.getValue("$client/min_freq").spec, "1267200") is WriteOutcome.Applied)
            assertTrue(repo.apply(rows.getValue("$base/memlat_settings/sample_ms").spec, "32") is WriteOutcome.Applied)
            assertEquals("1267200", kernel.read("$client/min_freq"))
            assertEquals("32", kernel.read("$base/memlat_settings/sample_ms"))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun sdm845RoutesAmbiguousNamesByDeviceTreeAndOlderDdrUsesItsOwnRatio() = runTest {
        val kernel = FakeKernel()
        try {
            val cpu = "/sys/class/devfreq/soc:qcom,cpubw"
            val llcc = "/sys/class/devfreq/soc:qcom,llccbw"
            val compatible = "/sys/firmware/devicetree/base/compatible"
            kernel.file(compatible, "qcom,sdm845-mtp\u0000qcom,sdm845\u0000")
                .file("$cpu/cur_freq", "9155").file("$cpu/available_frequencies", "2288 9155")
                .file("$llcc/cur_freq", "5931").file("$llcc/available_frequencies", "762 5931")
            val io = kernel.io(direct = false)
            val nodes = requireNotNull(Bus.discover(io))
            assertEquals("$llcc/cur_freq", nodes.cur)
            assertEquals(1555000L, nodes.current(io.readMany(nodes.currentPaths)))
            val cache = nodes.clocks.single()
            assertEquals("$cpu/cur_freq", cache.path)
            assertEquals(600000L, cache.current(io.readMany(cache.paths)))

            kernel.file(compatible, "qcom,msm8998\u0000")
                .file("$cpu/cur_freq", "4173").file("$cpu/available_frequencies", "762 1525 4173 13763")
            val older = requireNotNull(Bus.discover(io))
            assertEquals(547000L, older.current(io.readMany(older.currentPaths)))
            assertEquals(1804000L, older.hardwareMax)
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun legacyDevfreqAggregatesIndependentVotesAndConvertsTheIccL3BandwidthVoter() = runTest {
        val kernel = FakeKernel()
        try {
            val base = "/sys/class/devfreq"
            val ddrCpu0 = "$base/soc:qcom,cpu0-llcc-ddr-lat"
            val ddrCpu4 = "$base/soc:qcom,cpu4-llcc-ddr-lat"
            val llcc = "$base/soc:qcom,llccbw"
            val l3Cpu0 = "$base/soc:qcom,l3-cpu0"
            val l3Bw = "$base/soc:qcom,snoop-l3-bw"
            val qos = "$base/soc:qcom,cpu4-cpu-ddr-qoslat"
            kernel.file("/sys/firmware/devicetree/base/compatible", "qcom,kona\u0000")
                .file("$ddrCpu0/target_freq", "762").file("$ddrCpu4/cur_freq", "5931")
                .file("$ddrCpu0/available_frequencies", "762 5931").file("$ddrCpu4/available_frequencies", "762 5931")
                .file("$ddrCpu4/min_freq", "762").file("$ddrCpu4/max_freq", "5931")
                .file("$ddrCpu4/governor", "mem_latency").file("$ddrCpu4/available_governors", "mem_latency performance")
                .file("$ddrCpu4/mem_latency/ratio_ceil", "200")
                .file("$llcc/cur_freq", "9155").file("$llcc/available_frequencies", "4577 9155")
                .file("$l3Cpu0/cur_freq", "1267200000").file("$l3Cpu0/available_frequencies", "307200000 1267200000")
                .file("$l3Bw/cur_freq", "48000").file("$l3Bw/available_frequencies", "16384 48000")
                .file("$l3Bw/device/uevent", "OF_COMPATIBLE_0=qcom,devfreq-icc-l3bw\nOF_COMPATIBLE_N=1")
                .file("$qos/cur_freq", "2").file("$qos/available_frequencies", "1 2")
            val width = File(kernel.root, "${l3Bw.removePrefix("/")}/device/of_node/qcom,bus-width")
            checkNotNull(width.parentFile).mkdirs()
            width.writeBytes(byteArrayOf(0, 0, 0, 32))
            val alias = File(kernel.root, "${base.removePrefix("/")}/zz:qcom,cpu4-llcc-ddr-lat")
            Files.createSymbolicLink(alias.toPath(), File(kernel.root, ddrCpu4.removePrefix("/")).toPath())
            val io = kernel.io(direct = false)
            val nodes = requireNotNull(Bus.discover(io))
            val values = io.readMany(nodes.currentPaths + nodes.clocks.flatMap { it.paths })
            assertEquals(2, nodes.currentPaths.size)
            assertFalse(nodes.isBandwidth)
            assertTrue("$ddrCpu0/target_freq" in nodes.currentPaths)
            assertEquals(1555000L, nodes.current(values))
            assertEquals(null, nodes.current(emptyMap()))
            val llccClock = nodes.clocks.single { it.domain == Bus.ClockDomain.LLCC }
            assertFalse(llccClock.bandwidth)
            assertEquals(600000L, llccClock.current(values))
            val l3 = nodes.clocks.single { it.domain == Bus.ClockDomain.L3 }
            assertFalse(l3.bandwidth)
            assertEquals(1_572_864L, l3.current(values))
            val repo = TunableRepository(io)
            val rows = repo.load(Bus.specs(io, nodes)).associateBy { it.spec.path }
            assertFalse(rows.keys.any { it.startsWith("$base/${alias.name}/") })
            val floor = rows.getValue("$ddrCpu4/min_freq")
            assertEquals("200 MHz", floor.display)
            assertEquals("1555 MHz", floor.displayChoice("5931"))
            assertTrue(floor.canApplyOnBoot)
            assertEquals("2", rows.getValue("$qos/cur_freq").display)
            assertEquals(listOf("mem_latency", "performance"), rows.getValue("$ddrCpu4/governor").choices)
            var bootResult: WriteOutcome? = null
            repo.applyAll(listOf(floor.spec to "5931")) { _, result -> bootResult = result }
            assertEquals(WriteOutcome.Applied("5931"), bootResult)
            assertEquals("5931", kernel.read("$ddrCpu4/min_freq"))

            val profile = ProfileApplier(repo, io.priv, { Bus.specs(io, nodes) }, sdk = 35)
            profile.apply(AppProfile("Lower DDR floor", mapOf(floor.spec.id to "762")))
            assertEquals("762", kernel.read("$ddrCpu4/min_freq"))
            profile.restore()
            assertEquals("5931", kernel.read("$ddrCpu4/min_freq"))
            assertTrue(repo.apply(rows.getValue("$ddrCpu4/mem_latency/ratio_ceil").spec, "300") is WriteOutcome.Applied)
        } finally {
            kernel.cleanup()
        }
    }
}
