package io.github.kernelpilot

import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.monitor.CoreSample
import io.github.kernelpilot.monitor.CpuSample
import io.github.kernelpilot.monitor.GpuSample
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.ui.screens.aggregatedMemoryFraction
import io.github.kernelpilot.ui.screens.dashboardKernelVersion
import io.github.kernelpilot.ui.screens.dashboardState
import io.github.kernelpilot.ui.screens.resumeDashboardCpu
import io.github.kernelpilot.ui.screens.resumeDashboardGpu
import io.github.kernelpilot.ui.screens.splitMetricUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardReadingsTest {
    @Test fun kernelVersionRetriesDirectAccessWithoutWaitingForTheDiscoveryCache() = runTest {
        val kernel = FakeKernel()
        try {
            val io = kernel.io(HostShell(root = false))
            assertNull(KernelInfo.version(io))
            val raw = "Linux version 5.4.305 (Neutron clang version 24.0.0git) #1 Tue Dec 8 18:12:51 +06 2026"
            kernel.file("/proc/version", raw)
            assertEquals(raw, KernelInfo.version(io))
        } finally { kernel.cleanup() }
    }

    @Test fun kernelDetailsAreAvailableBeforeTheFirstDashboardRefresh() = runTest {
        val kernel = FakeKernel()
        try {
            val shell = HostShell(root = false)
            val io = kernel.io(shell, direct = false)
            val raw = "Linux version 5.4.305 (Neutron clang version 24.0.0git) #1 Tue Dec 8 18:12:51 +06 2026"
            val initial = dashboardKernelVersion(backgroundScope, io, raw)
            assertEquals(raw, initial.value)

            kernel.file("/proc/version", raw)
            val delayed = dashboardKernelVersion(backgroundScope, io, null)
            backgroundScope.launch { delayed.collect {} }
            runCurrent()
            assertNull(delayed.value)
            shell.grant()
            val details = KernelInfo.buildDetails(delayed.filterNotNull().first())
            assertEquals("24.0.0", details.clang)
            assertEquals("Dec 8, 2026\n18:12:51 +06", details.compiledOn)
        } finally { kernel.cleanup() }
    }

    @Test fun cpuKeepsItsLastReadingOnReturnAndCoalescesFastSamples() = runTest {
        val raw = MutableSharedFlow<CpuSample>(replay = 1)
        val state = raw.dashboardState(backgroundScope, null, MutableStateFlow(1000L), ::resumeDashboardCpu)
        val original = cpu(1000, 27f)
        val firstVisit = backgroundScope.launch { state.collect {} }
        runCurrent()
        raw.emit(original)
        runCurrent()
        assertEquals(original, state.value)

        firstVisit.cancelAndJoin()
        runCurrent()
        assertEquals(0, raw.subscriptionCount.value)
        val secondVisit = backgroundScope.launch { state.collect {} }
        runCurrent()

        raw.emit(cpu(1500, null))
        advanceTimeBy(250)
        assertEquals(original, state.value)
        raw.emit(cpu(1700, 32f))
        advanceTimeBy(250)
        val settled = cpu(1900, 35f)
        raw.emit(settled)
        advanceTimeBy(499)
        assertEquals(original, state.value)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(settled, state.value)

        secondVisit.cancelAndJoin()
        runCurrent()
        assertEquals(settled, state.value)
        assertEquals(0, raw.subscriptionCount.value)
    }

    @Test fun aMissingCpuLoadDuringWarmUpKeepsThePreviousPercentage() = runTest {
        val raw = MutableSharedFlow<CpuSample>(replay = 1)
        val original = cpu(1000, 27f)
        val state = raw.dashboardState(backgroundScope, original, MutableStateFlow(1000L), ::resumeDashboardCpu)
        backgroundScope.launch { state.collect {} }
        raw.emit(cpu(1300, null))
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(cpu(1300, null).copy(totalLoad = 27f), state.value)

        raw.emit(cpu(1400, null))
        advanceTimeBy(1000)
        runCurrent()
        assertNull(state.value?.totalLoad)
    }

    @Test fun gpuKeepsItsClockThroughAnIncompleteFirstRefresh() = runTest {
        val raw = MutableSharedFlow<GpuSample?>(replay = 1)
        val original = gpu(220000L)
        val state = raw.dashboardState(backgroundScope, original, MutableStateFlow(1000L), ::resumeDashboardGpu)
        backgroundScope.launch { state.collect {} }
        raw.emit(null)
        advanceTimeBy(250)
        raw.emit(gpu(null))
        advanceTimeBy(750)
        runCurrent()
        assertEquals(original, state.value)

        raw.emit(gpu(400000L))
        advanceTimeBy(250)
        raw.emit(gpu(500000L))
        advanceTimeBy(750)
        runCurrent()
        assertEquals(gpu(500000L), state.value)
    }

    @Test fun returningToTheDashboardReplacesZeroLoadEvenAtTheSameGpuClock() = runTest {
        val raw = MutableSharedFlow<GpuSample?>(replay = 1)
        val state = raw.dashboardState(backgroundScope, null, MutableStateFlow(1000L), ::resumeDashboardGpu)
        val idle = gpu(1200000L).copy(load = 0f)
        val firstVisit = backgroundScope.launch { state.collect {} }
        raw.emit(idle)
        runCurrent()
        assertEquals(0f, state.value?.load)
        firstVisit.cancelAndJoin()
        runCurrent()
        raw.emit(idle.copy(load = 48f))
        backgroundScope.launch { state.collect {} }
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(48f, state.value?.load)
        raw.emit(idle)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(0f, state.value?.load)
    }

    @Test fun aggregatedMemoryCombinesRamAndZramWhenPresent() {
        assertEquals(
            0.55f,
            aggregatedMemoryFraction(5_400_000L, 8_000_000L, 1_200_000L, 4_000_000L)!!,
            0.001f,
        )
        assertEquals(
            0.533f,
            aggregatedMemoryFraction(3_200_000L, 6_000_000L, null, null)!!,
            0.001f,
        )
        assertNull(aggregatedMemoryFraction(null, 8_000_000L, 1_000_000L, 4_000_000L))
        assertNull(aggregatedMemoryFraction(1_000L, 0L, null, null))
    }

    @Test fun splitMetricUnitSeparatesKnownUnitsWithoutBreakingPlainStrings() {
        assertEquals("1804" to "\u00A0MHz", splitMetricUnit("1804 MHz"))
        assertEquals("6400" to "\u00A0MiB/s", splitMetricUnit("6400 MiB/s"))
        assertEquals("3200" to "\u00A0MT/s", splitMetricUnit("3200 MT/s"))
        assertEquals("420" to "\u00A0mA", splitMetricUnit("420 mA"))
        assertEquals("5.4\u00A0/\u00A08.0" to "\u00A0GiB", splitMetricUnit("5.4\u00A0/\u00A08.0 GiB"))
        assertEquals("34" to "°C", splitMetricUnit("34°C"))
        assertEquals("93" to "°F", splitMetricUnit("93°F"))
        assertEquals("~96" to "%", splitMetricUnit("~96%"))
        assertEquals("—" to null, splitMetricUnit("—"))
        assertEquals("Offline" to null, splitMetricUnit("Offline"))
        assertEquals("Needs root" to null, splitMetricUnit("Needs root"))
    }

    private fun cpu(khz: Long, load: Float?) = CpuSample(
        listOf(CoreSample(0, true, khz, load, Series.EMPTY, Series.EMPTY, null, null)),
        load, emptyList(),
    )

    private fun gpu(khz: Long?) = GpuSample(12f, khz, 680000L, 220000L, Series.EMPTY,
        if (khz == null) ReadIssue.IO else null, null, Series.EMPTY)
}
