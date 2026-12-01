package io.github.kernelpilot.ui.screens

import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.monitor.CpuSample
import io.github.kernelpilot.monitor.GpuSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.stateIn

/**
 * Keep the displayed reading across visits. Consume warm-up samples right away, but let a
 * regular refresh interval pass before replacing an existing reading. A conflated channel
 * also keeps phase-aligned ticks from producing closely spaced changes on the card.
 */
@OptIn(FlowPreview::class)
internal fun <T> Flow<T>.dashboardState(
    scope: CoroutineScope,
    initial: T?,
    intervalMs: StateFlow<Long>,
    resume: (previous: T?, sample: T) -> T?,
): StateFlow<T?> {
    var last = initial
    return flow {
        coroutineScope {
            val readings = this@dashboardState.conflate().produceIn(this)
            var first = true
            if (last != null) delay(intervalMs.value.coerceAtLeast(250))
            for (sample in readings) {
                val shown = if (first) resume(last, sample) else sample
                last = shown
                emit(shown)
                first = false
                delay(intervalMs.value.coerceAtLeast(250))
            }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(), initial)
}

internal fun resumeDashboardCpu(previous: CpuSample?, sample: CpuSample): CpuSample =
    if (sample.totalLoad == null && previous?.totalLoad != null) sample.copy(totalLoad = previous.totalLoad)
    else sample

internal fun resumeDashboardGpu(previous: GpuSample?, sample: GpuSample?): GpuSample? {
    if (sample == null) return previous
    val previousClock = previous?.freqKhz ?: return sample
    return if (sample.freqKhz == null && sample.frequencyIssue == ReadIssue.IO) {
        sample.copy(freqKhz = previousClock, frequencyIssue = null)
    } else sample
}
