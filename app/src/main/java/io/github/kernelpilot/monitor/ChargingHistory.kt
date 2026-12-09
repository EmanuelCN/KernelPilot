package io.github.kernelpilot.monitor

internal data class ChargingHistory(
    val segments: List<HistorySegment>,
    val samples: List<BatterySample>,
    val activeMs: Long,
    val levelPerHour: Float?,
    val averageWatts: Double?,
    val peakWatts: Double?,
    val averageMa: Double?,
    val peakTempC: Float?,
    val charging: Boolean,
    val hasGaps: Boolean,
)

/** A selected plug-in session keeps its full window. The default trims idle time after the last charge. */
internal fun chargingHistory(
    segments: List<HistorySegment>,
    sessions: List<BatteryHistorySession>,
    monitorSamples: List<BatterySample>,
    chargingNow: Boolean,
    selectedStart: Long? = null,
): ChargingHistory? {
    val (session, end) = if (selectedStart != null) {
        val selected = sessions.firstOrNull { it.powered && it.start == selectedStart } ?: return null
        selected to selected.end
    } else {
        val segment = segments.lastOrNull { it.samples.any(BatterySample::charging) } ?: return null
        val index = segment.samples.indexOfLast(BatterySample::charging)
        val lastCharging = segment.samples[index]
        val latest = sessions.firstOrNull { it.powered && lastCharging.wall in it.start..it.end } ?: return null
        val boundary = segment.samples.getOrNull(index + 1)?.wall ?: lastCharging.wall
        latest to minOf(boundary, latest.end)
    }
    val tracks = segments.mapNotNull { segment ->
        if (segment.end < session.start || segment.start > end) return@mapNotNull null
        val points = segment.samples.filter { it.wall in session.start..end }
        val track = if (selectedStart != null) points else points.dropWhile { !it.charging }
        track.takeIf { it.isNotEmpty() }?.let(::HistorySegment)
    }
    val samples = tracks.flatMap { it.samples }
    val first = samples.firstOrNull() ?: return null
    val last = samples.last()
    var activeMs = 0L
    var gained = 0f
    for (track in tracks) {
        for (i in 1 until track.samples.size) {
            val a = track.samples[i - 1]
            val b = track.samples[i]
            if (!a.charging || b.elapsed <= a.elapsed || b.wall <= a.wall) continue
            activeMs += b.elapsed - a.elapsed
            gained += b.level - a.level
        }
    }
    val readings = monitorSamples.filter { it.charging && it.wall in first.wall..last.wall }
    val currents = readings.mapNotNull { it.currentMa?.takeIf { current -> current > 0 } }
    val watts = readings.mapNotNull { sample ->
        val current = sample.currentMa?.takeIf { it > 0 } ?: return@mapNotNull null
        val voltage = sample.voltageMv?.takeIf { it > 0 } ?: return@mapNotNull null
        current * (voltage / 1_000_000.0)
    }
    val peakTemp = (samples.asSequence() + readings.asSequence()).filter { it.charging }
        .mapNotNull { it.tempC }.maxOrNull()
    return ChargingHistory(
        tracks, samples, activeMs, BatteryAccounting.perHour(gained.coerceAtLeast(0f), activeMs),
        watts.takeIf { it.isNotEmpty() }?.average(), watts.maxOrNull(),
        currents.takeIf { it.isNotEmpty() }?.average(), peakTemp,
        charging = chargingNow && session.ongoing && last.charging && last === segments.last().samples.last(),
        hasGaps = tracks.size > 1 || (end == session.end && session.hasGaps),
    )
}
