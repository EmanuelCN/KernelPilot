package io.github.kernelpilot.monitor

import android.content.Context
import android.os.BatteryManager
import android.os.SystemClock
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong

/**
 * How BATTERY_PROPERTY_CURRENT_NOW maps onto the fuel gauge's charge units.
 *
 * The property is defined in µA, but some kernels pass a milliamp reading through (OnePlus 12:
 * `current_now` = -1035 while charging at about 1 A), and on dual-cell packs the gauge reports the
 * cell voltage and a cell-equivalent capacity, so its charge counter moves twice as fast as the pack
 * current. The factor that makes the current agree with the counter is learned by
 * [CurrentCalibrator] and stored per installation; with it, current × reported voltage is the
 * battery-side power whatever the cell arrangement. Nothing here is device-specific.
 */
object CurrentScale {
    /** µA, µA on a two-cell pack, mA, mA on a two-cell pack. */
    val CANDIDATES = doubleArrayOf(1.0, 2.0, 1000.0, 2000.0)
    // Earlier versions could persist a kernel pack scale here. Only reuse
    // factors established against Android's cell/voltage reporting domain.
    private const val FILE = "battery_current_scale_android"
    private val TOLERANCE = ln(1.35)

    @Volatile private var cache: Pair<Long, Double?>? = null

    /** The learned factor, re-read at most every 10 s so the UI process follows the monitor's file. */
    fun learned(ctx: Context): Double? {
        val now = SystemClock.elapsedRealtime()
        cache?.let { (at, value) -> if (now - at < 10_000) return value }
        val value = runCatching { File(ctx.filesDir, FILE).readText().trim().toDouble() }.getOrNull()?.takeIf { v -> CANDIDATES.any { it == v } }
        cache = now to value
        return value
    }

    fun save(ctx: Context, factor: Double) {
        runCatching {
            val target = File(ctx.filesDir, FILE)
            val tmp = File(ctx.filesDir, "$FILE.tmp")
            tmp.writeText(factor.toString())
            tmp.renameTo(target)
        }
        cache = SystemClock.elapsedRealtime() to factor
    }

    /**
     * Before the counter has confirmed a factor: µA as documented, except that a charging reading
     * below 20 mA cannot be a real charging current in µA, so it is read as mA.
     */
    fun provisional(raw: Int, status: Int, plugged: Int): Double =
        if (status == BatteryManager.BATTERY_STATUS_CHARGING && plugged > 0 && abs(raw) in 1 until 20_000) 1000.0 else 1.0

    fun apply(raw: Int, factor: Double): Int = (raw * factor).roundToLong().coerceIn(-Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()

    /** The nearest candidate to a measured counter/current ratio, or null when none is close. */
    fun snap(ratio: Double): Double? {
        if (!ratio.isFinite() || ratio <= 0) return null
        val best = CANDIDATES.minBy { abs(ln(ratio / it)) }
        return best.takeIf { abs(ln(ratio / best)) <= TOLERANCE }
    }
}

/**
 * Compares the integral of the raw current with the charge counter's change over one steady
 * charging or discharging stretch: ratio = Δcounter (µAh) / ∫|raw| dt (raw unit · h).
 */
class CurrentCalibrator(
    private val minDurationMs: Long = 120_000,
    private val minChargeUah: Long = 20_000,
) {
    private var state: Int? = null
    private var startAt = 0L
    private var startCounter = 0L
    private var lastAt = 0L
    private var lastRaw = 0
    private var integral = 0.0 // raw unit · ms

    fun offer(elapsedMs: Long, raw: Int?, counterUah: Long?, status: Int, plugged: Int): Double? {
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING && plugged > 0
        val discharging = status == BatteryManager.BATTERY_STATUS_DISCHARGING ||
            status == BatteryManager.BATTERY_STATUS_NOT_CHARGING && plugged == 0
        val key = if (charging) 1 else if (discharging) -1 else 0
        if (raw == null || counterUah == null || key == 0 || key != state || elapsedMs <= lastAt || elapsedMs - lastAt > 120_000) {
            state = key.takeIf { raw != null && counterUah != null && it != 0 }
            startAt = elapsedMs; startCounter = counterUah ?: 0; lastAt = elapsedMs; lastRaw = raw ?: 0; integral = 0.0
            return null
        }
        integral += (abs(lastRaw) + abs(raw)) / 2.0 * (elapsedMs - lastAt)
        lastAt = elapsedMs; lastRaw = raw
        val delta = counterUah - startCounter
        // The counter must move the way the battery is going; a jump the other way is a gauge reset.
        if (key * delta < 0) { startAt = elapsedMs; startCounter = counterUah; integral = 0.0; return null }
        if (elapsedMs - startAt < minDurationMs || abs(delta) < minChargeUah || integral <= 0) return null
        val factor = CurrentScale.snap(abs(delta) / (integral / 3_600_000.0))
        startAt = elapsedMs; startCounter = counterUah; integral = 0.0
        return factor
    }
}

/** Display current follows Android's voltage domain. Only the coarse
 * discharge estimator needs current in the selected counter's units. */
internal class BatteryCurrentCalibration {
    private val display = CurrentCalibrator()
    private var source: String? = null
    private var meter = CurrentCalibrator()
    private var meterScale: Double? = null

    fun sample(gauge: BatteryGauge, raw: Int?, learned: Double?, androidCharge: () -> Long?,
        save: (Double) -> Unit): BatteryGauge {
        val (state, at, reading) = gauge
        val android = reading.source == BatteryGaugeReader.ANDROID
        val reference = when {
            android -> reading.uah
            learned == null && raw != null -> androidCharge()
            else -> null
        }
        val factor = display.offer(at, raw, reference, state.status, state.plugged)
        if (factor != null && factor != learned) save(factor)
        val scale = factor ?: learned
        if (android) {
            // Do not integrate across a missing kernel sample. Its learned
            // factor still belongs to the same node if this was a fallback.
            if (source != null) meter.offer(at, null, null, state.status, state.plugged)
        } else {
            if (source != reading.source) {
                source = reading.source
                meter = CurrentCalibrator()
                meterScale = null
            }
            meter.offer(at, raw, reading.uah, state.status, state.plugged)?.let { meterScale = it }
        }
        if (raw == null) return gauge
        fun current(multiplier: Double) =
            BatteryReader.currentUa(CurrentScale.apply(raw, multiplier), state.status, state.plugged)
        val live = current(scale ?: CurrentScale.provisional(raw, state.status, state.plugged))
        val calibrated = if (android) scale else meterScale
        val discharge = if (!state.powered && calibrated != null) current(calibrated)?.takeIf { it < 0 } else null
        return gauge.copy(reading = if (discharge != null) reading.copy(calibratedUa = discharge) else reading,
            currentUa = live)
    }
}
