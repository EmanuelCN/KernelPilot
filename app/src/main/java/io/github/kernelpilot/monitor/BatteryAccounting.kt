package io.github.kernelpilot.monitor

import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.DischargeWindow
import io.github.kernelpilot.data.JsonStore

object BatteryAccounting {
    fun checkpoint(s: BatterySession, nowElapsed: Long, nowUptime: Long, level: Float, screenOn: Boolean,
        powered: Boolean, discharging: Boolean? = !powered, chargeUah: Long? = null): BatterySession {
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
        val awake = (nowUptime - s.lastUptime).coerceIn(0, dt)
        // A late or missed screen-off event cannot turn suspend into screen-on
        // time. Ignore small clock sampling differences while the display is on.
        val asleep = (dt - awake).let { if (s.lastScreenOn && it < 1_000L) 0L else it }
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
        val accounted = s.recordDrain(timed, chargeUah)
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
    val delayed = screenEdge != null && screenEdge - levelSince >= 60_000L &&
        elapsed - screenEdge in 0..BatteryMonitorEvents.intervalMs(true)
    val attributedOn = if (delayed) !screenOn else screenOn
    return if (attributedOn) 1f else 0f
}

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

private fun BatterySession.recordDrain(next: BatterySession, chargeUah: Long?): BatterySession {
    val level = next.lastLevel
    val changed = lastScreenOn != next.lastScreenOn
    val prior = discharge ?: startDischarge(null)
    if (level == lastLevel && !changed) return next.copy(discharge = prior)
    val window = prior.sample(chargeUah, lastScreenOn)
    if (level == lastLevel) {
        // A second switch breaks the single-edge timing estimate.
        val edge = if (window.screenEdge == null) next.lastElapsed else 0L
        return next.copy(discharge = window.copy(screenEdge = edge))
    }

    // Undo gauge rebounds only inside this discharge. Earlier sessions and time
    // spent on external power must never affect the net loss of this stretch.
    val loss = (window.startLevel - level).coerceAtLeast(0f)
    val delta = loss - (window.startLevel - lastLevel).coerceAtLeast(0f)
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
class BatteryTracker(
    private val store: JsonStore<BatterySession>,
    private val clock: () -> Pair<Long, Long>,
) {
    internal var requestSave: suspend () -> Unit = store::flush
    private var lastPersist = Long.MIN_VALUE / 2
    private var tracking = false

    /** Does nothing unless the battery monitor is on: the temperature notification alone keeps no session. */
    suspend fun onTick(batteryEnabled: Boolean, level: Float, screenOn: Boolean, charging: Boolean,
        boundary: Boolean = false, discharging: Boolean? = !charging, time: Pair<Long, Long> = clock(),
        chargeUah: Long? = null) {
        if (!batteryEnabled) {
            if (tracking) requestSave()
            tracking = false
            return
        }
        val (elapsed, uptime) = time
        val previous = store.value
        val persist = !tracking || boundary || elapsed - lastPersist >= PERSIST_MS ||
            previous.lastScreenOn != screenOn || previous.lastPowered != charging ||
            (!charging && previous.lastLevel.toInt() != level.toInt())
        store.update(persist = false) {
            val baseline = if (tracking) it else it.copy(lastElapsed = 0)
            BatteryAccounting.checkpoint(baseline, elapsed, uptime, level, screenOn,
                powered = charging, discharging = discharging, chargeUah = chargeUah)
        }
        tracking = true
        if (persist) {
            requestSave()
            lastPersist = elapsed
        }
    }

    suspend fun reset(level: Float?, screenOn: Boolean, boot: Int, powered: Boolean?, discharging: Boolean? = powered?.not(),
        time: Pair<Long, Long> = clock(), wall: Long = System.currentTimeMillis(), chargeUah: Long? = null) {
        val (elapsed, uptime) = time
        store.update(persist = false) { BatteryAccounting.reset(elapsed, uptime, level, screenOn, boot, powered, discharging, wall, chargeUah) }
        requestSave()
        tracking = level != null
        lastPersist = elapsed
    }

    suspend fun flush() = store.flush()

    companion object { const val PERSIST_MS = 60_000L }
}
