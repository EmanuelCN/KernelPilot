package io.github.kernelpilot.monitor

import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.DischargeWindow
import io.github.kernelpilot.data.JsonStore

// A delayed screen-off cannot turn suspend into screen time. Ignore
// small differences between the two clock reads while the screen is on.
internal fun suspendMs(elapsed: Long, uptime: Long, screenOn: Boolean): Long {
    val asleep = elapsed - uptime.coerceIn(0, elapsed)
    return if (screenOn && asleep < 1_000L) 0L else asleep
}

object BatteryAccounting {
    fun checkpoint(s: BatterySession, nowElapsed: Long, nowUptime: Long, level: Float, screenOn: Boolean,
        powered: Boolean, discharging: Boolean? = !powered, chargeUah: Long? = null,
        firstPointCorrection: Float = 0f): BatterySession {
        val active = !powered && discharging == true
        val next = s.copy(startElapsed = if (s.startElapsed == 0L) nowElapsed else s.startElapsed,
            screenOnMs = s.screenOnDrainMs, screenOffMs = s.screenOffDrainMs, deepSleepMs = s.dischargeDeepSleepMs,
            lastElapsed = nowElapsed, lastUptime = nowUptime, lastLevel = level,
            lastScreenOn = screenOn, lastPowered = powered, lastDischarging = if (powered) false else discharging,
            discharge = null)
        // The previous state owns the interval ending here, including the time
        // up to a plug event. Unplugging always starts a new percentage baseline.
        if (s.lastElapsed == 0L || nowElapsed < s.lastElapsed || s.lastPowered != false ||
            s.lastDischarging == false || s.lastLevel < 0) {
            return if (active) next.copy(discharge = next.startDischarge(chargeUah)) else next
        }
        val dt = nowElapsed - s.lastElapsed
        val asleep = suspendMs(dt, nowUptime - s.lastUptime, s.lastScreenOn)
        val on = if (s.lastScreenOn) dt - asleep else 0L
        val onTotal = next.screenOnMs + on
        val offTotal = next.screenOffMs + (dt - on)
        val timed = next.copy(screenOnMs = onTotal, screenOnDrainMs = onTotal,
            screenOffMs = offTotal, screenOffDrainMs = offTotal, deepSleepMs = next.deepSleepMs + asleep)
        // A disconnect broadcast may precede the unplugged level. Count time from
        // disconnect, but never subtract that stale, still-powered reading.
        if (s.lastDischarging != true || (!active && !powered)) {
            return if (active) timed.copy(discharge = timed.startDischarge(chargeUah)) else timed
        }
        if (powered && level >= s.lastLevel) return timed
        val accounted = s.recordDrain(timed, chargeUah, firstPointCorrection)
        return if (powered) accounted.copy(discharge = null) else accounted
    }

    fun perHour(drain: Float, ms: Long): Float? = if (ms < 60_000) null else drain / (ms / 3_600_000f)

    // One whole percentage point after a minute extrapolates to 60%/h.
    // Wait for a useful live window without changing historical or charging rates.
    fun sessionRate(drain: Float, ms: Long): Float? = if (ms < 5 * 60_000L) null else perHour(drain, ms)

    fun reset(nowElapsed: Long, nowUptime: Long, level: Float?, screenOn: Boolean, boot: Int,
        powered: Boolean?, discharging: Boolean?, wall: Long = System.currentTimeMillis(), chargeUah: Long? = null): BatterySession {
        val s = BatterySession(startElapsed = nowElapsed, startWall = wall, lastElapsed = nowElapsed, lastUptime = nowUptime,
            lastLevel = level ?: -1f, lastScreenOn = screenOn, lastPowered = powered, bootCount = boot,
            lastDischarging = if (powered == true) false else discharging)
        return if (level != null && powered == false && discharging == true)
            s.copy(discharge = s.startDischarge(chargeUah)) else s
    }
}

/**
 * The Android level defines the amount lost. A continuous charge counter can tell us
 * how to split that loss across display changes without knowing the pack capacity.
 */
private fun DischargeWindow.onShare(screenOn: Boolean, elapsed: Long, level: Float, drop: Float): Float {
    val total = onUah + offUah
    val first = (lastChargeUah ?: 0) + total
    val other = if (screenOn) offUah else onUah
    // Reject resets and implausible jumps. A coarse counter that only moves with the
    // percentage has no more information than the level broadcast itself.
    if (lastChargeUah != null && other > 0 && level > 0 &&
        total.toDouble() * level / first in 0.1..(drop + 1.0)) {
        return onUah.toFloat() / total
    }
    // A cached level can refresh just after a screen event. Limit this estimate to
    // one fast poll after a sustained interval, never a series of rapid toggles.
    val attributedOn = if (hasRecentEdge(elapsed)) !screenOn else screenOn
    return if (attributedOn) 1f else 0f
}

internal fun hasRecentEdge(edge: Long?, since: Long, elapsed: Long): Boolean =
    edge != null && edge - since >= 60_000L && elapsed - edge in 0..BatteryMonitorEvents.intervalMs(true)

internal fun stalledAtEdge(edge: Long?, lastMovement: Long, elapsed: Long) =
    edge != null && lastMovement <= edge && elapsed - lastMovement >= 60_000L

// A flat gauge can refresh milliseconds after the display changes,
// without a level broadcast. Keep normal steps with the new state.
// Allow 0.05 points of quantization plus the native meter's 3C slope
// (one point per 12 s) before treating a step as a batch.
private const val QUANTIZATION = .05
internal fun plausibleStep(ms: Long) = QUANTIZATION + ms / 12_000.0

internal fun batchedAtEdge(edge: Long?, since: Long, elapsed: Long, points: Double): Boolean =
    edge != null && hasRecentEdge(edge, since, elapsed) && points > plausibleStep(elapsed - edge)

// Estimate how much charge settles a level only after a plausible
// capacity error could exceed half a point. This changes attribution
// of delayed readings, never the measured amount of charge.
internal fun chargePerLevel(levelLoss: Double, measuredPoints: Double): Double =
    if (levelLoss * .06 < .5) 1.0 else (measuredPoints / levelLoss).coerceIn(.94, 1.06)

// Screen toggles restart the edge timer, but cannot undo movement since
// the last level change. Keep that evidence for both live and recorded data.
internal class LevelCalibration {
    private var movedWithinLevel = false
    private var priorRate = 1.0

    fun reset() {
        movedWithinLevel = false
        priorRate = 1.0
    }

    // All amounts are in points before consuming this reading. A new
    // level with a flat counter closes the preceding interval. Otherwise
    // a partial update can look like drift, so only remove the shortfall
    // supported by the preceding levels too.
    fun observe(levelStep: Double, moved: Boolean, loss: Double, measured: Double,
        pending: Double, rate: Double): Double {
        val residual = movedWithinLevel && pending > 0 && pending < .95
        val previous = priorRate
        if (levelStep != 0.0) {
            // A second stale level cannot establish a smaller capacity.
            priorRate = if (levelStep > 0 && loss > 0 && (pending == 0.0 || residual))
                measured / loss else rate
            movedWithinLevel = false
        } else if (moved) movedWithinLevel = true
        if (!residual || levelStep < 0) return rate
        val learned = chargePerLevel(loss, measured)
        return if (levelStep > 0 && !moved) learned else minOf(rate, maxOf(previous, learned))
    }
}

// A rounded level can be complete already. Only move measured charge back
// across the edge if the flat gauge delivers a prompt burst. Work in
// percentage points so cell and pack counters use the same thresholds.
internal class RoundedBatch(private val at: Long, val ownerOn: Boolean, private val gap: Double) {
    private var seen = 0.0
    private var credited = 0.0
    private var uncreditedOn = 0.0
    var priorOnAdjustment = 0.0
        private set
    val remaining get() = (gap - seen).coerceAtLeast(0.0)

    fun expired(now: Long) = now - at >= 2 * BatteryMonitorEvents.intervalMs(true)

    // Return this piece's on-share and a signed correction for older pieces.
    // Suspend can already have assigned part of a burst to its true owner.
    fun claim(now: Long, points: Double, normal: Double): Double {
        priorOnAdjustment = 0.0
        val age = now - at
        val poll = BatteryMonitorEvents.intervalMs(true)
        if (points <= 0 || age < 0 || expired(now)) return normal
        val earlier = seen - credited
        val eligible = minOf(points, remaining)
        seen += eligible
        // A burst can cover the gap or exceed the short interval's
        // allowance in several pieces. Ramp within the quantization
        // allowance so one counter unit cannot flip the entire split.
        val threshold = minOf(gap, plausibleStep(age))
        val floor = maxOf(QUANTIZATION, threshold - QUANTIZATION)
        val evidence = ((seen - floor) / QUANTIZATION).coerceIn(0.0, 1.0)
        val weight = (2 * poll - age).coerceAtMost(poll).toDouble() / poll
        val extra = (seen * evidence * weight - credited).coerceAtLeast(0.0)
        credited += extra
        val owner = if (ownerOn) 1.0 else 0.0
        val retroactive = minOf(earlier, extra)
        if (retroactive > 0) {
            val wasOn = uncreditedOn * (retroactive / earlier)
            priorOnAdjustment = retroactive * owner - wasOn
            uncreditedOn -= wasOn
        }
        val current = (extra - retroactive).coerceIn(0.0, eligible)
        uncreditedOn += (eligible - current) * normal
        return normal + (owner - normal) * (current / points)
    }
}

internal fun DischargeWindow.hasRecentEdge(elapsed: Long) = hasRecentEdge(screenEdge, levelSince, elapsed)

private fun DischargeWindow.sample(chargeUah: Long?, screenOn: Boolean): DischargeWindow {
    if (lastChargeUah == null || chargeUah == null || chargeUah !in 1..lastChargeUah) {
        return copy(lastChargeUah = null, onUah = 0, offUah = 0)
    }
    val delta = lastChargeUah - chargeUah
    return if (screenOn) copy(lastChargeUah = chargeUah, onUah = onUah + delta)
    else copy(lastChargeUah = chargeUah, offUah = offUah + delta)
}

private fun BatterySession.startDischarge(chargeUah: Long?) =
    DischargeWindow(lastLevel, screenOnDrain, screenOffDrain, lastElapsed, chargeUah)

private fun BatterySession.recordDrain(next: BatterySession, chargeUah: Long?, firstPointCorrection: Float): BatterySession {
    val level = next.lastLevel
    val changed = lastScreenOn != next.lastScreenOn
    val prior = discharge ?: startDischarge(null)
    if (level == lastLevel && !changed) return next.copy(discharge = prior)
    val window = prior.sample(chargeUah, lastScreenOn)
    if (level == lastLevel) {
        // Only the uninterrupted state before the latest switch qualifies.
        return next.copy(discharge = window.copy(levelSince = window.screenEdge ?: window.levelSince,
            screenEdge = next.lastElapsed))
    }

    // Undo gauge rebounds only inside this discharge. Earlier sessions and time
    // spent on external power must never affect the net loss of this stretch.
    val loss = (window.startLevel - level - firstPointCorrection).coerceAtLeast(0f)
    // A measured fraction can survive a missing boundary. Subtract the
    // drain actually booked since unplug, including both screen states.
    val previous = (screenOnDrain - window.initialOn) + (screenOffDrain - window.initialOff)
    val delta = loss - previous
    val share = if (delta > 0) window.onShare(lastScreenOn, next.lastElapsed, lastLevel, delta)
        else window.lastOnShare
    val on = (screenOnDrain - window.initialOn + delta * share).coerceIn(0f, loss)
    return next.copy(
        screenOnDrain = window.initialOn + on,
        screenOffDrain = window.initialOff + (loss - on),
        discharge = window.copy(levelSince = next.lastElapsed, lastChargeUah = chargeUah,
            onUah = 0, offUah = 0, screenEdge = null, lastOnShare = share),
    )
}

/**
 * Battery session bookkeeping. Accounting happens on every tick in memory; the file is written
 * only at meaningful boundaries (screen, power, level, reset, stop) and at most once a
 * minute otherwise, so a 5 s temperature notification never turns into a 5 s fsync.
 */
internal class BatteryTracker(
    private val store: JsonStore<BatterySession>,
    private val clock: () -> Pair<Long, Long>,
) {
    internal var requestSave: suspend () -> Unit = store::flush
    private var lastPersist = Long.MIN_VALUE / 2
    private var tracking = false
    private val meter = DischargeMeter()
    val measuring get() = meter.measuring
    private val observations = ChargeCounterObservations()

    fun counterStats(gauge: BatteryGauge?, now: Long) =
        observations.snapshot(gauge, store.value.lastPowered, now)

    /** Does nothing unless the battery monitor is on: the temperature notification alone keeps no session. */
    suspend fun onTick(batteryEnabled: Boolean, level: Float, screenOn: Boolean, charging: Boolean,
        boundary: Boolean = false, discharging: Boolean? = !charging, time: Pair<Long, Long> = clock(),
        reading: ChargeReading? = null) {
        if (!batteryEnabled) {
            if (tracking) requestSave()
            tracking = false
            observations.reset()
            return
        }
        val (elapsed, uptime) = time
        val previous = store.value
        val persist = !tracking || boundary || elapsed - lastPersist >= PERSIST_MS ||
            previous.lastScreenOn != screenOn || previous.lastPowered != charging ||
            (!charging && previous.lastLevel.toInt() != level.toInt())
        val session = store.update(persist = false) {
            val baseline = if (tracking) it else it.copy(lastElapsed = 0)
            meter.checkpoint(baseline, elapsed, uptime, level, screenOn, charging, discharging, reading)
        }
        observations.observe(session, reading, meter.measuring, meter.capacityUah, meter.rejected)
        tracking = true
        if (persist) {
            requestSave()
            lastPersist = elapsed
        }
    }

    suspend fun reset(level: Float?, screenOn: Boolean, boot: Int, powered: Boolean?, discharging: Boolean? = powered?.not(),
        time: Pair<Long, Long> = clock(), wall: Long = System.currentTimeMillis(), reading: ChargeReading? = null) {
        val (elapsed, uptime) = time
        val session = store.update(persist = false) {
            meter.reset(BatteryAccounting.reset(elapsed, uptime, level, screenOn, boot, powered, discharging,
                wall, reading?.uah), reading)
        }
        observations.reset()
        observations.observe(session, reading, meter.measuring, meter.capacityUah)
        requestSave()
        tracking = level != null
        lastPersist = elapsed
    }

    suspend fun flush() = store.flush()

    companion object { const val PERSIST_MS = 60_000L }
}
