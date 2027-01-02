package io.github.kernelpilot.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.motionFrameRate
import kotlin.math.abs
import kotlin.math.roundToInt

/** One plotted series with its latest timestamped history. */
class ChartLine(val label: String, val color: Color, val dashed: Boolean = false, val data: () -> Series)

internal class ChartReference(val value: Double, val color: Color, val dashed: Boolean = false)

private class AxisMemory { var max: Double? = null }

private data class ChartWindow(val from: Long, val end: Long) {
    val width get() = end - from
}

private class ChartHistory {
    var window: ChartWindow? = null
    var samples: List<Series> = emptyList()
}

/**
 * Time-series line chart with a real value axis and a time axis.
 * - Y: [fixed] range when the metric has natural bounds (0–100 %, 0–max frequency), otherwise
 *   auto-scaled from 0 with hysteresis and a [floor] so idle noise is not blown up.
 * - X: the last [windowMs] of monotonic sample time; gaps (NaN samples, or pauses longer than
 *   2.5× the usual interval) break the line instead of being drawn as zero or bridged.
 * - Touch and drag to inspect a sample. Above the plot: current, min and max over the window
 *   (or a legend with current values when there are several series).
 * [compact] uses fewer labels while keeping the full plotting scale.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun LineChart(
    title: String,
    lines: List<ChartLine>,
    unit: ChartUnit,
    windowMs: Long,
    modifier: Modifier = Modifier,
    fixed: ClosedFloatingPointRange<Double>? = null,
    floor: Double = 0.0,
    compact: Boolean = false,
    frequencyMin: Long? = null,
    frequencyMax: Long? = null,
    frequencyLine: ChartLine? = null,
    showSummary: Boolean = true,
    sampleAnimationMs: Int? = null,
    elapsedRange: LongRange? = null,
    sessionPeakFps: Int? = null,
    frameTimeBudgets: Boolean = false,
    frameTimeCeilingMs: Double? = null,
    supportedClockSteps: List<Long> = emptyList(),
    sessionPeakCelsius: Double? = null,
    sharedCursor: State<Long?>? = null,
    onInspect: ((Long?) -> Unit)? = null,
    plotInteraction: Modifier = Modifier,
    hideLegend: Boolean = false,
    areaFill: Boolean = true,
    reference: ChartReference? = null,
) {
    val ext = AppTheme.ext
    val amoled = LocalThemeAppearance.current == ThemeAppearance.Amoled
    val colors = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant)
    val memory = remember { AxisMemory() }
    var cursorX by remember { mutableStateOf<Float?>(null) }
    val inspectionBounds = remember { FloatArray(2) }
    val allLines = lines + listOfNotNull(frequencyLine)
    fun units(index: Int): ChartUnit = if (index >= lines.size) ChartUnit.KHZ else unit
    val single = allLines.size == 1
    val snapshots = allLines.map { it.data() }
    val window = remember(snapshots, windowMs, elapsedRange) {
        if (elapsedRange != null) return@remember ChartWindow(elapsedRange.first, elapsedRange.last)
        val end = snapshots.maxOfOrNull { it.times.lastOrNull() ?: 0L } ?: 0L
        val oldest = snapshots.mapNotNull { it.times.firstOrNull() }.minOrNull() ?: end - windowMs
        ChartWindow(ChartMath.windowStart(end, oldest, windowMs), end)
    }
    val animate = !LocalReducedMotion.current
    val history = remember(windowMs, animate) { ChartHistory() }
    val previous = remember(window, history) {
        history.window?.takeIf { old ->
            elapsedRange == null && animate && window.end - old.end in 1..windowMs / 4 &&
                snapshots.any { ChartMath.canScrollFrom(it, old.end) }
        }
    }
    val previousSamples = remember(window, history) { history.samples }
    SideEffect {
        history.window = window
        history.samples = snapshots
    }
    val scroll = if (previous != null) remember(window, previous) { Animatable(0f) } else null
    val inspecting = remember(sharedCursor) {
        computedStateOf { cursorX != null || sharedCursor?.value != null }
    }.value
    if (previous != null && scroll != null) LaunchedEffect(scroll, inspecting, sampleAnimationMs) {
        if (inspecting) scroll.snapTo(1f)
        else {
            val naturalDuration = (window.end - previous.end).coerceAtMost(600L).toInt() * 3 / 4
            val duration = naturalDuration.coerceAtMost(sampleAnimationMs ?: naturalDuration)
            scroll.animateTo(1f, tween(duration, easing = LinearEasing))
        }
    }
    val summaries = remember(snapshots, lines.size, unit, showSummary) {
        snapshots.mapIndexed { i, series ->
            if (showSummary) stats(series, units(i)) else ChartMath.format(units(i), series.lastValue())
        }
    }
    val summary = allLines.indices.joinToString("; ") { "${allLines[it].label} ${summaries[it]}" }

    Column(modifier) {
        if (!hideLegend && !compact && (!single || showSummary)) {
            if (single) {
                Text(summaries[0], style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = Space.xs, bottom = Space.xs))
            } else {
                FlowRow(Modifier.padding(start = Space.xs, bottom = Space.xs), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                    allLines.forEachIndexed { i, l ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Canvas(Modifier.width(18.dp).height(10.dp)) {
                                drawLine(l.color, Offset(0f, center.y), Offset(size.width, center.y),
                                    strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round,
                                    pathEffect = if (l.dashed || i >= lines.size) frequencyDash() else null)
                            }
                            Spacer(Modifier.width(Space.xs))
                            val label = if (showSummary) "${l.label} ${ChartMath.format(units(i), snapshots[i].lastValue())}" else l.label
                            Text(label, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Spacer(
            Modifier.fillMaxWidth().weight(1f)
                .semantics { contentDescription = "$title. $summary" }
                .then(plotInteraction)
                .then(if (compact) Modifier else Modifier.pointerInput(elapsedRange, onInspect != null) {
                    fun inspect(x: Float?) {
                        if (onInspect == null || elapsedRange == null) cursorX = x
                        else onInspect(x?.let {
                            val fraction = ((it - inspectionBounds[0]) / inspectionBounds[1].coerceAtLeast(1f)).coerceIn(0f, 1f)
                            elapsedRange.first + (fraction * (elapsedRange.last - elapsedRange.first)).toLong()
                        })
                    }
                    detectDragGesturesAfterLongPress(
                        onDragStart = { inspect(it.x) },
                        onDragEnd = { inspect(null) },
                        onDragCancel = { inspect(null) },
                    ) { change, _ ->
                        inspect(change.position.x)
                        change.consume()
                    }
                })
                .motionFrameRate(inspecting)
                .drawWithCache {
                    val (from, end) = window
                    val width = window.width

                    fun seriesRange(source: List<Series>): Pair<Double, Double> {
                        var min = Double.POSITIVE_INFINITY
                        var max = Double.NEGATIVE_INFINITY
                        source.forEach { series ->
                            for (i in series.times.indices) {
                                val v = series.values[i].toDouble()
                                if (series.times[i] >= from && v.isFinite()) {
                                    min = minOf(min, v)
                                    max = maxOf(max, v)
                                }
                            }
                        }
                        return min to max
                    }

                    val (minimum, maximum) = seriesRange(snapshots.take(lines.size))
                    val range = when (unit) {
                        ChartUnit.KHZ, ChartUnit.KHZ_WHOLE_MHZ ->
                            ChartMath.frequencyRange(frequencyMin, frequencyMax, minimum, maximum)
                        ChartUnit.PERCENT -> 0.0..100.0
                        else -> fixed ?: (0.0..ChartMath.autoMax(unit, maximum.takeIf { it.isFinite() } ?: 0.0,
                            memory.max.takeIf { elapsedRange == null }, floor.coerceAtLeast(1.0)).also { memory.max = it })
                    }
                    val recordedClockAxis = if (unit == ChartUnit.KHZ && supportedClockSteps.isNotEmpty()) {
                        ChartMath.clockStepAxis(supportedClockSteps, minimum, maximum)
                    } else null
                    val axis = recordedClockAxis ?: when {
                        unit == ChartUnit.FPS && elapsedRange != null -> ChartMath.fpsAxis(sessionPeakFps?.toDouble() ?: maximum)
                        frameTimeBudgets -> ChartMath.frameBudgetAxis(maximum, frameTimeCeilingMs)
                        unit == ChartUnit.CELSIUS && elapsedRange != null -> ChartMath.temperatureAxis(minimum, maximum, sessionPeakCelsius)
                        else -> ChartMath.axis(unit, range.start, range.endInclusive)
                    }
                    val clockAxis = if (frequencyLine == null) null else {
                        val (lo, hi) = seriesRange(listOf(snapshots.last()))
                        val span = ChartMath.frequencyRange(frequencyMin, frequencyMax, lo, hi)
                        ChartMath.axis(ChartUnit.KHZ, span.start, span.endInclusive)
                    }

                    val labelHeight = measurer.measure("0", labelStyle).size.height
                    val bottom = if (compact) 3.dp.toPx() else labelHeight * 1.5f + 4.dp.toPx()
                    val top = if (compact) 3.dp.toPx() else labelHeight / 2f + 2.dp.toPx()
                    val h = size.height - bottom - top
                    if (h <= 0) return@drawWithCache onDrawBehind {}
                    val budgetLabels = if (frameTimeBudgets) {
                        ChartMath.frameBudgetLabels(axis, (axis.max - axis.min) * (labelHeight + 2.dp.toPx()) / h)
                    } else null
                    val yLabels = axis.ticks.mapIndexed { index, tick ->
                        val simplifiedPercent = unit == ChartUnit.PERCENT && axis.ticks.size == 5 && index % 2 != 0
                        val labeled = !compact && !simplifiedPercent && (budgetLabels?.contains(tick) ?: true)
                        val label = if (labeled) measurer.measure(ChartMath.label(axis, tick), labelStyle) else null
                        tick to label
                    }
                    val clockStyle = labelStyle.copy(color = frequencyLine?.color ?: labelStyle.color)
                    val clockLabels = if (compact) emptyList() else clockAxis?.let { freq ->
                        freq.ticks.map { it to measurer.measure(ChartMath.label(freq, it), clockStyle) }
                    }.orEmpty()
                    val left = if (compact) 2.dp.toPx() else (yLabels.maxOfOrNull { it.second?.size?.width ?: 0 } ?: 0) + 6.dp.toPx()
                    val rightGutter = if (compact) 3.dp.toPx() else (clockLabels.maxOfOrNull { it.second.size.width } ?: 0) + 4.dp.toPx()
                    val w = size.width - left - rightGutter
                    if (w <= 0) return@drawWithCache onDrawBehind {}
                    inspectionBounds[0] = left
                    inspectionBounds[1] = w

                    fun y(value: Double, scale: Axis) = top + h - ((value - scale.min) / (scale.max - scale.min) * h).toFloat()
                    fun yFor(index: Int, value: Double): Float {
                        val visible = frameTimeCeilingMs?.let { value.coerceAtMost(it) } ?: value
                        return y(visible, if (index >= lines.size && clockAxis != null) clockAxis else axis)
                    }
                    fun x(t: Long) = left + (t - from).toFloat() / width * w

                    // Axes stay fixed while the cached paths move through the time window.
                    fun DrawScope.drawAxes() {
                        val minorGrid = ext.chartGrid.copy(alpha = ext.chartGrid.alpha * 0.45f)
                        if (compact) {
                            val midY = top + h / 2f
                            drawLine(
                                minorGrid,
                                Offset(left, midY),
                                Offset(left + w, midY),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
                            )
                            drawLine(
                                minorGrid,
                                Offset(left, top + h),
                                Offset(left + w, top + h),
                                strokeWidth = 1.dp.toPx(),
                            )
                            return
                        }
                        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
                        yLabels.forEachIndexed { index, (v, label) ->
                            if (label == null && unit == ChartUnit.PERCENT && axis.ticks.size == 5) return@forEachIndexed
                            val yy = y(v, axis)
                            drawLine(
                                if (label == null) minorGrid else ext.chartGrid.copy(alpha = ext.chartGrid.alpha * 0.5f),
                                Offset(left, yy),
                                Offset(left + w, yy),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = if (index == 0) null else dash,
                            )
                            if (label != null) {
                                drawText(label, topLeft = Offset(left - label.size.width - 4.dp.toPx(), yy - label.size.height / 2f))
                            }
                        }
                        if (clockAxis != null) clockLabels.forEach { (v, label) ->
                            drawText(label, topLeft = Offset(left + w + 3.dp.toPx(), y(v, clockAxis) - label.size.height / 2f))
                        }
                        timeLabels(width, from.takeIf { elapsedRange != null }).forEach { (frac, label) ->
                            val m = measurer.measure(label, labelStyle)
                            val xx = left + w * frac
                            if (m.size.width <= w / 2f) {
                                drawText(m, topLeft = Offset((xx - m.size.width / 2f).coerceIn(left, left + w - m.size.width), size.height - m.size.height))
                            }
                        }
                    }
                    val axes = obtainGraphicsLayer().apply { record { drawAxes() } }
                    val plotLayer = obtainGraphicsLayer()
                    val plotFrom = minOf(from, previous?.from ?: from)
                    val plotData = snapshots.mapIndexed { i, series ->
                        if (previous != null) ChartMath.keepLeftEdge(series, previousSamples.getOrNull(i)) else series
                    }
                    val fill = lines.singleOrNull()?.takeIf { areaFill }?.let { line ->
                        Brush.verticalGradient(
                            listOf(line.color.copy(alpha = if (amoled) 0.26f else 0.42f),
                                line.color.copy(alpha = if (compact && !amoled) 0.16f else ext.chartFill.alpha)),
                            startY = top, endY = top + h,
                        )
                    }
                    plotLayer.record {
                        plotData.forEachIndexed { i, series ->
                            plot(series, plotFrom, allLines[i].color, fill.takeIf { i == 0 },
                                ::x, { yFor(i, it) }, top + h, dashed = allLines[i].dashed || i >= lines.size)
                            if (frameTimeCeilingMs != null) {
                                val peaks = Path()
                                val r = 3.dp.toPx()
                                for (j in series.times.indices) {
                                    if (series.times[j] < from || series.times[j] > end || series.values[j] <= frameTimeCeilingMs ||
                                        !series.values[j].isFinite()) continue
                                    val px = x(series.times[j])
                                    peaks.moveTo(px, top)
                                    peaks.lineTo(px - r, top + r * 1.6f)
                                    peaks.lineTo(px + r, top + r * 1.6f)
                                    peaks.close()
                                }
                                drawPath(peaks, colors.error)
                            }
                        }
                    }
                    val margin = 3.dp.toPx()
                    val radius = 2.5.dp.toPx()
                    onDrawBehind {
                        drawLayer(axes)
                        val remaining = if (cursorX != null) 0f else 1f - (scroll?.value ?: 1f)
                        val visibleEnd = end - (end - (previous?.end ?: end)) * remaining.toDouble()
                        val leftShift = (from - (previous?.from ?: from)) * remaining
                        val visibleWidth = visibleEnd - from + leftShift
                        clipRect(left, top - margin, left + w + margin, top + h + margin) {
                            reference?.takeIf { it.value in axis.min..axis.max }?.let {
                                val yy = y(it.value, axis)
                                drawLine(it.color, Offset(left, yy), Offset(left + w, yy), strokeWidth = 1.dp.toPx(),
                                    pathEffect = if (it.dashed) frequencyDash() else null)
                            }
                            if (remaining == 0f) drawLayer(plotLayer)
                            else clipRect(right = left + w) {
                                withTransform({
                                    translate(leftShift * w / visibleWidth.toFloat(), 0f)
                                    scale((width / visibleWidth).toFloat(), 1f, Offset(left, top))
                                }) { drawLayer(plotLayer) }
                            }
                            plotData.forEachIndexed { i, series ->
                                val sample = ChartMath.sampleAtOrBefore(series, visibleEnd)
                                if (sample >= 0) {
                                    val value = ChartMath.valueAt(series, sample, visibleEnd)
                                    val time = if (value.isFinite() && ChartMath.continuesAfter(series, sample)) visibleEnd
                                        else series.times[sample].toDouble()
                                    if (value.isFinite()) {
                                        val xx = left + ((time - from + leftShift) / visibleWidth * w).toFloat()
                                        drawCircle(allLines[i].color, radius, Offset(xx, yFor(i, value)))
                                    }
                                }
                            }
                        }
                        val sharedTime = sharedCursor?.value?.takeIf { it in from..end }
                        val cx = sharedTime?.let(::x) ?: cursorX
                        cx?.let { cursor(it.coerceIn(left, left + w), end, width, left, w, top, h, snapshots, allLines,
                            ::units, measurer, labelStyle, ::yFor, colors.surfaceContainerHighest, colors.onSurface,
                            colors.outlineVariant, elapsedRange != null, sharedTime) }
                    }
                },
        )
    }
}

/** "now 34% · min 2% · max 80%" over the series' samples. */
private fun stats(s: Series, unit: ChartUnit): String {
    var lo = Double.NaN; var hi = Double.NaN
    for (i in 0 until s.size) { val v = s.values[i].toDouble(); if (!v.isNaN()) { if (lo.isNaN() || v < lo) lo = v; if (hi.isNaN() || v > hi) hi = v } }
    return "now ${ChartMath.format(unit, s.lastValue())} · min ${ChartMath.format(unit, lo)} · max ${ChartMath.format(unit, hi)}"
}

private fun timeLabels(windowMs: Long, fromMs: Long? = null): List<Pair<Float, String>> {
    if (fromMs != null) return listOf(0f, 0.5f, 1f).map { fraction ->
        fraction to elapsedTime(fromMs + (windowMs * fraction).toLong())
    }
    val sec = (windowMs / 1000).toInt().coerceAtLeast(1)
    fun t(s: Int) = if (s == 0) "now" else if (s % 60 == 0 && s >= 120) "-${s / 60} min" else "-${s}s"
    return listOf(0f to t(sec), 0.5f to t(sec / 2), 1f to t(0))
}

private fun elapsedTime(ms: Long, precise: Boolean = false): String {
    val s = ms / 1000
    val fraction = if (precise) ".${(ms % 1000).toString().padStart(3, '0')}" else ""
    return if (s < 60) "$s${fraction}s" else "${s / 60}:${(s % 60).toString().padStart(2, '0')}$fraction"
}

private fun DrawScope.plot(
    s: Series, from: Long, color: Color, fill: Brush?, x: (Long) -> Float, y: (Double) -> Float,
    baseline: Float, dashed: Boolean,
) {
    if (s.size == 0) return
    val line = Path(); val area = if (fill != null) Path() else null
    var open = false; var startX = 0f; var lastX = 0f; var lastY = 0f; var runLen = 0
    fun closeRun() {
        if (!open) return
        if (runLen == 1) drawCircle(color, 2.5.dp.toPx(), Offset(lastX, lastY))
        if (area != null && runLen > 1) { area.lineTo(lastX, baseline); area.lineTo(startX, baseline); area.close() }
        open = false
    }
    val firstVisible = s.times.binarySearch(from).let { if (it >= 0) it else -it - 1 }
    if (firstVisible >= s.size) return
    // Retain the preceding point so the clip edge keeps the real entrance of a continuous segment.
    val first = if (firstVisible > 0 && !s.breaks[firstVisible]) firstVisible - 1 else firstVisible
    for (i in first until s.size) {
        val t = s.times[i]; val v = s.values[i]
        if (!v.isFinite() || s.breaks[i]) {
            closeRun()
            if (!v.isFinite()) continue
        }
        val px = x(t); val py = y(v.toDouble())
        if (!open) { line.moveTo(px, py); area?.moveTo(px, py); startX = px; open = true; runLen = 0 }
        else { line.lineTo(px, py); area?.lineTo(px, py) }
        lastX = px; lastY = py; runLen++
    }
    closeRun()
    if (fill != null && area != null) drawPath(area, fill)
    val effect = if (dashed) frequencyDash() else null
    drawPath(line, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round, pathEffect = effect))
}

private fun DrawScope.cursor(
    cx: Float, end: Long, windowMs: Long, left: Float, w: Float, top: Float, h: Float, data: List<Series>, lines: List<ChartLine>,
    unit: (Int) -> ChartUnit, measurer: TextMeasurer, style: TextStyle, y: (Int, Double) -> Float, bg: Color, fg: Color,
    border: Color, elapsed: Boolean, requestedTime: Long? = null,
) {
    val t = requestedTime ?: (end - ((left + w - cx) / w * windowMs).toLong())
    val rows = ArrayList<String>()
    var sampleT: Long? = null
    data.forEachIndexed { i, s ->
        val k = s.nearest(t) ?: return@forEachIndexed
        if (s.times[k] !in (end - windowMs)..end) return@forEachIndexed
        sampleT = s.times[k]
        val previous = ChartMath.sampleAtOrBefore(s, t.toDouble())
        val insideRun = previous >= 0 && s.values[previous].isFinite() &&
            (s.times[previous] == t || ChartMath.continuesAfter(s, previous))
        val v = if (requestedTime == null || insideRun) s.values[k].toDouble() else Double.NaN
        if (!v.isNaN()) drawCircle(lines[i].color, 4.dp.toPx(), Offset(left + w - (end - s.times[k]).toFloat() / windowMs * w, y(i, v)))
        val reading = ChartMath.format(unit(i), v)
        val timestamp = if (requestedTime != null && v.isFinite() && s.times[k] != requestedTime)
            " · ${elapsedTime(s.times[k], precise = true)}" else ""
        rows += (if (lines.size > 1) lines[i].label + " " else "") + reading + timestamp
    }
    val st = requestedTime ?: sampleT ?: return
    val lx = left + w - (end - st).toFloat() / windowMs * w
    drawLine(fg.copy(alpha = 0.6f), Offset(lx, top), Offset(lx, top + h), strokeWidth = 1.dp.toPx())
    val ago = ((end - st) / 1000.0).roundToInt()
    val m = measurer.measure((listOf(if (elapsed) elapsedTime(st, precise = true) else if (ago == 0) "now" else "-${ago}s") + rows).joinToString("\n"), style.copy(color = fg))
    val pad = 6.dp.toPx()
    if (m.size.width + pad * 2 > size.width || m.size.height + pad * 2 > h) return
    val bx = (lx + 8.dp.toPx()).let {
        if (it + m.size.width + pad * 2 > left + w) lx - 8.dp.toPx() - m.size.width - pad * 2 else it
    }.coerceIn(0f, size.width - m.size.width - pad * 2)
    val popupSize = Size(m.size.width + pad * 2, m.size.height + pad * 2)
    val corner = androidx.compose.ui.geometry.CornerRadius(8.dp.toPx())
    drawRoundRect(bg, Offset(bx, top), popupSize, corner)
    drawRoundRect(border, Offset(bx, top), popupSize, corner, style = Stroke(1.dp.toPx()))
    drawText(m, topLeft = Offset(bx + pad, top + pad))
}

private fun Series.lastValue(): Double = if (size == 0) Double.NaN else values[size - 1].toDouble()

private fun Series.nearest(t: Long): Int? {
    if (size == 0) return null
    var best = 0
    for (i in 1 until size) if (abs(times[i] - t) < abs(times[best] - t)) best = i
    return best
}

private fun DrawScope.frequencyDash() = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))
