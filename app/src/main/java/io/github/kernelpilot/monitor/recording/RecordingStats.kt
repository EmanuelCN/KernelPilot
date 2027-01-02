package io.github.kernelpilot.monitor.recording

import kotlinx.serialization.Serializable
import kotlin.math.ceil

internal const val SECOND_NS = 1_000_000_000L
internal const val MILLI_NS = 1_000_000L

@Serializable
internal data class RecordingTarget(val packageName: String, val label: String)

@Serializable
internal enum class RecordingEnd { SAVED, APP_SWITCH, FOCUS_UNAVAILABLE, SCREEN_OFF, DISMISSED, SERVICE_ENDED, PROCESS_ENDED, ERROR }

@Serializable
internal data class RecordingSummary(
    val id: Long,
    val target: RecordingTarget,
    val createdAt: Long,
    val device: String,
    val startMonotonicNs: Long? = null,
    val startBootTimeNs: Long? = null,
    val durationNs: Long = 0,
    val end: RecordingEnd? = null,
    val source: String? = null,
    val frames: FrameStats = FrameStats(),
    val power: PowerStats = PowerStats(),
    val batteryDelta: Double? = null,
    val energyPerFrameMj: Double? = null,
    val averages: Map<String, Double> = emptyMap(),
    val peaks: Map<String, Double> = emptyMap(),
    val cpuClusterNames: Map<String, String> = emptyMap(),
    val clockStepsKhz: Map<String, List<Long>> = emptyMap(),
)

@Serializable
internal data class FrameStats(
    val count: Long = 0,
    val measuredNs: Long = 0,
    val minFps: Int? = null,
    val maxFps: Int? = null,
    val p50Ms: Double? = null,
    val p95Ms: Double? = null,
    val p99Ms: Double? = null,
    val p999Ms: Double? = null,
    val longFrames: Long? = null,
    val longFrameMs: Double? = null,
    val longestMs: Double? = null,
    val low1Fps: Double? = null,
    val low01Fps: Double? = null,
) {
    val averageFps get() = if (measuredNs > 0) count.toDouble() * SECOND_NS / measuredNs else null
    val low1 get() = (low1Fps ?: p99Ms?.let { 1000 / it })?.let { rate -> averageFps?.let { minOf(rate, it) } ?: rate }
    val low01 get() = (low01Fps ?: p999Ms?.let { 1000 / it })?.let { rate ->
        (low1 ?: averageFps)?.let { minOf(rate, it) } ?: rate
    }
    val spreadMs get() = if (p95Ms != null && p50Ms != null) p95Ms - p50Ms else null
}

internal fun percentileIndex(size: Long, percentile: Double, minimum: Long): Long? =
    if (size >= minimum && size > 0) (ceil(size * percentile).toLong() - 1).coerceIn(0, size - 1) else null

internal fun lowSampleCount(size: Long, fraction: Double, minimum: Long): Long? =
    if (size >= minimum && size > 0) ceil(size * fraction).toLong().coerceIn(1, size) else null

@Serializable
internal data class PowerStats(
    val averageWatts: Double? = null,
    val peakWatts: Double? = null,
    val joules: Double? = null,
    val observedJoules: Double? = null,
    val observedNs: Long = 0,
    val fromNs: Long? = null,
    val toNs: Long? = null,
)

internal class PowerIntegration {
    private var lastTime = -1L
    private var lastPower: Double? = null
    private var from: Long? = null
    private var to: Long? = null
    private var duration = 0L
    private var energy = 0.0
    private var peak: Double? = null

    fun add(time: Long, watts: Double?) {
        if (time <= lastTime) return
        val valid = watts?.takeIf { it.isFinite() && it >= 0 }
        if (valid != null) peak = maxOf(peak ?: valid, valid)
        val previous = lastPower
        val delta = time - lastTime
        if (valid != null && previous != null && delta in 1..MAX_GAP_NS) {
            energy += (previous + valid) / 2 * delta / SECOND_NS
            duration += delta
            if (from == null) from = lastTime
            to = time
        }
        lastTime = time
        lastPower = valid
    }

    fun stats(sessionNs: Long): PowerStats = PowerStats(
        averageWatts = if (duration > 0) energy * SECOND_NS / duration else null,
        peakWatts = peak,
        // Require continuous sampled discharge near both endpoints. The unsampled edges
        // are never extrapolated, even when measured energy represents the full session.
        joules = energy.takeIf {
            duration > 0 && duration == (to ?: 0L) - (from ?: 0L) &&
                (from ?: Long.MAX_VALUE) <= SECOND_NS && sessionNs - (to ?: 0L) <= SECOND_NS &&
                duration >= sessionNs * 0.90
        },
        observedJoules = energy.takeIf { duration > 0 },
        observedNs = duration,
        fromNs = from,
        toNs = to,
    )

    private companion object { const val MAX_GAP_NS = 2_500_000_000L }
}

internal data class FrameSegment(val startNs: Long, val endNs: Long)

internal class FrameAccumulator(private val startNs: Long) {
    private var end = startNs
    private var last = startNs - 1
    private var continuous = false

    // A failed read or overwritten ring ends a coverage span. Intervals never cross a gap.
    fun append(from: Long, to: Long, timestamps: List<Long>, sourceChanged: Boolean = false): FrameBatch? {
        val first = maxOf(startNs, end, from)
        if (to <= first) return null
        if (first > end || sourceChanged) continuous = false
        val frames = ArrayList<RecordedFrame>()
        for (time in timestamps) {
            if (time < first || time >= to || time <= last) continue
            val interval = if (continuous && last >= startNs) time - last else null
            frames += RecordedFrame(time - startNs, interval)
            last = time
            continuous = true
        }
        end = to
        return FrameBatch(FrameSegment(first - startNs, to - startNs), frames)
    }
}

internal data class RecordedFrame(val timeNs: Long, val intervalNs: Long?)
internal data class FrameBatch(val coverage: FrameSegment, val frames: List<RecordedFrame>)
