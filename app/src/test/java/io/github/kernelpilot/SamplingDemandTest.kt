package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.monitor.Monitor
import io.github.kernelpilot.monitor.Ring
import io.github.kernelpilot.monitor.SamplingDemand
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.nextSamplingDeadline
import io.github.kernelpilot.monitor.recording.recordingMetrics
import io.github.kernelpilot.ui.screens.dashboardMaxDataRate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SamplingDemandTest {
    @Test fun demandUnionsSubscribersAndSkipsGraphCopiesDuringGracePeriod() {
        val demand = SamplingDemand()
        val basic = SamplingDemand.READ
        val detail = basic or SamplingDemand.DETAILS
        val graph = detail or SamplingDemand.HISTORY
        demand.add(basic)
        demand.add(graph)
        demand.add(graph)
        assertEquals(graph, demand.mask)
        demand.remove(graph)
        assertEquals(graph, demand.mask)
        demand.remove(graph)
        assertEquals(basic, demand.mask)
        demand.add(graph)
        demand.remove(basic)
        demand.remove(graph)
        assertEquals(detail, demand.mask)
    }

    @Test fun aggregateCpuSkipsTopologyAndLoadOnlyKeepsOnlineFallback() = runTest {
        val fixture = FakeKernel().file("/proc/stat", "cpu 1 2 3 4\ncpu0 1 2 3 4\ncpu1 1 2 3 4")
            .file("/sys/devices/system/cpu/possible", "0-2")
            .file(Cpu.curFreqPath(1), "1250000")
            .file(Cpu.onlinePath(2), "1")
            .file(Cpu.curFreqPath(2), "1500000")
        try {
            val io = fixture.io()
            var topologyCalls = 0
            val monitor = Monitor(io, backgroundScope, { null }, { null }) {
                topologyCalls++
                Cpu.topology(io)
            }
            val total = monitor.overlayCpu(frequency = false, load = false).first()
            assertTrue(total.cores.isEmpty())
            assertEquals(0, topologyCalls)
            val perCore = monitor.overlayCpu(frequency = false, load = true).first()
            assertEquals(1, topologyCalls)
            val core = perCore.cores.single { it.cpu == 1 }
            assertTrue(core.online)
            assertEquals(1250000L, core.freqKhz)
            assertSame(Series.EMPTY, core.history)
            assertSame(Series.EMPTY, core.frequencyHistory)
            val explicitlyOnline = perCore.cores.single { it.cpu == 2 }
            assertTrue(explicitlyOnline.online)
            assertEquals(null, explicitlyOnline.freqKhz)
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun zramGraphsPairActiveAlgorithmsWithCombinedSavings() = runTest {
        val fixture = FakeKernel().file("/proc/swaps", """
            Filename Type Size Used Priority
            /dev/block/zram0 partition 4096 4 100
            /dev/block/zram1 partition 4096 12 100
        """.trimIndent())
            .file("/sys/block/zram0/mm_stat", "4096 1024 4096")
            .file("/sys/block/zram1/mm_stat", "12288 6144 8192")
            .file("/sys/block/zram0/comp_algorithm", "[lz4] zstd")
            .file("/sys/block/zram1/comp_algorithm", "lz4 [zstd]")
        try {
            val monitor = Monitor(fixture.io(), backgroundScope, { null }, { null }) {
                error("Swap sampling does not require CPU topology")
            }
            assertEquals(null, monitor.swapReadings.first().devices.single().compressionAlgorithms)
            var initial = true
            monitor.swaps.take(2).collect { sample ->
                val live = sample.devices.single()
                assertEquals(56.25f, live.compressionSavingsPercent!!, 0.001f)
                if (initial) {
                    assertEquals("lz4, zstd", live.compressionAlgorithms)
                    fixture.file("/sys/block/zram0/comp_algorithm", "lz4 [zstd]")
                    initial = false
                } else {
                    assertEquals("zstd", live.compressionAlgorithms)
                }
            }
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun mediaTekBusGraphsKeepTheirSourcesWhenTheTransferRateIsMissing() = runTest {
        val rate = "/sys/bus/platform/drivers/dramc_drv/dram_data_rate"
        val cci = "/proc/cpufreq/MT_CPU_DVFS_CCI/cpufreq_freq"
        val fixture = FakeKernel().file(rate, "DRAM data rate = 2133")
            .file(cci, "806000 KHz")
            .file("/sys/class/devfreq/mtk-dvfsrc-devfreq/cur_freq", "4266000000")
            .file("/sys/kernel/helio-dvfsrc/dvfsrc_ddr_opp_table", "2133000000 8533000000")
        try {
            val io = fixture.io(direct = false)
            val nodes = requireNotNull(Bus.discover(io))
            fun monitor() = Monitor(io, backgroundScope, { null }, { nodes }) {
                error("Bus sampling does not require CPU topology")
            }

            assertTrue(nodes.copy(clocks = emptyList()).hasReadings)
            assertTrue(nodes.copy(dataRatePath = null).hasReadings)
            assertFalse(nodes.copy(dataRatePath = null, clocks = emptyList()).hasReadings)
            val current = requireNotNull(monitor().busCurrentReadings.first())
            assertEquals(2133L, current.dataRate)
            assertEquals(8533L, dashboardMaxDataRate(nodes, null))
            assertEquals(8533L, dashboardMaxDataRate(nodes, current))
            assertEquals(null, dashboardMaxDataRate(nodes, current.copy(dataRate = 9600L)))
            val refreshed = current.copy(nodes = nodes.copy(maxDataRate = 10667L))
            assertEquals(10667L, dashboardMaxDataRate(nodes, refreshed))
            assertEquals(null, current.maxKhz)
            assertEquals(806000L, current.clocks[Bus.ClockDomain.CCI])
            assertSame(Series.EMPTY, current.history)
            assertEquals(mapOf("rate.memory" to 2133.0, "freq.bus.CCI" to 806000.0), current.recordingMetrics())

            val live = requireNotNull(monitor().bus.first())
            assertEquals(2133L, live.dataRate)
            assertEquals(2133f, live.history.values.single(), 0f)
            assertEquals(806000f, live.clockHistories.getValue(Bus.ClockDomain.CCI).values.single(), 0f)

            fixture.file(rate, "0")
            val missing = requireNotNull(monitor().bus.first())
            assertTrue(requireNotNull(missing.nodes).hasPrimaryReading)
            assertEquals(rate, missing.nodes.dataRatePath)
            assertEquals(8533L, dashboardMaxDataRate(nodes, missing))
            assertEquals(null, missing.dataRate)
            assertTrue(missing.history.values.single().isNaN())
            assertEquals(806000f, missing.clockHistories.getValue(Bus.ClockDomain.CCI).values.single(), 0f)
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun tensorAndExynosBusGraphsPublishMifAndIntInKilohertz() = runTest {
        for (mif in listOf("17000010.devfreq_mif", "devfreq_mif")) {
            val dir = "/sys/class/devfreq/$mif"
            val fixture = FakeKernel().file("$dir/cur_freq", "421000")
                .file("$dir/exynos_data/exynos_devfreq_get_freq", "845000 kHz")
                .file("/sys/class/devfreq/devfreq_int/exynos_data/exynos_devfreq_get_freq", "533000 kHz")
            try {
                val io = fixture.io(direct = false)
                val monitor = Monitor(io, backgroundScope, { null }, { Bus.discover(io) }) {
                    error("Bus sampling does not require CPU topology")
                }
                val current = requireNotNull(monitor.busCurrentReadings.first())
                assertEquals(845000L, current.curKhz)
                assertEquals(533000L, current.clocks[Bus.ClockDomain.INT])
                assertEquals(mapOf("freq.memory" to 845000.0, "freq.bus.INT" to 533000.0), current.recordingMetrics())

                val bus = requireNotNull(monitor.bus.first())
                val nodes = requireNotNull(bus.nodes)
                assertTrue(nodes.hasPrimaryReading)
                assertTrue(nodes.isMif)
                assertEquals(845000f, bus.history.values.single(), 0f)
                assertEquals(533000f, bus.clockHistories.getValue(Bus.ClockDomain.INT).values.single(), 0f)
            } finally {
                fixture.cleanup()
            }
        }
    }

    @Test fun currentBusReadingsIncludeBandwidthVotesWithoutFrequencyConversion() = runTest {
        val ddr = "/sys/class/devfreq/cpubw/cur_freq"
        val llcc = "/sys/class/devfreq/llccbw/cur_freq"
        val fixture = FakeKernel().file(ddr, "4096").file(llcc, "2048")
        try {
            val nodes = Bus.Nodes("DDR", ddr, null, null, null, isBandwidth = true,
                clocks = listOf(Bus.Clock(Bus.ClockDomain.LLCC, llcc, bandwidth = true)))
            val monitor = Monitor(fixture.io(), backgroundScope, { null }, { nodes }) {
                error("Bus sampling does not require CPU topology")
            }
            assertTrue(nodes.copy(clocks = emptyList()).hasReadings)
            assertTrue(nodes.copy(cur = null).hasReadings)
            val current = requireNotNull(monitor.busCurrentReadings.first())
            assertEquals(4096L, current.curKhz)
            assertEquals(setOf(Bus.ClockDomain.LLCC), current.bandwidthDomains)
            assertEquals(mapOf("bandwidth.memory" to 4096.0, "bandwidth.bus.LLCC" to 2048.0), current.recordingMetrics())
        } finally {
            fixture.cleanup()
        }
    }

    @Test fun deadlineCoalescingKeepsMaximumCadenceAndAvoidsBackToBackTicks() {
        assertEquals(1000L, nextSamplingDeadline(821, 1000))
        assertEquals(1950L, nextSamplingDeadline(950, 1000))
        assertEquals(2000L, nextSamplingDeadline(1002, 1000))
    }

    @Test fun cpuParserKeepsCounterSemanticsAndIgnoresInvalidTokens() {
        val text = "cpu 1 2 x 3  4\t5 6 7 8 99 100\ncpu0  9 +8 z 7 6\ncpu1 1 2 3"
        assertEquals(mapOf("cpu" to Parse.CpuTimes(36, 9), "cpu0" to Parse.CpuTimes(30, 6)), Parse.procStat(text))
        assertEquals(mapOf("cpu" to Parse.CpuTimes(36, 9)), Parse.procStat(text, aggregateOnly = true))
        assertEquals(mapOf("MemFree" to 10L), Parse.meminfo("MemFree:  10 kB\nOverflow: 9223372036854775808 kB"))
    }

    @Test fun historyKeepsGapsAndCopiesOnlyTheRetainedWindow() {
        val ring = Ring(3)
        ring.add(100, 8f, 100)
        ring.add(200, 1f, 100)
        val original = ring.snapshot()
        ring.add(600, Float.NaN, 100)
        ring.add(700, 9f, 100)
        val current = ring.snapshot()
        assertEquals(listOf(200L, 600L, 700L), current.times.toList())
        assertFalse(current.breaks[0])
        assertTrue(current.breaks[1])
        assertTrue(current.values[1].isNaN())
        assertEquals(listOf(8f, 1f), original.values.toList())
    }
}
