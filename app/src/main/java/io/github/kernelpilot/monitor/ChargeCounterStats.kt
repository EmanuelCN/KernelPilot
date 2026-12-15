package io.github.kernelpilot.monitor

import io.github.kernelpilot.data.BatterySession
import kotlinx.serialization.Serializable

/** Live only. Sampling can bound the observed step, but cannot establish absolute accuracy. */
@Serializable
internal data class ChargeCounterStats(
    val source: String,
    val chargeUah: Long?,
    val powered: Boolean,
    val continuous: Boolean,
    val drops: Int = 0,
    val betweenLevels: Int = 0,
    val smallestUah: Long? = null,
    val smallestPercent: Double? = null,
) {
    val path: ChargePath? get() {
        val name = source.substringAfter('/')
        return ChargePath.entries.firstOrNull { it.name == name }
    }
}

/** Updated by the tracker. Only a visible details screen requests a snapshot. */
internal class ChargeCounterObservations {
    private var source: String? = null
    private var previousSource: String? = null
    private var previous: Long? = null
    private var previousAt = 0L
    private var level = -1f
    private var continuous = false
    private var drops = 0
    private var betweenLevels = 0
    private var smallest: Long? = null
    private var capacity: Double? = null

    @Synchronized
    fun reset() {
        source = null
        previousSource = null
        previous = null
        continuous = false
        drops = 0
        betweenLevels = 0
        smallest = null
        capacity = null
    }

    @Synchronized
    fun observe(session: BatterySession, reading: ChargeReading?, measuring: Boolean, capacityUah: Double?,
        rejected: Boolean = false) {
        val unplugged = session.lastPowered == false && session.lastDischarging == true
        val current = reading?.uah?.takeIf { unplugged }
        val route = reading?.source
        val prior = previous.takeIf { previousSource == route }
        val dt = (session.lastElapsed - previousAt).coerceAtLeast(0)
        val sameLevel = level == session.lastLevel
        // Confirm a new route with two readings before retiring the old
        // statistics. Never compare across even a single fallback tick.
        if (route != null && reading.uah != null && source != route &&
            (source == null || route == previousSource)) {
            reset()
            source = route
        }
        continuous = unplugged && measuring
        previousSource = route
        previous = current
        previousAt = session.lastElapsed
        level = session.lastLevel
        if (source != route || rejected) return
        val full = capacityUah?.takeIf { it > 0 }
        if (smallest != null && full != null) capacity = full
        if (prior == null || current == null || current >= prior) return

        val drop = prior - current
        // Without continuous tracking there is no evidence for a large
        // instantaneous jump between identical levels.
        val basis = full ?: capacity
        if (!measuring && sameLevel && basis != null && 100.0 * drop / basis > 1.25 + dt / 12_000.0) return
        drops++
        if (sameLevel) betweenLevels++
        if (drop < (smallest ?: Long.MAX_VALUE)) {
            smallest = drop
            capacity = basis
        }
    }

    @Synchronized
    fun snapshot(gauge: BatteryGauge?, powered: Boolean?, now: Long): ChargeCounterStats? {
        if (gauge == null || now - gauge.at !in 0..3 * BatteryMonitorEvents.intervalMs(interactive = true)) return null
        val reading = gauge.reading
        val paused = powered == true || gauge.state.powered
        val tracking = continuous && !paused && reading.uah != null && previousSource == reading.source
        if (reading.source != source) return ChargeCounterStats(reading.source, reading.uah, paused, tracking)
        val percent = capacity?.let { full -> smallest?.let { 100.0 * it / full } }
        return ChargeCounterStats(reading.source, reading.uah, paused, tracking, drops, betweenLevels, smallest, percent)
    }
}
