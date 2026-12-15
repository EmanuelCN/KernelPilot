package io.github.kernelpilot.monitor

import io.github.kernelpilot.data.BatterySession

/**
 * A continuous counter and the whole battery level describe the same loss.
 * Replace provisional totals from a common baseline, never add them together.
 * Only displayed totals survive a stop. A new monitor takes a fresh baseline.
 */
internal class DischargeMeter {
    // Field order and size are shared with battery_monitor.cpp.
    private companion object {
        const val FULL = 2
        const val START_LEVEL = 3
        const val LAST_LEVEL = 4
        const val LAST_CHARGE = 5
        const val ON_CHARGE = 6
        const val OFF_CHARGE = 7
        const val FINE = 8
        const val START_CHARGE = 9
        const val PENDING = 15
        const val PENDING_ON = 16
        const val FIRST_POINT_CORRECTION = 17
        const val COARSE_ACTIVE = 18
        const val CHARGE_PER_LEVEL = 19
    }
    private val counters = DoubleArray(20)
    private var baseOn = 0f
    private var baseOff = 0f
    private var source: String? = null
    private var sampledAt = 0L
    private var sampledUptime = 0L
    private var sampledOnMs = 0L
    private var completeWindow = false
    private var measured = false
    private var settledLevel = -1f
    private var firstPointCorrection = 0f
    private var candidateCorrection = 0f
    private var unverifiedDropAt: Long? = null
    private var estimatedCapacity = false
    private val calibration = LevelCalibration()
    private var lastMovement = 0L
    private var batch: RoundedBatch? = null
    private var alternate: ChargeReading? = null
    private var heldLevel: RoundedBatch? = null
    private var awaitingSource = false
    var rejected = false
        private set
    val measuring get() = !awaitingSource && counters[FINE] != 0.0 && counters[PENDING] == 0.0 && measured
    val capacityUah get() = counters[FULL].takeIf { !awaitingSource && it > 0 }

    fun reset(session: BatterySession, reading: ChargeReading?): BatterySession {
        measured = false
        firstPointCorrection = 0f
        candidateCorrection = 0f
        unverifiedDropAt = null
        calibration.reset()
        lastMovement = 0L
        batch = null
        heldLevel = null
        alternate = null
        awaitingSource = false
        rejected = false
        source = null
        counters.fill(0.0)
        if (session.lastDischarging == true && session.lastPowered == false && reading?.uah != null) {
            start(session, reading, complete = true)
        }
        return session
    }

    private fun start(session: BatterySession, reading: ChargeReading, complete: Boolean) {
        val charge = reading.uah ?: return
        source = reading.source
        calibration.reset()
        lastMovement = session.lastElapsed
        settledLevel = session.lastLevel
        batch = null
        if (!NativeBattery.loaded) return
        counters.fill(0.0)
        // The reader can keep a descriptor across resets and power changes.
        val full = reading.fullUah?.takeIf { matchesCapacity(charge, it, session.lastLevel) }
        if (NativeBattery.advance(counters, charge, full ?: 0, session.lastLevel,
                0.0, 0, reading.calibratedUa, 0) < 0) return
        estimatedCapacity = full == null
        completeWindow = complete
        baseOn = session.screenOnDrain
        baseOff = session.screenOffDrain
        sampledAt = session.lastElapsed
        sampledUptime = session.lastUptime
        sampledOnMs = session.screenOnDrainMs
    }

    // The fallback gives the net total since unplug. Preserve all measured
    // contributions and attribute only the outstanding part of this drop.
    private fun remainder(previous: BatterySession, next: BatterySession, on: Boolean): BatterySession {
        val missing = ((next.screenOnDrain - previous.screenOnDrain) +
            (next.screenOffDrain - previous.screenOffDrain)).coerceAtLeast(0f)
        return next.copy(
            screenOnDrain = previous.screenOnDrain + if (on) missing else 0f,
            screenOffDrain = previous.screenOffDrain + if (on) 0f else missing,
            discharge = next.discharge?.copy(lastOnShare = if (on) 1f else 0f),
        )
    }

    private fun advance(previous: BatterySession, next: BatterySession, charge: Long, current: Int,
        lateShare: Double): Int {
        val dt = next.lastElapsed - sampledAt
        // Normally the entire interval belongs to the previous state. If
        // a transition read was missed, only the split needs an estimate.
        val window = previous.discharge
        val step = counters[LAST_CHARGE] - charge
        val perPoint = counters[FULL] / 100
        val normal = when {
            dt > 0 -> ((next.screenOnDrainMs - sampledOnMs).toDouble() / dt).coerceIn(0.0, 1.0)
            previous.lastScreenOn -> 1.0
            else -> 0.0
        }
        val pending = batch
        val share = when {
            pending != null && step > 0 -> {
                val currentShare = pending.claim(next.lastElapsed, step / perPoint, normal)
                val shift = (pending.priorOnAdjustment * perPoint)
                    .coerceIn(-counters[ON_CHARGE], counters[OFF_CHARGE])
                counters[ON_CHARGE] += shift
                counters[OFF_CHARGE] -= shift
                currentShare
            }
            lateShare < 0 && window != null && counters[PENDING] == 0.0 &&
                batchedAtEdge(window.screenEdge, maxOf(window.levelSince, lastMovement),
                    next.lastElapsed, step / perPoint) -> if (previous.lastScreenOn) 0.0 else 1.0
            else -> normal
        }
        // The returning read may include both the delayed level and new
        // consumption. Keep the two owners separate until the gauge settles.
        val result = NativeBattery.advance(counters, charge, 0, next.lastLevel, share, dt,
            current, next.lastUptime - sampledUptime, lateShare)
        sampledAt = next.lastElapsed
        sampledUptime = next.lastUptime
        sampledOnMs = next.screenOnDrainMs
        return result
    }

    fun checkpoint(previous: BatterySession, elapsed: Long, uptime: Long, level: Float, screenOn: Boolean,
        powered: Boolean, discharging: Boolean?, reading: ChargeReading?): BatterySession {
        rejected = false
        val continuing = previous.lastElapsed > 0 && elapsed >= previous.lastElapsed &&
            previous.lastPowered == false && previous.lastDischarging == true
        // Keep both possible baselines for a level and source change
        // delivered together. A second reading on the new route confirms
        // the switch. A one-off fallback leaves the original gauge intact.
        val other = alternate
        alternate = null
        if (continuing && other != null && reading?.uah != null && reading.source == other.source) {
            start(previous, other, complete = true)
            awaitingSource = false
            candidateCorrection = 0f
        }
        val changedSource = continuing && source != null && reading?.uah != null && reading.source != source
        // A route change can occur between screen or level changes. Break
        // the fallback's charge comparison even when this tick has no edge.
        var prior = previous
        if ((changedSource || awaitingSource) && previous.discharge?.lastChargeUah != null) {
            prior = previous.copy(discharge = previous.discharge.copy(lastChargeUah = null, onUah = 0, offUah = 0))
        }
        // A second observation on a different gauge confirms the handoff.
        // Settle the old level once. We cannot tell whether the new gauge
        // has already delivered its batch, so resume at the next level.
        val held = heldLevel
        if (reading?.uah != null || level != previous.lastLevel) heldLevel = null
        if (changedSource && held != null) {
            val missing = held.remaining.toFloat()
            prior = prior.copy(
                screenOnDrain = prior.screenOnDrain + if (held.ownerOn) missing else 0f,
                screenOffDrain = prior.screenOffDrain + if (held.ownerOn) 0f else missing)
        }
        val active = !powered && discharging == true
        val charge = reading?.uah
        val sameLevel = level == previous.lastLevel
        val moved = charge != null && !changedSource && charge < counters[LAST_CHARGE]
        val edge = screenOn != previous.lastScreenOn
        val unchanged = !changedSource && charge != null && charge.toDouble() == counters[LAST_CHARGE]
        val before = prior.discharge
        val rising = level > previous.lastLevel
        val rebound = !changedSource && charge != null && charge > counters[LAST_CHARGE]
        if (!sameLevel || changedSource || rebound) candidateCorrection = 0f
        if (rising && before != null && level >= before.startLevel) {
            firstPointCorrection = 0f
            counters[FIRST_POINT_CORRECTION] = 0.0
        }
        val firstLevel = continuing && firstPointCorrection == 0f && before != null && counters[FULL] > 0 &&
            counters[LAST_LEVEL] == before.startLevel.toDouble() && counters[LAST_LEVEL] - level == 1.0 &&
            baseOn == before.initialOn && baseOff == before.initialOff && counters[PENDING] == 0.0
        // An integer crossing also occurs halfway through a rounded
        // level. It cannot prove a partial first point on its own.
        val unit = counters[FULL] / 100
        val start = counters[START_CHARGE]
        val end = if (moved) charge.toDouble() else counters[LAST_CHARGE]
        val boundary = (level + .5) * unit
        val crossed = firstLevel && !estimatedCapacity && start >= boundary && end <= boundary
        if (firstLevel) unverifiedDropAt = if (crossed) null else elapsed
        if (crossed && measuring && (unchanged || charge == null || changedSource)) {
            val first = counters[0] + counters[1]
            if (first > 0 && first < .5) {
                firstPointCorrection = (1.0 - first).toFloat()
                counters[FIRST_POINT_CORRECTION] = 1.0 - first
            }
        }
        // The level fallback must see the correction on this very tick.
        val next = BatteryAccounting.checkpoint(prior, elapsed, uptime, level,
            screenOn, powered, discharging, charge, firstPointCorrection)
        if (!continuing) return reset(next, reading)
        val window = next.discharge
        // A temporary rise above the unplug level is credit against a
        // subsequent drop. Do not start a new meter above that level.
        if (window != null && level > window.startLevel) return reset(next, null)
        if (powered && (rising || rebound)) return reset(next, null)
        // A counter baseline taken after unplug cannot undo losses from
        // before that baseline. Keep the level's reversal and re-anchor.
        if (rising && counters[FULL] > 0 && (level > counters[START_LEVEL] ||
                next.screenOnDrain + next.screenOffDrain < baseOn + baseOff)) {
            val correction = firstPointCorrection
            reset(next, reading)
            firstPointCorrection = correction
            return next
        }
        val pending = counters[PENDING] > 0 || counters[LAST_LEVEL] > previous.lastLevel
        // A previously measured fraction can explain the rounded level
        // regardless of when the gauge last moved.
        val recent = level < previous.lastLevel && before?.hasRecentEdge(elapsed) == true
        val simultaneous = measuring && edge && level < previous.lastLevel && before != null &&
            hasRecentEdge(elapsed, before.screenEdge ?: before.levelSince, elapsed)
        // A missing first boundary shortly after a fine reading can
        // keep the displayed fraction without changing the level baseline.
        val holdFraction = firstLevel && measuring && charge == null && !recent && !edge &&
            counters[0] + counters[1] < .5 && elapsed - lastMovement in 0..BatteryMonitorEvents.intervalMs(true)
        val checkRounding = (recent || simultaneous) && measuring
        val levelLoss = counters[START_LEVEL] - level - counters[FIRST_POINT_CORRECTION]
        if (unit > 0 && (unchanged || moved)) {
            val priorLoss = counters[START_LEVEL] - previous.lastLevel - counters[FIRST_POINT_CORRECTION]
            val rate = calibration.observe((previous.lastLevel - level).toDouble(), moved, priorLoss,
                counters[0] + counters[1], counters[PENDING] / unit, counters[CHARGE_PER_LEVEL])
            if (rate != counters[CHARGE_PER_LEVEL]) {
                counters[CHARGE_PER_LEVEL] = rate
                val remaining = priorLoss * rate * unit - counters[ON_CHARGE] - counters[OFF_CHARGE]
                counters[PENDING] = if (remaining < .5) 0.0 else minOf(counters[PENDING], remaining)
                if (counters[PENDING] == 0.0) settledLevel = previous.lastLevel
            }
        } else if (!sameLevel || rebound) calibration.reset()
        val gapUah = levelLoss * counters[CHARGE_PER_LEVEL] * unit - counters[ON_CHARGE] - counters[OFF_CHARGE]
        // Half a percentage point, allowing half a counter unit for rounding.
        val rounded = checkRounding && gapUah <= counters[FULL] / 200 + .5
        val lastEdge = if (simultaneous) elapsed else before?.screenEdge
        val stalled = (recent || simultaneous) && stalledAtEdge(lastEdge, lastMovement, elapsed)
        val step = if (moved) counters[LAST_CHARGE] - charge else 0.0
        // A tiny change on an offset gauge can still leave nearly a
        // whole point outstanding. Reserve that part for the old state.
        val stillBehind = (stalled || simultaneous) && moved && measuring && !crossed &&
            gapUah - step > unit * .5 + .5
        val delayed = (recent || simultaneous) && !rounded && (charge == null || changedSource || unchanged ||
            !measured && step >= unit * .95 || stillBehind)
        val ownerOn = if (delayed && !simultaneous) !previous.lastScreenOn else previous.lastScreenOn
        if (!sameLevel || !active || rebound || batch?.expired(elapsed) == true) batch = null
        if (changedSource && active && sameLevel && (pending || awaitingSource || batch != null)) {
            if (!awaitingSource) heldLevel = batch
            awaitingSource = true
            completeWindow = false
            if (edge) batch = null
            return next
        }
        // A temporary fallback can itself deliver the first level drop.
        // Treat that observation like a missing sample on the original
        // counter so its return replaces the provisional loss exactly once.
        val holdDrop = changedSource && active && !awaitingSource && !pending && counters[FULL] > 0 &&
            level < previous.lastLevel
        val deferOwner = delayed || holdDrop && !rounded && (edge || !measured)
        // Anchor an uncertain drop to the level event, not to the next
        // callback. Unchanged reads, unlocks and misses provide no evidence.
        if (rounded && stalled && gapUah > .5 && (!edge || simultaneous) && !rebound) {
            val since = if (moved) lastEdge ?: elapsed else elapsed
            val earlierOn = if (simultaneous) previous.lastScreenOn else !previous.lastScreenOn
            batch = RoundedBatch(since, earlierOn, gapUah * 100 / counters[FULL])
        }
        if (holdDrop) {
            if (batch != null) heldLevel = batch
            else if (!deferOwner) alternate = reading
        }
        val switchedWhilePending = awaitingSource && !sameLevel
        if (charge != null || !sameLevel) awaitingSource = holdDrop
        // A partial catch-up is still owned by the pending level. Only
        // the meter can settle it, even when the first piece is tiny.
        val confirmsFraction = candidateCorrection > 0 && moved && counters[PENDING] == 0.0 &&
            level.toDouble() == counters[LAST_LEVEL]
        val result = when {
            !NativeBattery.loaded -> {
                if (charge != null) source = reading.source
                return next
            }
            holdDrop || charge == null && active -> {
                // Missing an idle timer loses no active-current information.
                if (!sameLevel || edge || screenOn) completeWindow = false
                // Keep the native pending balance even when there is no
                // charge to submit. A second missed level adds only its own
                // outstanding units, preserving the first level's owner.
                if (rising) counters[PENDING] = 0.0
                if (level < previous.lastLevel && (deferOwner || counters[PENDING] > 0)) {
                    val old = counters[PENDING]
                    if (gapUah > old) {
                        val on = if (ownerOn) gapUah - old else 0.0
                        counters[PENDING_ON] = (old * counters[PENDING_ON] + on) / gapUah
                        counters[PENDING] = gapUah
                    }
                }
                0
            }
            changedSource || switchedWhilePending || counters[FULL] == 0.0 || !active && !powered ||
                charge == null -> -1
            else -> advance(previous, next, charge, reading.calibratedUa,
                if (!delayed) -1.0 else if (ownerOn) 1.0 else 0.0).also { rejected = it < 0 }
        }
        if (edge && !simultaneous || result < 0 || batch?.remaining == 0.0) batch = null
        if (moved && result >= 0) lastMovement = elapsed
        val points = counters[0] + counters[1]
        if (points >= .5 || counters[PENDING] > 0) {
            candidateCorrection = 0f
        } else if (firstLevel && (moved || unchanged) && result in 0..1 && points > 0 && !delayed) {
            candidateCorrection = 1f - points.toFloat()
        }
        val visible = when {
            result == 2 && completeWindow && !measured && active && level < previous.lastLevel &&
                previous.lastLevel <= (previous.discharge?.startLevel ?: previous.lastLevel) -> {
                val on = counters[COARSE_ACTIVE].toFloat()
                val drop = previous.lastLevel - level
                next.copy(screenOnDrain = previous.screenOnDrain + on,
                    screenOffDrain = previous.screenOffDrain + (drop - on),
                    discharge = window?.copy(lastOnShare = on / drop))
            }
            result == 1 -> {
                // A split gauge update can look like a fractional first point.
                // Only revoke it if the charge consumed since the drop was
                // too large for the elapsed time. Screen edges do not restart it.
                val correction = counters[FIRST_POINT_CORRECTION]
                val dropAt = unverifiedDropAt
                if (sameLevel && moved && dropAt != null && correction > 0 &&
                    counters[START_LEVEL] - level == 1.0 && points >= .95 &&
                    points - (1.0 - correction) > plausibleStep(elapsed - dropAt)) {
                    firstPointCorrection = 0f
                    counters[FIRST_POINT_CORRECTION] = 0.0
                }
                if (candidateCorrection > 0 && points < .5 && (crossed || confirmsFraction)) {
                    firstPointCorrection = candidateCorrection
                    counters[FIRST_POINT_CORRECTION] = candidateCorrection.toDouble()
                    candidateCorrection = 0f
                }
                next.copy(screenOnDrain = baseOn + counters[0].toFloat(),
                    screenOffDrain = baseOff + counters[1].toFloat())
            }
            result == 0 && (holdFraction || rounded && (charge == null || holdDrop)) ->
                next.copy(screenOnDrain = previous.screenOnDrain, screenOffDrain = previous.screenOffDrain)
            measured && level < previous.lastLevel -> remainder(prior, next, ownerOn)
            else -> next
        }
        if (!active) return reset(visible, null)
        if (result == 1) {
            measured = true
            // The first settled reading can arrive several ticks after
            // the level. Later consumption at this level is not a new point.
            if (moved && settledLevel != level) {
                counters[CHARGE_PER_LEVEL] = chargePerLevel(levelLoss, points)
                settledLevel = level
            }
        } else if (!sameLevel) {
            measured = false
            completeWindow = charge != null && counters[LAST_CHARGE] == charge.toDouble() && counters[PENDING] == 0.0
        }
        if (result < 0) {
            candidateCorrection = 0f
            measured = false
            source = null
            counters.fill(0.0)
            if (reading != null) start(visible, reading, complete = !sameLevel)
        }
        return visible
    }
}
