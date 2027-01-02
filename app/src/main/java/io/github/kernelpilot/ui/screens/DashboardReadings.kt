package io.github.kernelpilot.ui.screens

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.monitor.BusSample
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull

/** Show the startup read before CPU and battery discovery. Retry independently if access was delayed. */
internal fun dashboardKernelVersion(scope: CoroutineScope, io: KernelIo, initial: String?): StateFlow<String?> {
    var version = initial?.takeIf { it.isNotBlank() }
    return flow {
        while (version == null) {
            val rooted = io.priv.isRoot
            val raw = KernelInfo.version(io)
            if (!raw.isNullOrBlank()) {
                emit(raw)
                version = raw
                break
            }
            // Wake immediately on a root grant, or retry a transient read on the usual dashboard interval.
            withTimeoutOrNull(3000) { io.priv.state.first { (it == RootState.GRANTED) != rooted } }
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(), version)
}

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

internal fun dashboardMaxDataRate(nodes: Bus.Nodes, sample: BusSample?): Long? {
    // A provider refresh can replace the table while the dashboard is open.
    val source = sample?.nodes?.takeIf { it.dataRatePath == nodes.dataRatePath } ?: nodes
    return source.maxDataRate?.takeIf { it >= (sample?.dataRate ?: 0L) }
}

/** Combined utilization across RAM and ZRAM when ZRAM is present; otherwise RAM alone. */
internal fun aggregatedMemoryFraction(
    ramUsedKb: Long?,
    ramTotalKb: Long?,
    zramUsedKb: Long?,
    zramTotalKb: Long?,
): Float? {
    if (ramUsedKb == null || ramTotalKb == null || ramTotalKb <= 0L) return null
    val hasZram = zramUsedKb != null && zramTotalKb != null && zramTotalKb > 0L
    val used = if (hasZram) ramUsedKb + zramUsedKb else ramUsedKb
    val total = if (hasZram) ramTotalKb + zramTotalKb else ramTotalKb
    return (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
}

private val spaceMetricUnits = setOf("MHz", "kHz", "MiB/s", "MB/s", "MT/s", "GiB", "MiB", "mA")

/** Split a formatted metric reading into its numeric lead and muted unit suffix, if any. */
internal fun splitMetricUnit(value: String): Pair<String, String?> {
    val trimmed = value.trim()
    if (trimmed.isEmpty() || trimmed == "—") return trimmed to null
    val space = trimmed.lastIndexOf(' ')
    if (space > 0) {
        val unit = trimmed.substring(space + 1)
        if (unit in spaceMetricUnits) return trimmed.substring(0, space) to "\u00A0$unit"
    }
    return when {
        trimmed.endsWith("°C") && trimmed.length > 2 -> trimmed.dropLast(2) to "°C"
        trimmed.endsWith("°F") && trimmed.length > 2 -> trimmed.dropLast(2) to "°F"
        trimmed.endsWith("%") && trimmed.length > 1 && trimmed[trimmed.lastIndex - 1].isDigit() ->
            trimmed.dropLast(1) to "%"
        else -> trimmed to null
    }
}
