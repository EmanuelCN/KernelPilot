package io.github.kernelpilot

import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.monitor.CoreSample
import io.github.kernelpilot.monitor.CpuSample
import io.github.kernelpilot.monitor.GpuSample
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.ui.screens.dashboardState
import io.github.kernelpilot.ui.screens.resumeDashboardCpu
import io.github.kernelpilot.ui.screens.resumeDashboardGpu
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardReadingsTest {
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

    private fun cpu(khz: Long, load: Float?) = CpuSample(
        listOf(CoreSample(0, true, khz, load, Series.EMPTY, Series.EMPTY, null, null)),
        load, emptyList(),
    )

    private fun gpu(khz: Long?) = GpuSample(12f, khz, 680000L, 220000L, Series.EMPTY,
        if (khz == null) ReadIssue.IO else null, null, Series.EMPTY)
}
