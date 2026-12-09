package io.github.kernelpilot.ui.components

import io.github.kernelpilot.monitor.Series
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** What a chart's values mean; picks the axis scale and how numbers read. */
enum class ChartUnit {
    /** 0..100 %, always on a fixed 0–100 % axis. */
    PERCENT,
    /** Frequency in kHz, shown as MHz or GHz. */
    KHZ,
    /** Frequency in kHz, always shown in whole MHz. */
    KHZ_WHOLE_MHZ,
    /** Bytes per second, binary units (KiB/s …), auto-scaled from 0. */
    BYTES_PER_SEC, BYTES,
    /** Bus bandwidth votes in MB/s, auto-scaled from 0. */
    MBPS, MTS,
    FPS, MS, WATTS, CELSIUS,
}

/** Axis range and ticks in data units, plus the divisor/suffix the labels use. */
data class Axis(
    val min: Double, val max: Double, val ticks: List<Double>, val divisor: Double, val suffix: String, val decimals: Int,
    val frameBudgets: Map<Double, Int> = emptyMap(),
)

/**
 * Pure chart math: nice tick steps (1, 2, 2.5, 5 × 10ⁿ), unit selection and auto-scaling with
 * hysteresis. Kept free of Android and Compose so it is unit-tested.
 */
object ChartMath {
    private val mobileRates = listOf(60, 90, 120, 144, 165, 185)
    /** Smallest step from 1, 2, 2.5, 5 × 10ⁿ that splits [span] into at most [maxTicks] intervals. */
    fun niceStep(span: Double, maxTicks: Int): Double {
        if (span <= 0 || !span.isFinite()) return 1.0
        val raw = span / maxTicks
        val mag = 10.0.pow(floor(log10(raw)))
        val norm = raw / mag
        val nice = when { norm <= 1.0 -> 1.0; norm <= 2.0 -> 2.0; norm <= 2.5 -> 2.5; norm <= 5.0 -> 5.0; else -> 10.0 }
        return nice * mag
    }

    fun ticks(min: Double, max: Double, step: Double): List<Double> {
        val out = ArrayList<Double>()
        var i = ceil(min / step - 1e-9)
        while (i * step <= max + step * 1e-9 && out.size < 50) { out += i * step + 0.0; i++ } // + 0.0 turns -0.0 into 0.0 ("-0%")
        return out
    }

    /** Divisor and suffix so values up to [max] read naturally in [unit]. */
    fun scaleFor(unit: ChartUnit, max: Double): Pair<Double, String> = when (unit) {
        ChartUnit.PERCENT -> 1.0 to "%"
        ChartUnit.FPS -> 1.0 to " fps"
        ChartUnit.MS -> 1.0 to " ms"
        ChartUnit.WATTS -> 1.0 to " W"
        ChartUnit.CELSIUS -> 1.0 to " °C"
        ChartUnit.KHZ -> if (max >= 1_000_000) 1_000_000.0 to " GHz" else 1_000.0 to " MHz"
        ChartUnit.KHZ_WHOLE_MHZ -> 1_000.0 to " MHz"
        ChartUnit.MTS -> 1.0 to " MT/s"
        ChartUnit.MBPS -> if (max >= 1024) 1024.0 to " GiB/s" else 1.0 to " MiB/s"
        ChartUnit.BYTES_PER_SEC, ChartUnit.BYTES -> {
            val units = listOf(" B", " KiB", " MiB", " GiB")
            var i = 0; var d = 1.0
            while (i < units.lastIndex && max / d >= 1024) { d *= 1024; i++ }
            d to (units[i] + if (unit == ChartUnit.BYTES_PER_SEC) "/s" else "")
        }
    }

    /** Grow into the requested duration as live samples arrive, preserving real timestamps. */
    fun windowStart(end: Long, oldest: Long, duration: Long): Long {
        val width = duration.coerceAtLeast(1L)
        return oldest.coerceIn(end - width, end - (width / 8).coerceAtLeast(1L))
    }

    /** Retain samples evicted by the ring until the moving left edge passes them. */
    internal fun keepLeftEdge(series: Series, previous: Series?): Series {
        if (previous == null || series.size == 0) return series
        val prefix = previous.times.binarySearch(series.times.first())
        if (prefix <= 0) return series
        val size = prefix + series.size
        val times = previous.times.copyOf(size)
        val values = previous.values.copyOf(size)
        val breaks = previous.breaks.copyOf(size)
        series.times.copyInto(times, prefix)
        series.values.copyInto(values, prefix)
        // A ring snapshot clears its first break. The previous snapshot has the original flag.
        series.breaks.copyInto(breaks, prefix + 1, startIndex = 1)
        return Series(times, values, breaks)
    }

    /** Every continuous finite sample advances the viewport, even at the same height. */
    internal fun canScrollFrom(series: Series, end: Long): Boolean {
        val sample = series.times.binarySearch(end)
        return sample >= 0 && series.values[sample].isFinite() && continuesAfter(series, sample)
    }

    internal fun sampleAtOrBefore(series: Series, time: Double): Int {
        val index = series.times.binarySearch(time.toLong())
        return if (index >= 0) index else -index - 2
    }

    internal fun continuesAfter(series: Series, sample: Int): Boolean =
        sample < series.size - 1 && !series.breaks[sample + 1] && series.values[sample + 1].isFinite()

    internal fun valueAt(series: Series, sample: Int, time: Double): Double {
        val value = series.values[sample].toDouble()
        if (!value.isFinite() || !continuesAfter(series, sample)) return value
        val interval = series.times[sample + 1] - series.times[sample]
        if (interval <= 0) return value
        val fraction = (time - series.times[sample]) / interval
        return value + (series.values[sample + 1] - value) * fraction
    }

    /** Frequency bounds follow configured limits, expanding to include all visible measurements. */
    fun frequencyRange(lower: Long?, upper: Long?, sampleMin: Double, sampleMax: Double): ClosedFloatingPointRange<Double> {
        val min = minOf(lower?.toDouble() ?: Double.POSITIVE_INFINITY, sampleMin.takeIf { it.isFinite() } ?: Double.POSITIVE_INFINITY)
        val max = maxOf(upper?.toDouble() ?: Double.NEGATIVE_INFINITY, sampleMax.takeIf { it.isFinite() } ?: Double.NEGATIVE_INFINITY)
        if (!min.isFinite() && !max.isFinite()) return 0.0..100_000.0
        val lo = if (min.isFinite()) min else max
        val hi = if (max.isFinite()) max else min
        if (lo < hi) return lo..hi
        val padding = maxOf(1000.0, hi * 0.02)
        return (minOf(lo, hi) - padding).coerceAtLeast(0.0)..(maxOf(lo, hi) + padding)
    }

    /**
     * Axis for [lo]..[hi] (data units) in [unit], with nice ticks computed in display units so a
     * byte axis reads 0, 2, 4 MiB/s rather than 0, 2097152.
     */
    fun axis(unit: ChartUnit, lo: Double, hi: Double, maxTicks: Int = 4): Axis {
        val (div, suffix) = scaleFor(unit, max(abs(lo), abs(hi)))
        val step = niceStep((hi - lo) / div, maxTicks)
        val ticks = if (unit == ChartUnit.KHZ || unit == ChartUnit.KHZ_WHOLE_MHZ) {
            if (maxTicks == 1) listOf(lo, hi) else listOf(lo, (lo + hi) / 2, hi)
        } else ticks(lo / div, hi / div, step).map { it * div }
        val decimals = when {
            unit == ChartUnit.KHZ_WHOLE_MHZ -> 0
            unit == ChartUnit.KHZ -> if (div == 1_000_000.0) 3 else if (step < 1) 2 else 0
            step >= 1 -> 0
            step >= 0.1 -> 1
            else -> 2
        }
        return Axis(lo, hi, ticks, div, suffix, decimals)
    }

    /** A session's peak is the upper bound, with standard mobile frame rates as reference marks. */
    internal fun fpsAxis(peak: Double, labelSpacing: Double = 0.07): Axis {
        val max = peak.takeIf { it.isFinite() && it > 0 } ?: 1.0
        val references = if (max < 60) listOf(15, 30, 45) else mobileRates
        val ticks = references.map(Int::toDouble).filter { it <= max }.toMutableList()
        val last = ticks.lastOrNull()
        // Keep the familiar reference label if the maximum is too close to label both.
        if (last == null || max - last >= max * labelSpacing) ticks.add(max)
        return Axis(0.0, max, listOf(0.0) + ticks, 1.0, " fps", 0)
    }

    internal fun frameBudgetAxis(peakMs: Double, ceilingMs: Double? = null): Axis {
        val peak = peakMs.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val max = ceilingMs ?: niceCeil(ChartUnit.MS, maxOf(peak, 1000.0 / mobileRates.last()))
        val base = axis(ChartUnit.MS, 0.0, max)
        val budgets = (mobileRates + 30).associateBy { 1000.0 / it }.filterKeys { it <= max }
        return base.copy(ticks = (base.ticks + budgets.keys).distinct().sorted(), frameBudgets = budgets)
    }

    /** Show a closer view when the longest interval overwhelms the typical frame-time range. */
    internal fun frameTimeZoomCeiling(medianMs: Double?, p95Ms: Double?, longestMs: Double?): Double? {
        val normal = maxOf(1000.0 / 30, (medianMs ?: 0.0) * 3, (p95Ms ?: 0.0) * 2)
        val ceiling = niceCeil(ChartUnit.MS, normal)
        return ceiling.takeIf { longestMs != null && longestMs > it }
    }

    /** Draw all budget lines. Give common rates priority when the labels would collide. */
    internal fun frameBudgetLabels(axis: Axis, minDistance: Double): Set<Double> {
        val labels = linkedSetOf(0.0)
        for (tick in axis.frameBudgets.keys + axis.ticks.reversed()) {
            if (labels.none { abs(it - tick) < minDistance }) labels.add(tick)
        }
        return labels
    }

    /** Pick evenly spaced labels from actual clock steps, keeping measured outliers in view. */
    internal fun clockStepAxis(stepsKhz: List<Long>, low: Double, high: Double): Axis? {
        val steps = stepsKhz.asSequence().filter { it > 0 }.distinct().sorted().map(Long::toDouble).toList()
        if (steps.isEmpty()) return null
        val range = frequencyRange(steps.first().toLong(), steps.last().toLong(), low, high)
        val ticks = if (steps.size <= 5) steps else {
            (0..4).map { index ->
                val target = steps.first() + (steps.last() - steps.first()) * index / 4
                steps.minBy { abs(it - target) }
            }.distinct()
        }
        return axis(ChartUnit.KHZ, range.start, range.endInclusive).copy(ticks = ticks)
    }

    /** The highest gridline is a measured temperature, held across recording zoom windows. */
    internal fun temperatureAxis(sampleMin: Double, sampleMax: Double, sessionPeak: Double?): Axis {
        val end = maxOf(
            sampleMax.takeIf(Double::isFinite) ?: Double.NEGATIVE_INFINITY,
            sessionPeak?.takeIf(Double::isFinite) ?: Double.NEGATIVE_INFINITY,
        ).takeIf(Double::isFinite) ?: 1.0
        val lowest = sampleMin.takeIf(Double::isFinite) ?: end
        val start = floor(minOf(end - 4.0, lowest - 2.0))
        val base = axis(ChartUnit.CELSIUS, start, end)
        val ticks = base.ticks.filter { it < end - (end - start) * .1 } + end
        return base.copy(ticks = ticks, decimals = 1)
    }

    /** Smallest "nice" bound ≥ [v] in display units (so the top gridline is a round number). */
    fun niceCeil(unit: ChartUnit, v: Double): Double {
        val (div, _) = scaleFor(unit, v)
        val step = niceStep(v / div, 4)
        return ceil(v / div / step - 1e-9) * step * div
    }

    /**
     * Upper bound of an auto-scaled axis starting at 0. It grows as soon as data exceed it and
     * shrinks only when the visible data use less than 40 % of it, so the axis does not jump on
     * every sample; [floor] keeps idle noise from filling the chart (no exaggerated tiny changes).
     */
    fun autoMax(unit: ChartUnit, dataMax: Double, previous: Double?, floor: Double): Double {
        val target = niceCeil(unit, max(dataMax, floor))
        if (previous == null || previous <= 0) return target
        return if (target > previous || dataMax < previous * 0.4) target else previous
    }

    fun label(axis: Axis, v: Double): String {
        if (v in axis.frameBudgets) return String.format(Locale.US, "%.1f ms", v)
        val x = v / axis.divisor
        return if (axis.decimals == 0) String.format(Locale.US, "%.0f%s", x, axis.suffix) else String.format(Locale.US, "%.${axis.decimals}f%s", x, axis.suffix)
    }

    /** One value with its natural unit, for current/min/max readouts and the inspection cursor. */
    fun format(unit: ChartUnit, v: Double): String {
        if (v.isNaN()) return "—"
        val (div, suffix) = scaleFor(unit, abs(v))
        val x = v / div
        val decimals = when {
            unit == ChartUnit.KHZ_WHOLE_MHZ -> 0
            unit == ChartUnit.PERCENT -> if (x < 10) 1 else 0
            abs(x) >= 100 -> 0
            abs(x) >= 10 -> 1
            else -> 2
        }
        return String.format(Locale.US, "%.${decimals}f%s", x, suffix)
    }
}
