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
) {
    fun encode(): String = buildString {
        val flags = (if (screenOn) 1 else 0) or (if (powered) 2 else 0) or (if (charging) 4 else 0) or (if (segmentStart) 8 else 0)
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
                segmentStart = flags and 8 != 0,
                chargeUah = f[7].toLongOrNull(), currentMa = f[8].toIntOrNull().takeIf { version >= 2 }, voltageMv = f[9].toIntOrNull(),
                tempC = f[10].toIntOrNull()?.div(10f),
            )
        }
    }
}

/**
 * Decides which ticks become history. State changes and every whole-percent step are kept; a
 * heartbeat marks continuous collection during long flat stretches. With the screen off the
 * service ticks once a minute at most, so this adds roughly a hundred short lines a day.
 */
object BatteryHistoryPolicy {
    const val HEARTBEAT_MS = 15 * 60_000L

    fun shouldRecord(last: BatterySample?, next: BatterySample): Boolean = last == null || next.segmentStart ||
        last.boot != next.boot || next.elapsed < last.elapsed ||
        abs(last.level - next.level) >= 1f || last.screenOn != next.screenOn ||
        last.powered != next.powered || last.charging != next.charging ||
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

    /** Returns true when the point was kept. */
    @Synchronized
    fun offer(sample: BatterySample): Boolean {
        if (!BatteryHistoryPolicy.shouldRecord(last, sample)) return false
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

    fun sessions(samples: List<BatterySample>, now: Long = Long.MAX_VALUE): List<BatteryHistorySession> =
        sessionsFromSegments(segments(samples), now)

    internal fun sessionsFromSegments(segments: List<HistorySegment>, now: Long): List<BatteryHistorySession> {
        val out = ArrayList<BatteryHistorySession>()
        fun session(first: BatterySample, last: BatterySample, gaps: Boolean, ongoing: Boolean = false): BatteryHistorySession {
            val startCharge = first.chargeUah?.takeIf { it > 0 }
            val endCharge = last.chargeUah?.takeIf { it > 0 }
            val measured = if (!gaps && last.wall > first.wall && startCharge != null && endCharge != null)
                (endCharge - startCharge) / 1000.0 else null
            return BatteryHistorySession(first.wall, last.wall, first.powered, first.level, last.level, gaps, ongoing, measured)
        }
        var start: BatterySample? = null
        var prev: BatterySample? = null
        var gaps = false
        for ((index, segment) in segments.withIndex()) {
            for ((i, s) in segment.samples.withIndex()) {
                val p = prev
                val first = start
                val gap = index > 0 && i == 0
                if (p == null || first == null) {
                    start = s
                } else if (s.powered != p.powered) {
                    // The point is recorded at the change, so the old run ends where the new one starts.
                    val end = if (gap) p else s
                    out += session(first, end, gaps)
                    start = s; gaps = false
                } else if (gap && !s.powered && s.level - p.level >= UNSEEN_CHARGE) {
                    out += session(first, p, gaps)
                    start = s; gaps = false
                } else if (gap) {
                    gaps = true
                }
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
                observed += ms
                if (a.screenOn) onTotal += ms else offTotal += ms
                if (a.powered) {
                    charging += ms
                    charged += ((b.level - a.level) * f).toFloat().coerceAtLeast(0f)
                    continue
                }
                discharging += ms
                val drop = ((a.level - b.level) * f).toFloat().coerceAtLeast(0f)
                if (a.screenOn) { on += ms; onDrain += drop } else {
                    off += ms; offDrain += drop
                    offAwake += ((b.uptime - a.uptime).coerceIn(0, dt) * f).toLong()
                }
                val ca = a.chargeUah; val cb = b.chargeUah
                if (ca == null || cb == null || ca <= 0 || cb <= 0) counterMissing = true else {
                    val used = (ca - cb) / 1000.0 * f
                    mah += used.coerceAtLeast(0.0)
                    val va = a.voltageMv
                    val vb = b.voltageMv
                    val volts = if (va != null && vb != null) (va.toDouble() + vb) / 2 / 1000
                        else (va ?: vb)?.div(1000.0)
                    if (volts == null) voltageMissing = true else mwh += used.coerceAtLeast(0.0) * volts
                }
            }
        }
        val measured = mah.takeIf { !counterMissing && discharging > 0 }
        return IntervalStats(from, to, observed, on, off, offAwake, charging, discharging, onDrain, offDrain, charged,
            measured, mwh.takeIf { measured != null && !voltageMissing }, gapMs, gaps, onTotal, offTotal)
    }

    /** Point nearest to [time] within a segment, for the graph's selection. */
    fun nearest(samples: List<BatterySample>, time: Long): BatterySample? = samples.minByOrNull { abs(it.wall - time) }
}
