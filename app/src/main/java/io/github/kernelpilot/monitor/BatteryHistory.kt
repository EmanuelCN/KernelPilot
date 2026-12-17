package io.github.kernelpilot.monitor

import androidx.core.util.AtomicFile
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * One point of battery history, recorded by the battery monitor service when something changes.
 * Durations come from the monotonic clocks ([elapsed] includes deep sleep, [uptime] does not);
 * [wall] only places the point on the time axis, so clock changes cannot distort durations.
 */
data class BatterySample(
    val wall: Long,
    val elapsed: Long,
    val uptime: Long,
    val boot: Int,
    val level: Float,
    val screenOn: Boolean,
    val powered: Boolean,
    val charging: Boolean,
    /** Fuel-gauge charge counter (BATTERY_PROPERTY_CHARGE_COUNTER), µAh. Measured, when reported. */
    val chargeUah: Long? = null,
    val currentMa: Int? = null,
    val voltageMv: Int? = null,
    val tempC: Float? = null,
    /** First point after the monitor (re)started: nothing is known about the time before it. */
    val segmentStart: Boolean = false,
    /** A different charge source. Time and level are still continuous. */
    val counterStart: Boolean = false,
) {
    fun encode(): String = buildString {
        val flags = (if (screenOn) 1 else 0) or (if (powered) 2 else 0) or (if (charging) 4 else 0) or
            (if (segmentStart) 8 else 0) or (if (counterStart) 16 else 0)
        append(VERSION).append(',').append(wall).append(',').append(elapsed).append(',').append(uptime).append(',').append(boot)
        append(',').append(Math.round(level * 10)).append(',').append(flags)
        append(',').append(chargeUah ?: "").append(',').append(currentMa ?: "").append(',').append(voltageMv ?: "")
        append(',').append(tempC?.let { Math.round(it * 10) } ?: "")
    }

    companion object {
        /** 2: current normalized by [CurrentScale]. Version 1 stored the raw property, so its current is dropped. */
        private const val VERSION = 2

        /** Null for a torn or foreign line, so a crash mid-append never poisons the history. */
        fun decode(line: String): BatterySample? {
            val f = line.split(',')
            val version = f.getOrNull(0)?.toIntOrNull()
            if (f.size != 11 || version == null || version !in 1..VERSION) return null
            val flags = f[6].toIntOrNull() ?: return null
            val level = f[5].toIntOrNull()?.takeIf { it in 0..1000 } ?: return null
            return BatterySample(
                wall = f[1].toLongOrNull() ?: return null,
                elapsed = f[2].toLongOrNull() ?: return null,
                uptime = f[3].toLongOrNull() ?: return null,
                boot = f[4].toIntOrNull() ?: return null,
                level = level / 10f,
                screenOn = flags and 1 != 0, powered = flags and 2 != 0, charging = flags and 4 != 0,
                segmentStart = flags and 8 != 0, counterStart = flags and 16 != 0,
                chargeUah = f[7].toLongOrNull(), currentMa = f[8].toIntOrNull().takeIf { version >= 2 }, voltageMv = f[9].toIntOrNull(),
                tempC = f[10].toIntOrNull()?.div(10f),
            )
        }
    }
}

/** Collect prompt charge bursts without turning every poll into a history row. */
object BatteryHistoryPolicy {
    const val HEARTBEAT_MS = 15 * 60_000L

    internal fun chargeChanged(last: BatterySample, charge: Long?, elapsed: Long, boundary: Long) =
        !last.powered && charge != null && charge != last.chargeUah &&
            (last.chargeUah == null || elapsed - boundary in 0..2 * BatteryMonitorEvents.intervalMs(true))

    internal fun isBoundary(last: BatterySample?, next: BatterySample) =
        last == null || next.segmentStart || next.counterStart || last.boot != next.boot ||
            next.elapsed < last.elapsed || abs(last.level - next.level) >= 1f || last.screenOn != next.screenOn ||
            last.powered != next.powered || last.charging != next.charging

    fun shouldRecord(last: BatterySample?, next: BatterySample, boundary: Long = last?.elapsed ?: next.elapsed) =
        last == null || isBoundary(last, next) || chargeChanged(last, next.chargeUah, next.elapsed, boundary) ||
            next.elapsed - last.elapsed >= HEARTBEAT_MS
}

/**
 * Append-only history file, written by the battery monitor process and read by the UI. Points are
 * buffered in memory and appended together with the session checkpoint (at state boundaries and
 * at most once a minute otherwise). Lines older than [retentionMs] are dropped once a day.
 */
class BatteryHistoryStore(private val file: File, private val retentionMs: Long = RETENTION_MS) {
    private val pending = ArrayList<BatterySample>()
    private var last: BatterySample? = null
    private var lastPrune = 0L
    private var boundary = 0L

    /** Returns true when the point was kept. */
    @Synchronized
    fun offer(sample: BatterySample): Boolean {
        if (!BatteryHistoryPolicy.shouldRecord(last, sample, boundary)) return false
        if (BatteryHistoryPolicy.isBoundary(last, sample)) boundary = sample.elapsed
        pending += sample
        last = sample
        return true
    }

    @Synchronized
    fun flush(now: Long = System.currentTimeMillis()) {
        if (pending.isNotEmpty()) {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { out ->
                out.write(pending.joinToString("") { it.encode() + "\n" }.encodeToByteArray())
                out.fd.sync()
            }
            pending.clear()
        }
        if (now - lastPrune >= 24 * 3_600_000L) {
            lastPrune = now
            prune(now)
        }
    }

    private fun prune(now: Long) {
        if (!file.exists()) return
        pruneBatteryLog(file) { line -> BatterySample.decode(line)?.let { now - it.wall <= retentionMs } == true }
    }

    companion object {
        const val FILE = "battery_history.csv"
        const val RETENTION_MS = 7 * 24 * 3_600_000L

        fun read(file: File): List<BatterySample> = runCatching {
            file.useLines { lines -> lines.mapNotNull(BatterySample::decode).toList().sortedBy { it.wall } }
        }.getOrDefault(emptyList())
    }
}

/** Keep the old log until the retained lines are durable. A clean log needs no rewrite. */
internal fun pruneBatteryLog(file: File, keep: (String) -> Boolean) {
    if (file.useLines { lines -> lines.all(keep) }) return
    val atomic = AtomicFile(file)
    file.bufferedReader().use { reader ->
        val out = atomic.startWrite()
        try {
            val writer = out.bufferedWriter()
            reader.forEachLine { line ->
                if (keep(line)) {
                    writer.write(line)
                    writer.newLine()
                }
            }
            writer.flush()
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }
}

/** Continuous collection between [start] and [end] (wall time) with one monitor instance and boot. */
data class HistorySegment(val samples: List<BatterySample>) {
    val start get() = samples.first().wall
    val end get() = samples.last().wall
}

/** A run of charging or discharging, possibly crossing collection gaps. */
data class BatteryHistorySession(
    val start: Long, val end: Long, val powered: Boolean, val startLevel: Float, val endLevel: Float,
    val hasGaps: Boolean, val ongoing: Boolean,
    /** Net change in the reported fuel-gauge charge across the complete recorded session. */
    val measuredMah: Double? = null,
    /** This discharge began at 100% or followed a recorded 100% charge. */
    val afterFullCharge: Boolean = false,
)

/**
 * Statistics for a wall-time window, computed only from consecutive points of one segment. A pair
 * of points carries the state of its first point, which holds because every state change is
 * recorded. Levels are framework percentages; [measuredMah] is the fuel gauge's own counter.
 */
data class IntervalStats(
    val from: Long,
    val to: Long,
    val observedMs: Long,
    val screenOnMs: Long,
    val screenOffMs: Long,
    /** CPU awake (uptime advanced) while the screen was off and on battery. */
    val screenOffAwakeMs: Long,
    val chargingMs: Long,
    val dischargingMs: Long,
    val screenOnDrain: Float,
    val screenOffDrain: Float,
    val charged: Float,
    /** Charge counter decrease while discharging, null when the gauge did not report it throughout. */
    val measuredMah: Double?,
    /** [measuredMah] times the sampled battery voltage, an estimate. */
    val estimatedMwh: Double?,
    val gapMs: Long,
    val gaps: Int,
    /** Screen time over every observed moment, charging included (the overview's tiles). */
    val screenOnTotalMs: Long = 0,
    val screenOffTotalMs: Long = 0,
) {
    val screenOffDischargeMs get() = screenOffMs
    val deepSleepMs get() = (screenOffMs - screenOffAwakeMs).coerceAtLeast(0)
    val drained get() = screenOnDrain + screenOffDrain
    val screenOnRate get() = BatteryAccounting.perHour(screenOnDrain, screenOnMs)
    val screenOffRate get() = BatteryAccounting.perHour(screenOffDrain, screenOffMs)
    val averageMa: Double? get() = measuredMah?.takeIf { dischargingMs >= 60_000 }?.let { it / (dischargingMs / 3_600_000.0) }
    val averageMw: Double? get() = estimatedMwh?.takeIf { dischargingMs >= 60_000 }?.let { it / (dischargingMs / 3_600_000.0) }
}

object BatteryHistoryAnalysis {
    /** A rise this large across a gap means a charge happened while nothing was recorded. */
    private const val UNSEEN_CHARGE = 2f

    fun segments(samples: List<BatterySample>): List<HistorySegment> {
        val out = ArrayList<HistorySegment>()
        var current = ArrayList<BatterySample>()
        for (s in samples) {
            val prev = current.lastOrNull()
            val broken = prev == null || s.segmentStart || s.boot != prev.boot || s.elapsed < prev.elapsed ||
                // A wall jump far from the monotonic step is a clock change or a lost reboot.
                abs((s.wall - prev.wall) - (s.elapsed - prev.elapsed)) > 10 * 60_000L
            if (broken && current.isNotEmpty()) {
                out += HistorySegment(current)
                current = ArrayList()
            }
            current += s
        }
        if (current.isNotEmpty()) out += HistorySegment(current)
        return out
    }

    // A level-derived capacity is unreliable near empty. Use the same
    // cumulative drift allowance and capacity range as the native meter.
    private fun BatterySample.mahPerPoint(): Double? {
        val charge = chargeUah ?: return null
        if (level < 10) return null
        return (charge / (1000.0 * level)).takeIf { it in 1.0..500.0 }
    }

    private fun plausibleLoss(measured: Double, level: Double) =
        abs(measured - level) <= 1.25 + .06 * abs(level)

    fun sessions(samples: List<BatterySample>, now: Long = Long.MAX_VALUE): List<BatteryHistorySession> =
        sessionsFromSegments(segments(samples), now)

    internal fun sessionsFromSegments(segments: List<HistorySegment>, now: Long): List<BatteryHistorySession> {
        val out = ArrayList<BatteryHistorySession>()
        var comparable = true
        var reachedFull = false
        fun session(first: BatterySample, last: BatterySample, gaps: Boolean, ongoing: Boolean = false): BatteryHistorySession {
            val startCharge = first.chargeUah?.takeIf { it > 0 }
            val endCharge = last.chargeUah?.takeIf { it > 0 }
            val scale = first.mahPerPoint() ?: last.mahPerPoint()
            val measured = if (comparable && !gaps && last.wall > first.wall && startCharge != null &&
                endCharge != null) {
                ((endCharge - startCharge) / 1000.0).takeIf {
                    first.powered || scale != null && plausibleLoss(it / scale, (last.level - first.level).toDouble())
                }
            } else null
            return BatteryHistorySession(first.wall, last.wall, first.powered, first.level, last.level, gaps, ongoing,
                measured, afterFullCharge = !first.powered && (reachedFull || first.level == 100f))
        }
        var start: BatterySample? = null
        var prev: BatterySample? = null
        var gaps = false
        for ((index, segment) in segments.withIndex()) {
            for ((i, s) in segment.samples.withIndex()) {
                val p = prev
                val first = start
                val gap = index > 0 && i == 0
                if (i > 0 && s.counterStart) comparable = false
                if (p == null || first == null) {
                    start = s
                } else if (s.powered != p.powered) {
                    // The point is recorded at the change, so the old run ends where the new one starts.
                    val end = when {
                        gap -> p
                        s.powered -> s.copy(level = minOf(p.level, s.level),
                            chargeUah = s.chargeUah?.coerceAtMost(p.chargeUah ?: Long.MAX_VALUE))
                        else -> s
                    }
                    out += session(first, end, gaps)
                    // Keep the peak through unplug even if the gauge has already dropped to 99%.
                    if (s.powered) reachedFull = false
                    start = s; gaps = false; comparable = true
                } else if (gap && !s.powered && s.level - p.level >= UNSEEN_CHARGE) {
                    out += session(first, p, gaps)
                    reachedFull = false
                    start = s; gaps = false; comparable = true
                } else if (gap) {
                    gaps = true
                }
                if (s.powered && s.level == 100f) reachedFull = true
                prev = s
            }
        }
        val first = start
        val last = prev
        if (first != null && last != null) {
            out += session(first, last, gaps,
                ongoing = now - last.wall < BatteryHistoryPolicy.HEARTBEAT_MS * 2)
        }
        return out
    }

    fun stats(samples: List<BatterySample>, from: Long, to: Long): IntervalStats =
        statsFromSegments(segments(samples), from, to)

    internal fun statsFromSegments(segments: List<HistorySegment>, from: Long, to: Long): IntervalStats {
        var observed = 0L; var on = 0L; var off = 0L; var offAwake = 0L; var charging = 0L; var discharging = 0L
        var onDrain = 0f; var offDrain = 0f; var charged = 0f
        var mah = 0.0; var mwh = 0.0; var counterMissing = false; var voltageMissing = false
        var gapMs = 0L; var gaps = 0
        var onTotal = 0L; var offTotal = 0L
        var previousEnd: Long? = null
        for (segment in segments) {
            if (segment.end < from || segment.start > to) { previousEnd = segment.end; continue }
            previousEnd?.let { end ->
                val gapStart = maxOf(end, from); val gapEnd = minOf(segment.start, to)
                if (gapEnd > gapStart) { gapMs += gapEnd - gapStart; gaps++ }
            }
            previousEnd = segment.end
            val samples = segment.samples
            // Keep signed changes within each uninterrupted unplugged stretch.
            // A rise above the starting level must also offset a later drop.
            var levelLoss = 0.0
            var activeLoss = 0.0
            var lastDropShare = 0.0
            var chargeLoss = 0.0
            var activeCharge = 0.0
            var lastChargeShare = 0.0
            var pendingCharge = 0.0
            var pendingActive = 0.0
            var counterBase = 0.0
            var signedBase = 0.0
            var activeBase = 0.0
            var betweenLevels = false
            var mahPerPoint = 0.0
            var perLevel = 1.0
            var unsettled = false
            val calibration = LevelCalibration()
            var levelSince = samples.first().elapsed
            var lastMovement = levelSince
            var edge: Long? = null
            var rounded: RoundedBatch? = null
            var energy = 0.0
            // Commit the split for just the comparable readings. A hole
            // invalidates mAh for the selection, but must not undo an
            // earlier split or reset the signed unplugged level balance.
            fun finishCounter() {
                rounded = null
                calibration.reset()
                val loss = levelLoss.coerceAtLeast(0.0) - counterBase
                if (mahPerPoint > 0) {
                    if (plausibleLoss(chargeLoss / mahPerPoint, levelLoss - signedBase)) {
                        if (loss > 0 && betweenLevels && pendingCharge < .0005 && chargeLoss > 0) {
                            activeLoss = activeBase + loss * (activeCharge / chargeLoss)
                        }
                        mah += chargeLoss.coerceAtLeast(0.0)
                        mwh += energy
                    } else counterMissing = true
                }
                counterBase = 0.0
                activeBase = 0.0
                chargeLoss = 0.0
                activeCharge = 0.0
                pendingCharge = 0.0
                pendingActive = 0.0
                betweenLevels = false
                mahPerPoint = 0.0
                perLevel = 1.0
                unsettled = false
                energy = 0.0
            }
            fun finishDischarge() {
                finishCounter()
                val loss = levelLoss.coerceAtLeast(0.0)
                onDrain += activeLoss.toFloat()
                offDrain += (loss - activeLoss).toFloat()
                levelLoss = 0.0
                activeLoss = 0.0
                edge = null
            }
            for (i in 1 until samples.size) {
                val a = samples[i - 1]
                val b = samples[i]
                val span = b.wall - a.wall
                val dt = b.elapsed - a.elapsed
                if (span < 0 || dt < 0 || b.wall <= from || a.wall > to) continue
                // Two delivered changes can share a millisecond. Include their gauge delta
                // once, in the interval ending at that instant, even with no elapsed time.
                val f = if (span == 0L) 1.0 else {
                    val clipped = minOf(b.wall, to) - maxOf(a.wall, from)
                    if (clipped <= 0L) continue
                    clipped.toDouble() / span
                }
                val ms = (dt * f).toLong()
                val awake = dt - suspendMs(dt, b.uptime - a.uptime, a.screenOn)
                val awakeMs = (awake * f).toLong()
                val onMs = if (a.screenOn) awakeMs else 0L
                observed += ms
                onTotal += onMs
                offTotal += ms - onMs
                if (a.powered) {
                    charging += ms
                    levelSince = b.elapsed
                    charged += ((b.level - a.level) * f).toFloat().coerceAtLeast(0f)
                    continue
                }
                discharging += ms
                on += onMs
                off += ms - onMs
                offAwake += awakeMs - onMs
                val priorEdge = edge
                val onShare = when {
                    !a.screenOn -> 0.0
                    dt == 0L -> 1.0
                    else -> awake.toDouble() / dt
                }
                // A clipped interval cannot borrow time from before the selection.
                if (a.wall <= from) levelSince = b.elapsed - ms
                val ca = a.chargeUah
                // A plug-in sample may already include some charging.
                val cb = if (b.powered && ca != null) b.chargeUah?.coerceAtMost(ca) else b.chargeUah
                val priorLoss = levelLoss.coerceAtLeast(0.0)
                if (mahPerPoint == 0.0 && !b.counterStart && ca != null && cb != null) {
                    mahPerPoint = a.mahPerPoint() ?: 0.0
                    counterBase = priorLoss
                    signedBase = levelLoss
                    activeBase = activeLoss
                }
                // Check the whole observation before clipping. A narrow
                // selection can make even a gauge reset look like a fine step.
                val step = if (ca != null && cb != null && mahPerPoint > 0)
                    (ca - cb) / (1000.0 * mahPerPoint) else 0.0
                val levelStep = (a.level - b.level).toDouble()
                val comparable = !b.counterStart && ca != null && cb != null && ca in 1..50_000_000 &&
                    cb in 1..50_000_000 && mahPerPoint > 0 && (abs(step) <= 1.25 ||
                        plausibleLoss(step, levelStep) ||
                        plausibleLoss(chargeLoss / mahPerPoint + step, levelLoss - signedBase + levelStep))
                if (!comparable) {
                    counterMissing = true
                    lastMovement = b.elapsed
                    finishCounter()
                }
                if (!b.powered || levelStep > 0) levelLoss += levelStep * f
                val net = levelLoss.coerceAtLeast(0.0)
                val delayed = b.level < a.level && hasRecentEdge(edge, levelSince, b.elapsed)
                val simultaneous = a.screenOn != b.screenOn && b.level < a.level &&
                    hasRecentEdge(b.elapsed, edge ?: levelSince, b.elapsed)
                val stableSince = maxOf(levelSince, lastMovement)
                if (net > priorLoss) lastDropShare = when {
                    simultaneous || !delayed -> onShare
                    a.screenOn -> 0.0
                    else -> 1.0
                }
                if (a.level != b.level) {
                    levelSince = b.elapsed
                    edge = null
                } else if (a.screenOn != b.screenOn) {
                    levelSince = edge ?: levelSince
                    edge = b.elapsed
                }
                activeLoss = (activeLoss + (net - priorLoss) * lastDropShare).coerceIn(0.0, net)
                if (comparable && net < counterBase) {
                    // The reversal has undone part of the split committed
                    // before a hole. Resume from the corrected level balance.
                    finishCounter()
                } else if (comparable) {
                    if (a.level == b.level && step > 0 && step < .95) betweenLevels = true
                    val priorCharge = chargeLoss.coerceAtLeast(0.0)
                    val rate = if (ca >= cb) calibration.observe(levelStep, ca > cb, priorLoss - counterBase,
                        priorCharge / mahPerPoint, pendingCharge / mahPerPoint, perLevel)
                    else {
                        calibration.reset()
                        perLevel
                    }
                    if (rate != perLevel) {
                        perLevel = rate
                        // Remove explained drift before adding the new level's
                        // charge, preserving the active share of any remainder.
                        val remaining = (priorLoss - counterBase) * perLevel * mahPerPoint - priorCharge
                        val retained = if (remaining < .0005) 0.0 else minOf(pendingCharge, remaining)
                        pendingActive *= retained / pendingCharge
                        pendingCharge = retained
                        if (retained == 0.0) unsettled = false
                    }
                    val batch = pendingCharge == 0.0 &&
                        batchedAtEdge(priorEdge, stableSince, b.elapsed, step * f)
                    val outstanding = (net - counterBase) * perLevel * mahPerPoint - priorCharge
                    if (a.level != b.level || cb > ca || rounded?.expired(b.elapsed) == true) rounded = null
                    val changeAt = if (simultaneous) b.elapsed else priorEdge
                    if ((delayed || simultaneous) && ca >= cb && pendingCharge == 0.0 && outstanding > 0 &&
                        outstanding <= .5 * mahPerPoint && stalledAtEdge(changeAt, lastMovement, b.elapsed)) {
                        rounded = RoundedBatch(if (ca == cb) b.elapsed else changeAt ?: b.elapsed,
                            if (simultaneous) a.screenOn else !a.screenOn, outstanding / mahPerPoint)
                    }
                    if (ca != cb) lastMovement = b.elapsed
                    // A level can precede the charge update. Allocate that
                    // part to its original state even after a screen change.
                    if (net - priorLoss > 1 && cb < ca) {
                        // A single record covering several further levels
                        // cannot confirm a burst at the preceding edge.
                        pendingCharge = 0.0
                        pendingActive = 0.0
                    } else if (net > priorLoss && ca >= cb) {
                        // A fine reading within half a point can already
                        // explain the rounded level without a delayed debit.
                        if (outstanding > pendingCharge &&
                            ((delayed || simultaneous) && outstanding - (ca - cb) * f / 1000 > .5 * mahPerPoint ||
                                ca == cb && outstanding >= .95 * perLevel * mahPerPoint)) {
                            pendingActive += lastDropShare * (outstanding - pendingCharge)
                            pendingCharge = outstanding
                        }
                    } else if (net < priorLoss || cb > ca) {
                        pendingCharge = 0.0
                        pendingActive = 0.0
                    }
                    chargeLoss += (ca - cb) / 1000.0 * f
                    val used = chargeLoss.coerceAtLeast(0.0) - priorCharge
                    if (used > 0) {
                        val late = minOf(used, pendingCharge)
                        val lateOn = if (late > 0) late * pendingActive / pendingCharge else 0.0
                        pendingCharge -= late
                        pendingActive -= lateOn
                        val correction = rounded
                        val share = when {
                            correction != null -> {
                                val current = correction.claim(b.elapsed, used / mahPerPoint, onShare)
                                activeCharge += correction.priorOnAdjustment * mahPerPoint
                                current
                            }
                            batch -> if (a.screenOn) 0.0 else 1.0
                            else -> onShare
                        }
                        lastChargeShare = (lateOn + (used - late) * share) / used
                    }
                    if (a.screenOn != b.screenOn && !simultaneous || rounded?.remaining == 0.0) rounded = null
                    activeCharge += lastChargeShare * used
                    activeCharge = activeCharge.coerceIn(0.0, chargeLoss.coerceAtLeast(0.0))
                    if (net != priorLoss) unsettled = true
                    if (unsettled && betweenLevels && used > 0 && pendingCharge < .0005) {
                        perLevel = chargePerLevel(net - counterBase, chargeLoss / mahPerPoint)
                        unsettled = false
                    }
                    val va = a.voltageMv
                    val vb = b.voltageMv
                    val volts = if (va != null && vb != null) (va.toDouble() + vb) / 2 / 1000
                        else (va ?: vb)?.div(1000.0)
                    // Undo a rebound at the average voltage of the charge
                    // already counted. A full reversal leaves zero energy.
                    if (volts == null) voltageMissing = true
                    else if (used < 0) energy *= chargeLoss.coerceAtLeast(0.0) / priorCharge
                    else energy += used * volts
                }
                if (b.powered) finishDischarge()
            }
            finishDischarge()
        }
        val measured = mah.takeIf { !counterMissing && discharging > 0 }
        return IntervalStats(from, to, observed, on, off, offAwake, charging, discharging, onDrain, offDrain, charged,
            measured, mwh.takeIf { measured != null && !voltageMissing }, gapMs, gaps, onTotal, offTotal)
    }

    /** Point nearest to [time] within a segment, for the graph's selection. */
    fun nearest(samples: List<BatterySample>, time: Long): BatterySample? = samples.minByOrNull { abs(it.wall - time) }
}
