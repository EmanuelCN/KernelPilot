package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.recording.RecordingSummary
import io.github.kernelpilot.ui.components.ChartLine
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartReference
import io.github.kernelpilot.ui.components.ChartUnit
import io.github.kernelpilot.ui.components.LineChart
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance

internal enum class HardwareCategory(val label: String) {
    CPU("CPU"), GPU("GPU"), MEMORY("Memory"), THERMALS("Thermals"),
}

internal data class RecordingPlotSpec(val title: String, val unit: ChartUnit, val metrics: List<Pair<String, String>>) {
    constructor(title: String, unit: ChartUnit, vararg metrics: Pair<String, String>) : this(title, unit, metrics.toList())
}

internal val framePlots = listOf(
    RecordingPlotSpec("FPS", ChartUnit.FPS, "fps" to "FPS"),
    RecordingPlotSpec("Frame times", ChartUnit.MS, "ft" to "Frame time"),
)

internal val powerPlots = listOf(RecordingPlotSpec("Power over time", ChartUnit.WATTS, "battery.power" to "Power (W)"))

internal fun clusterLabels(keys: Set<String>, labels: Map<String, String>): Map<String, String> =
    keys.asSequence().filter { it.startsWith("freq.cluster.") || it.startsWith("load.cluster.") }
        .map { it.substringAfter(".cluster.") }.distinct()
        .sortedBy { it.substringBefore(',').toIntOrNull() }
        .mapIndexed { index, id -> id to (labels[id] ?: "Cluster ${index + 1}") }.toMap()

internal fun busDomainLabel(domain: String): String = when (domain) {
    "LLCC" -> "LLCC"
    "L3" -> "L3"
    "L3_1" -> "Secondary L3"
    "INT" -> "Internal bus"
    "CCI" -> "CCI"
    else -> sensorLabel(domain)
}

internal fun hardwarePlots(keys: Set<String>, clusters: Map<String, String>): Map<HardwareCategory, List<RecordingPlotSpec>> {
    fun labels(prefix: String) = keys.filter { it.startsWith(prefix) }.sorted()
        .map { it to sensorLabel(it.removePrefix(prefix)) }
    fun busLabels(prefix: String) = keys.filter { it.startsWith(prefix) }.sorted()
        .map { it to busDomainLabel(it.removePrefix(prefix)) }
    val ufsMetrics = buildList {
        if ("freq.ufs" in keys) add("freq.ufs" to "UFS")
        keys.filter { it.startsWith("freq.ufs.") }.sorted().forEach {
            add(it to "UFS (${it.removePrefix("freq.ufs.")})")
        }
    }
    val temperatures = temperatureSensors.map { (name, key) -> "temp.$key" to name }
    return listOf(
        HardwareCategory.CPU to listOf(
            RecordingPlotSpec("CPU utilization", ChartUnit.PERCENT,
                listOf("load.cpu" to "Total") + clusters.map { (id, name) -> "load.cluster.$id" to name }),
            RecordingPlotSpec("CPU clocks", ChartUnit.KHZ,
                clusters.map { (id, name) -> "freq.cluster.$id" to name }
                    .filter { it.first in keys }.ifEmpty { listOf("freq.cpu" to "CPU") }),
        ),
        HardwareCategory.GPU to listOf(
            RecordingPlotSpec("GPU utilization", ChartUnit.PERCENT, "load.gpu" to "GPU"),
            RecordingPlotSpec("GPU frequency", ChartUnit.KHZ, "freq.gpu" to "Current",
                "freq.gpuFloor" to "Minimum", "freq.gpuCeiling" to "Maximum", "freq.gpuThermalCeiling" to "Thermal max"),
            RecordingPlotSpec("GPU stack frequency", ChartUnit.KHZ, "freq.gpuStack" to "GPU stack"),
        ),
        HardwareCategory.MEMORY to listOf(
            RecordingPlotSpec("Memory usage", ChartUnit.BYTES, "memory.ram" to "RAM", "memory.swap" to "Swap", "memory.zram" to "ZRAM"),
            RecordingPlotSpec("DDR / MIF frequency", ChartUnit.KHZ, "freq.memory" to "DDR / MIF"),
            RecordingPlotSpec("Interconnect frequencies", ChartUnit.KHZ, busLabels("freq.bus.")),
            RecordingPlotSpec("Memory transfer rate", ChartUnit.MTS, "rate.memory" to "DRAM transfer rate"),
            RecordingPlotSpec("Memory bandwidth", ChartUnit.MBPS, "bandwidth.memory" to "DDR bandwidth vote"),
            RecordingPlotSpec("Cache bandwidth votes", ChartUnit.MBPS, busLabels("bandwidth.bus.")),
            RecordingPlotSpec("UFS frequency", ChartUnit.KHZ, ufsMetrics),
        ),
        HardwareCategory.THERMALS to listOf(
            RecordingPlotSpec("Temperatures", ChartUnit.CELSIUS,
                temperatures + labels("temp.").filter { metric -> temperatures.none { it.first == metric.first } }),
        ),
    ).mapNotNull { (category, plots) ->
        val available = plots.map { it.copy(metrics = it.metrics.filter { (key, _) -> key in keys }) }
            .filter { it.metrics.isNotEmpty() }
        available.takeIf { it.isNotEmpty() }?.let { category to it }
    }.toMap()
}

@Composable
internal fun recordingSeriesColor(key: String, clusters: Map<String, String>): Color {
    val colors = MaterialTheme.colorScheme
    val success = AppTheme.ext.success
    val warning = AppTheme.ext.warning
    val accent = AppTheme.ext.chartAlternate
    if (".cluster." in key) {
        val id = key.substringAfter(".cluster.")
        val name = clusters[id].orEmpty().lowercase()
        return when {
            name.startsWith("little") -> colors.primary
            name.startsWith("big") -> success
            name.startsWith("prime") -> warning
            else -> {
                val index = clusters.keys.indexOf(id).coerceAtLeast(0)
                val palette = listOf(colors.primary, success, warning, accent, colors.secondary, colors.error)
                palette[index % palette.size]
            }
        }
    }
    return when (key) {
        "load.cpu", "freq.gpuThermalCeiling" -> colors.error
        "freq.gpuFloor", "memory.swap", "temp.gpu", "freq.bus.LLCC", "bandwidth.bus.LLCC", "freq.bus.INT" -> success
        "freq.gpuCeiling", "memory.zram", "temp.battery", "freq.bus.CCI" -> warning
        "freq.bus.L3_1", "bandwidth.bus.L3_1" -> accent
        else -> if (key.startsWith("temp.") && key != "temp.cpu") accent else colors.primary
    }
}

@Composable
internal fun RecordingPlot(
    plot: RecordingPlotSpec, data: Map<String, Series>, range: LongRange, session: RecordingSummary,
    clusters: Map<String, String>, timeline: RecordingTimeline, targetFps: Double?,
    onTargetFps: (Double?) -> Unit, loading: Boolean,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var hidden by rememberSaveable { mutableStateOf<List<String>>(arrayListOf()) }
    var pacingScale by rememberSaveable { mutableStateOf(false) }
    var targetDialog by rememberSaveable { mutableStateOf(false) }
    val fullSession = range.first == 0L && range.last == timeline.duration
    val seriesColors = plot.metrics.associate { (key, _) -> key to recordingSeriesColor(key, clusters) }
    val amoled = LocalThemeAppearance.current == ThemeAppearance.Amoled
    val lines = remember(plot, data, seriesColors, hidden, amoled) {
        plot.metrics.mapIndexedNotNull { index, (key, label) ->
            data[key]?.takeIf { key !in hidden }?.let { points ->
                ChartLine(label, seriesColors.getValue(key), dashed = amoled && index % 2 == 1) { points }
            }
        }
    }
    val power = plot.unit == ChartUnit.WATTS
    val frameTimes = plot.unit == ChartUnit.MS
    val targetBudget = targetFps?.let { 1000 / it }
    val averageWatts = session.power.averageWatts
    val reference = when {
        frameTimes && targetBudget != null -> ChartReference(targetBudget, AppTheme.ext.success)
        power && averageWatts != null -> ChartReference(averageWatts, AppTheme.ext.warning, dashed = true)
        else -> null
    }
    val clockSteps = remember(plot, session.clockStepsKhz) {
        plot.metrics.map { it.first }.flatMap { session.clockStepsKhz[it].orEmpty() }
    }
    val peakTemp = if (plot.unit == ChartUnit.CELSIUS) plot.metrics.mapNotNull { (key, _) -> session.peaks[key] }.maxOrNull() else null
    val ceiling = if (frameTimes && pacingScale) with(session.frames) {
        ChartMath.niceCeil(ChartUnit.MS, maxOf(1.0, (p50Ms ?: 0.0) * 3, (p95Ms ?: 0.0) * 2, targetBudget ?: 0.0))
    } else null
    RecordingSurface {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(plot.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (frameTimes) {
                RecordingMenu(if (pacingScale) "Frame pacing" else "Fit peaks",
                    listOf("Fit peaks" to false, "Frame pacing" to true)) { pacingScale = it }
            } else if (plot.unit == ChartUnit.FPS && session.frames.maxFps != null && fullSession) {
                Text("Avg ${recordingNumber(session.frames.averageFps)} · Peak ${session.frames.maxFps}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (power && averageWatts != null && fullSession) {
                Text("Avg ${recordingMeasure(averageWatts, "W", 2)}",
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(40.dp)) {
                Icon(if (expanded) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
                    if (expanded) "Collapse ${plot.title}" else "Expand ${plot.title}", Modifier.size(18.dp))
            }
        }
        if (plot.metrics.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                plot.metrics.forEachIndexed { index, (key, label) ->
                    val visible = key !in hidden
                    LegendItem(label, seriesColors.getValue(key), visible = visible, dashed = amoled && index % 2 == 1) {
                        hidden = ArrayList(if (visible) hidden + key else hidden - key)
                    }
                }
            }
        }
        val chartHeight = if (expanded) 290.dp else if (plot.unit == ChartUnit.BYTES) 132.dp else 170.dp
        Box(Modifier.fillMaxWidth().height(chartHeight), contentAlignment = Alignment.CenterStart) {
            if (lines.isNotEmpty()) {
                LineChart(
                    plot.title, lines, plot.unit, range.last - range.first, Modifier.fillMaxSize(),
                    fixed = ceiling?.let { 0.0..it },
                    floor = reference?.value ?: 0.0,
                    showSummary = false, elapsedRange = range, hideLegend = true,
                    sessionPeakFps = session.frames.maxFps, frameTimeCeilingMs = ceiling, supportedClockSteps = clockSteps,
                    sessionPeakCelsius = peakTemp, sharedCursor = timeline.cursor, onInspect = { timeline.cursor.value = it },
                    plotInteraction = if (loading) Modifier else Modifier.recordingPlotGestures(timeline),
                    areaFill = !frameTimes, reference = reference,
                )
            } else if (loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                val hiddenAll = plot.metrics.any { it.first in data }
                Text(if (hiddenAll) "Select a series to show it." else "No samples in this window.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (frameTimes) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (targetBudget != null && reference != null) {
                    LegendItem("${recordingMeasure(targetBudget, "ms", 2)} · ${recordingNumber(targetFps, if (targetFps == targetFps.toInt().toDouble()) 0 else 2)} FPS",
                        reference.color, modifier = Modifier.weight(1f))
                } else Spacer(Modifier.weight(1f))
                TextButton(onClick = { targetDialog = true }) { Text("Target FPS") }
            }
            if (ceiling != null && (session.frames.longestMs ?: 0.0) > ceiling) {
                Text("Triangles mark intervals above ${recordingMeasure(ceiling, "ms", 0)}.",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (power && reference != null && lines.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                LegendItem("Power (W)", seriesColors.getValue("battery.power"))
                LegendItem("Session average", reference.color, dashed = true)
            }
        }
    }
    if (targetDialog) TargetRateDialog(targetFps, onDismiss = { targetDialog = false }) {
        onTargetFps(it)
        targetDialog = false
    }
}

@Composable
private fun LegendItem(
    label: String, color: Color, modifier: Modifier = Modifier,
    visible: Boolean = true, dashed: Boolean = false, onToggle: (() -> Unit)? = null,
) {
    Row(
        modifier.then(if (onToggle == null) Modifier else Modifier
            .heightIn(min = 40.dp).toggleable(visible, role = Role.Checkbox, onValueChange = { onToggle() })),
        horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.width(14.dp).height(7.dp)) {
            drawLine(color.copy(alpha = if (visible) 1f else .38f), Offset(0f, center.y), Offset(size.width, center.y),
                strokeWidth = 2.dp.toPx(), pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx())) else null)
        }
        Text(label, style = MaterialTheme.typography.labelMedium,
            color = if (visible) LocalContentColor.current else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TargetRateDialog(current: Double?, onDismiss: () -> Unit, onSave: (Double?) -> Unit) {
    val input = rememberTextFieldState(current?.toString().orEmpty())
    val rate = input.text.toString().trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it in 1.0..1000.0 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Frame-rate target") },
        text = {
            OutlinedTextField(input, label = { Text("Target FPS") }, lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), supportingText = {
                    Text("Enter a target between 1 and 1000 FPS.")
                })
        },
        confirmButton = { TextButton(onClick = { onSave(rate) }, enabled = rate != null) { Text("Apply") } },
        dismissButton = { TextButton(onClick = { onSave(null) }) { Text("Clear target") } },
    )
}
