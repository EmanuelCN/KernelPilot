package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.monitor.Monitor
import io.github.kernelpilot.monitor.Ring
import io.github.kernelpilot.monitor.SamplingDemand
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.nextSamplingDeadline
import kotlinx.coroutines.flow.first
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
