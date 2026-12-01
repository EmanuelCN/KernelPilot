package io.github.kernelpilot.ui.screens

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.recording.MILLI_NS
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingStore
import io.github.kernelpilot.monitor.recording.RecordingSummary
import io.github.kernelpilot.monitor.recording.recordingClockSteps
import io.github.kernelpilot.ui.components.ChartLine
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartUnit
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.LineChart
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToLong

private enum class AnalysisPage(val label: Int) {
    SUMMARY(R.string.recording_summary_tab),
    FRAMES(R.string.recording_frames_tab),
    HARDWARE(R.string.recording_hardware_tab),
    POWER(R.string.recording_power_tab),
}

private val temperatureSensors = listOf("CPU" to "cpu", "GPU" to "gpu", "Battery" to "battery")

@Composable
internal fun PerformanceResultScreen(id: Long) {
    val history = recordingHistory()
    val session = history?.firstOrNull { it.id == id }
    val pages = AnalysisPage.entries
    val pager = rememberPagerState { pages.size }
    SubmenuScaffold { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding() + Space.s)) {
            SubmenuHeading("Recording results")
            if (session != null) ExpressiveTabs(pager, pages.map { it.label })
            if (session == null) Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = padding.calculateBottomPadding())) {
                if (history == null) Loading(Modifier.fillMaxSize()) else RecordingNote("This recording is unavailable.")
            } else {
                val store = graph.recorder.store
                val clusterIds = remember(session.id) {
                    session.averages.keys.filter { it.startsWith("freq.cluster.") }.map { it.substringAfter("freq.cluster.") }
                        .sortedBy { it.substringBefore(',').toIntOrNull() }
                }
                val fallbackClusterNames = remember(clusterIds) {
                    clusterIds.mapIndexed { index, id -> id to "Cluster ${index + 1}" }.toMap()
                }
                val clusterNames by produceState(fallbackClusterNames + session.cpuClusterNames, session.id) {
                    if (clusterIds.isNotEmpty() && session.cpuClusterNames.isEmpty()) {
                        val local = graph.topology().clusters.associate { it.cpus.joinToString(",") to it.name }
                        value = fallbackClusterNames + local
                    }
                }
                val hardwareSelected = pager.targetPage == AnalysisPage.HARDWARE.ordinal
                val clockKeys = remember(session.id) { session.averages.keys.filter { it.startsWith("freq.") && it != "freq.cpu" }.toSet() }
                val clockSteps by produceState(session.clockStepsKhz, session.id, hardwareSelected) {
                    if (hardwareSelected && !value.keys.containsAll(clockKeys)) {
                        value = withContext(Dispatchers.IO) {
                            val cpu = if (clockKeys.any { it.startsWith("freq.cluster.") && it !in session.clockStepsKhz }) graph.topology() else null
                            val gpu = if (clockKeys.any { it.startsWith("freq.gpu") && it !in session.clockStepsKhz }) graph.monitor.gpuNodes() else null
                            val bus = if (clockKeys.any {
                                (it == "freq.memory" || it.startsWith("freq.bus.")) && it !in session.clockStepsKhz
                            }) graph.monitor.busNodes() else null
                            recordingClockSteps(cpu, gpu, bus) + session.clockStepsKhz
                        }
                    }
                }
                var zoom by rememberSaveable { mutableStateOf(false) }
                var seek by rememberSaveable { mutableFloatStateOf(0f) }
                var applied by rememberSaveable { mutableFloatStateOf(0f) }
                val duration = (session.durationNs / MILLI_NS).coerceAtLeast(1)
                val viewport = if (zoom) minOf(60_000L, duration) else duration
                val start = ((duration - viewport) * applied).roundToLong()
                val range = start..(start + viewport)
                val needsCharts = pager.targetPage != AnalysisPage.SUMMARY.ordinal
                val graphs by produceState<Pair<LongRange, Map<String, Series>>?>(null, session.id, range, needsCharts) {
                    if (needsCharts && value?.first != range) {
                        value = range to withContext(Dispatchers.IO) { store.details(session, range.first, range.last) }
                    }
                }
                // Keep the last complete page in place while the new window is read from disk.
                // The plot and its time axis are swapped together once that read finishes.
                val displayed = graphs
                val data = displayed?.second

                HorizontalPager(pager, Modifier.weight(1f)) { index ->
                    val page = pages[index]
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.m, bottom = padding.calculateBottomPadding() + Space.xl),
                        verticalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        if (page == AnalysisPage.SUMMARY) {
                            item("session") { SessionHeading(session) }
                            item("frame_rate") { FrameRateSummary(session) }
                            item("temperatures") { TemperatureSummary(session) }
                            item("power_summary") { PowerSummary(session) }
                            item("average_clocks") { AverageClocks(session, clusterNames) }
                        } else {
                            if (page == AnalysisPage.POWER) item("power_summary") { PowerSummary(session) }
                            if (duration > 60_000L) item("window") {
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Elapsed time", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                        TextButton(onClick = { zoom = !zoom; applied = if (zoom) seek else 0f }) {
                                            Text(if (zoom) "Full session" else "Zoom to 60 s")
                                        }
                                    }
                                    if (zoom) {
                                        val previewStart = ((duration - viewport) * seek).roundToLong()
                                        Text("${recordingElapsed(previewStart)} to ${recordingElapsed(previewStart + viewport)}",
                                            style = MaterialTheme.typography.bodySmall)
                                        val slider = remember { SliderState(seek) }
                                        Slider(state = slider, onValueChange = { slider.value = it; seek = it },
                                            onValueChangeFinished = { applied = seek })
                                    }
                                }
                            }
                            if (data == null) item("loading_charts") { Loading(Modifier.fillMaxWidth().height(140.dp)) }
                            else {
                                val plots = plotsFor(page, data, clusterNames).filter { plot -> plot.metrics.any { it.first in data } }
                                val noData = when (page) {
                                    AnalysisPage.FRAMES -> "No frame history in this range. FPS history requires full one-second windows."
                                    AnalysisPage.HARDWARE -> "No hardware samples in this range."
                                    AnalysisPage.POWER -> "No discharge readings in this range.".takeIf { session.power.peakWatts != null }
                                    AnalysisPage.SUMMARY -> null
                                }
                                if (plots.isEmpty() && noData != null) item("unavailable") {
                                    Text(noData, style = MaterialTheme.typography.bodyMedium)
                                }
                                plots.forEach { plot ->
                                    item(plot.title) { RecordingPlot(plot, data, displayed.first, session, clockSteps) }
                                }
                            }
                            if (page == AnalysisPage.FRAMES) {
                                item("frame_intervals") { FrameTimeSummary(session) }
                                item("distribution") {
                                    val distribution by produceState<RecordingStore.Distribution?>(null, session.id) {
                                        value = withContext(Dispatchers.IO) { store.distribution(session.id) }
                                    }
                                    distribution?.takeIf { it.counts.any { count -> count > 0 } }?.let { FrameDistribution(it) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionHeading(session: RecordingSummary) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.m),
    ) {
        RecordingIcon(session.target.packageName, 48)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(session.target.label, style = MaterialTheme.typography.headlineSmall)
            Text("${recordingDate(session.createdAt)} · ${recordingElapsed(session.durationNs / MILLI_NS)}",
                style = MaterialTheme.typography.bodyMedium)
            Text(session.device, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            session.end?.takeIf { it != RecordingEnd.SAVED }?.let {
                Text(recordingEndLabel(it), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun FrameRateSummary(session: RecordingSummary) {
    val frames = session.frames
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.primaryContainer) {
        Column(Modifier.fillMaxWidth().padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Column {
                Text("Average FPS", style = MaterialTheme.typography.titleMedium)
                Text(recordingNumber(frames.averageFps), style = MaterialTheme.typography.displayMedium)
            }
            HorizontalDivider(color = colors.onPrimaryContainer.copy(alpha = 0.20f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                MetricValue("1% low", recordingNumber(frames.low1), Modifier.weight(1f))
                MetricValue("0.1% low", recordingNumber(frames.low01), Modifier.weight(1f))
                MetricValue("Min / max FPS", frames.minFps?.let { "$it / ${frames.maxFps}" } ?: "—", Modifier.weight(1.15f))
            }
            if (frames.measuredNs == 0L) {
                Text("No presentation timestamps were available.", style = MaterialTheme.typography.bodySmall)
            } else {
                val coverage = if (session.durationNs > 0) " · ${(100.0 * frames.measuredNs / session.durationNs).toInt()}% time covered" else ""
                Text("${String.format("%,d", frames.count)} frames$coverage", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun TemperatureSummary(session: RecordingSummary) {
    AnalysisPanel("Temperatures") {
        ReadingRow("", "Average", "Peak", header = true)
        temperatureSensors.forEach { (label, key) ->
            ReadingRow(label, recordingMeasure(session.averages["temp.$key"], "°C"), recordingMeasure(session.peaks["temp.$key"], "°C"))
        }
    }
}

@Composable
private fun PowerSummary(session: RecordingSummary) {
    AnalysisPanel("Power usage") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            MetricValue("Average", recordingMeasure(session.power.averageWatts, "W", 2), Modifier.weight(1f))
            MetricValue("Peak", recordingMeasure(session.power.peakWatts, "W", 2), Modifier.weight(1f))
        }
        Text(
            if (session.power.peakWatts == null) "Discharge power is unavailable while charging or when the device provides no reading."
            else "Whole-device power measured during battery discharge.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FrameTimeSummary(session: RecordingSummary) {
    val stats = session.frames
    AnalysisPanel("Frame time statistics") {
        ReadingRow("Median", recordingMeasure(stats.p50Ms, "ms", 2))
        ReadingRow("P95", recordingMeasure(stats.p95Ms, "ms", 2))
        ReadingRow("P99", recordingMeasure(stats.p99Ms, "ms", 2))
        ReadingRow("P99.9", recordingMeasure(stats.p999Ms, "ms", 2))
        HorizontalDivider()
        ReadingRow("Frame-time spread (P95 − median)", frameTimeSpread(stats.spreadMs))
        ReadingRow("Longest interval", recordingMeasure(stats.longestMs, "ms", 2))
        ReadingRow("Long intervals", stats.longFrames?.toString() ?: "—")
        if (stats.longFrames != null && stats.measuredNs > 0) {
            ReadingRow("Long intervals per minute", recordingNumber(stats.longFrames * 60_000_000_000.0 / stats.measuredNs))
            ReadingRow("Combined duration", recordingMeasure(stats.longFrameMs, "ms"))
        }
    }
}

@Composable
private fun AverageClocks(session: RecordingSummary, clusterNames: Map<String, String>) {
    val averages = session.averages
    val clocks = buildList {
        fun addClock(label: String, key: String) { averages[key]?.let { add(label to it) } }
        addClock("CPU average", "freq.cpu")
        val ids = averages.keys.filter { it.startsWith("freq.cluster.") }.map { it.substringAfter("freq.cluster.") }
            .sortedBy { it.substringBefore(',').toIntOrNull() }
        ids.forEachIndexed { index, id ->
            addClock(clusterNames[id] ?: "Cluster ${index + 1}", "freq.cluster.$id")
        }
        addClock("GPU", "freq.gpu")
        addClock("GPU stack", "freq.gpuStack")
        addClock("DDR / MIF", "freq.memory")
        averages.keys.filter { it.startsWith("freq.bus.") }.sorted().forEach { addClock(it.substringAfterLast('.'), it) }
    }
    if (clocks.isNotEmpty()) AnalysisPanel("Average frequencies") {
        clocks.forEach { (label, value) -> ReadingRow(label, recordingMeasure(value / 1000, "MHz", 0)) }
    }
}

@Composable
private fun AnalysisPanel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ReadingRow(label: String, first: String, second: String? = null, header: Boolean = false) {
    val style = if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium
    val color = if (header) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(label, Modifier.weight(if (second == null) 2.25f else 1.3f), color = color, style = style)
        Text(first, Modifier.weight(1f), color = color, style = style, textAlign = TextAlign.End)
        if (second != null) Text(second, Modifier.weight(1f), color = color, style = style, textAlign = TextAlign.End)
    }
}

private fun frameTimeSpread(value: Double?) = recordingMeasure(value, "ms", if ((value ?: 0.0) < 1) 3 else 1)

private data class Plot(val title: String, val unit: ChartUnit, val metrics: List<Pair<String, String>>) {
    constructor(title: String, unit: ChartUnit, vararg metrics: Pair<String, String>) : this(title, unit, metrics.toList())
}

private fun plotsFor(page: AnalysisPage, data: Map<String, Series>, clusterNames: Map<String, String>): List<Plot> = when (page) {
    AnalysisPage.SUMMARY -> emptyList()
    AnalysisPage.FRAMES -> listOf(
        Plot("FPS", ChartUnit.FPS, "fps" to "FPS"),
        Plot("Frame times", ChartUnit.MS, "ft" to "Frame time"),
    )
    AnalysisPage.HARDWARE -> {
        fun labels(prefix: String, names: Map<String, String> = emptyMap()): List<Pair<String, String>> {
            val ids = data.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
            val ordered = if (prefix.endsWith(".cluster.")) ids.sortedBy { it.substringBefore(',').toIntOrNull() } else ids.sorted()
            return ordered.mapIndexed { index, id ->
                "$prefix$id" to (names[id] ?: if (prefix.endsWith(".cluster.")) "Cluster ${index + 1}" else id)
            }
        }
        listOf(
            Plot("Temperatures", ChartUnit.CELSIUS, temperatureSensors.map { (name, key) -> "temp.$key" to name }),
            Plot("CPU clocks", ChartUnit.KHZ, labels("freq.cluster.", clusterNames).ifEmpty { listOf("freq.cpu" to "CPU") }),
            Plot("CPU utilization", ChartUnit.PERCENT, listOf("load.cpu" to "Total") + labels("load.cluster.", clusterNames)),
            Plot("GPU frequency", ChartUnit.KHZ, "freq.gpu" to "Current",
                "freq.gpuFloor" to "Min freq", "freq.gpuCeiling" to "Max freq",
                "freq.gpuThermalCeiling" to "Thermal max freq"),
            Plot("GPU stack frequency", ChartUnit.KHZ, "freq.gpuStack" to "GPU stack"),
            Plot("GPU utilization", ChartUnit.PERCENT, "load.gpu" to "GPU"),
            Plot("Memory usage", ChartUnit.BYTES, "memory.ram" to "RAM", "memory.swap" to "Swap", "memory.zram" to "ZRAM"),
            Plot("DDR / MIF frequency", ChartUnit.KHZ, "freq.memory" to "DDR / MIF"),
            Plot("Interconnect frequencies", ChartUnit.KHZ, labels("freq.bus.")),
            Plot("Memory transfer rate", ChartUnit.MTS, "rate.memory" to "DDR"),
            Plot("Memory bandwidth", ChartUnit.MBPS, "bandwidth.memory" to "DDR"),
            Plot("Cache bandwidth votes", ChartUnit.MBPS, labels("bandwidth.bus.")),
        )
    }
    AnalysisPage.POWER -> listOf(Plot("Power usage over time", ChartUnit.WATTS, "battery.power" to "Power usage"))
}

@Composable
private fun RecordingPlot(
    plot: Plot, data: Map<String, Series>, range: LongRange, session: RecordingSummary, clockSteps: Map<String, List<Long>>,
) {
    val colors = MaterialTheme.colorScheme
    val palette = listOf(colors.primary, AppTheme.ext.success, AppTheme.ext.warning, colors.error, colors.tertiary, colors.outline)
    val reduced = LocalReducedMotion.current
    val peakFps = session.frames.maxFps
    var zoomFrameTimes by rememberSaveable { mutableStateOf(false) }
    val ceiling = if (plot.unit == ChartUnit.MS) with(session.frames) {
        ChartMath.frameTimeZoomCeiling(p50Ms, p95Ms, longestMs)
    } else null
    val activeCeiling = ceiling.takeIf { zoomFrameTimes }
    val peakTemp = if (plot.unit == ChartUnit.CELSIUS) plot.metrics.mapNotNull { (key, _) -> session.peaks[key] }.maxOrNull() else null
    val visibleSeries = remember(plot, data) {
        plot.metrics.mapNotNull { (key, label) -> data[key]?.let { Triple(key, label, it) } }
    }
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(plot.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (plot.unit == ChartUnit.FPS && peakFps != null) {
                    Text("Peak $peakFps FPS", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
            if (ceiling != null) {
                FilterChip(
                    selected = zoomFrameTimes,
                    onClick = { zoomFrameTimes = !zoomFrameTimes },
                    label = { Text("Zoom frame times") },
                )
                if (activeCeiling != null) {
                    Text(
                        "Spikes above ${recordingMeasure(activeCeiling, "ms", 0)} are marked at the top.",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    )
                }
            }
            Crossfade(
                targetState = Triple(range, visibleSeries, activeCeiling),
                modifier = Modifier.fillMaxWidth().height(190.dp),
                animationSpec = if (reduced) MaterialTheme.motionScheme.fastEffectsSpec() else tween(180),
                label = "Recording chart interval",
            ) { (chartRange, series, frameTimeCeiling) ->
                val lines = series.mapIndexed { i, (_, label, points) -> ChartLine(label, palette[i % palette.size]) { points } }
                LineChart(plot.title, lines, plot.unit, chartRange.last - chartRange.first,
                    Modifier.fillMaxSize(), showSummary = false, elapsedRange = chartRange,
                    sessionPeakFps = peakFps, frameTimeBudgets = plot.unit == ChartUnit.MS,
                    frameTimeCeilingMs = frameTimeCeiling,
                    supportedClockSteps = series.flatMap { (key, _, _) -> clockSteps[key].orEmpty() },
                    sessionPeakCelsius = peakTemp)
            }
        }
    }
}

@Composable
private fun FrameDistribution(distribution: RecordingStore.Distribution) {
    val colors = MaterialTheme.colorScheme
    val counts = distribution.counts
    val largest = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text("Frame-time distribution", style = MaterialTheme.typography.titleMedium)
            Text("Number of intervals in each range", style = MaterialTheme.typography.bodySmall)
            counts.forEachIndexed { i, count ->
                val lower = distribution.limits.getOrNull(i - 1)
                val upper = distribution.limits.getOrNull(i)
                val label = when {
                    lower == null -> "≤$upper ms"
                    upper == null -> ">$lower ms"
                    else -> ">$lower–$upper ms"
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(label, Modifier.weight(1.25f), style = MaterialTheme.typography.labelSmall)
                    Canvas(Modifier.weight(2f).height(8.dp)) {
                        val radius = CornerRadius(size.height / 2)
                        drawRoundRect(colors.surfaceContainerHighest, cornerRadius = radius)
                        if (count > 0) drawRoundRect(colors.primary, Offset.Zero, Size(size.width * count / largest, size.height), radius)
                    }
                    Text(count.toString(), Modifier.weight(.8f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
internal fun PerformanceComparisonScreen(first: Long, second: Long) {
    val sessions = recordingHistory()
    val a = sessions?.firstOrNull { it.id == first }
    val b = sessions?.firstOrNull { it.id == second && it.target.packageName == a?.target?.packageName }
    SubmenuScaffold { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter,
                top = padding.calculateTopPadding() + Space.s, bottom = padding.calculateBottomPadding() + Space.m),
            verticalArrangement = Arrangement.spacedBy(Space.m),
        ) {
            item("heading") {
                Column {
                    SubmenuHeading("Compare recordings", horizontalPadding = 0.dp)
                    when {
                        sessions == null -> Loading(Modifier.fillParentMaxHeight(0.75f))
                        a == null || b == null -> RecordingNote("Both recordings must be available for the same app.")
                        else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                            RecordingIcon(a.target.packageName, 44)
                            Text(a.target.label, style = MaterialTheme.typography.headlineSmall)
                        }
                    }
                }
            }
            if (a == null || b == null) return@LazyColumn
            item("sessions") {
                AnalysisPanel("Sessions") {
                    ReadingRow("", "First", "Second", header = true)
                    ReadingRow("Recorded", recordingDate(a.createdAt), recordingDate(b.createdAt))
                    ReadingRow("Duration", recordingElapsed(a.durationNs / MILLI_NS), recordingElapsed(b.durationNs / MILLI_NS))
                    if (a.end != RecordingEnd.SAVED || b.end != RecordingEnd.SAVED) {
                        ReadingRow("Status", a.end?.let(::recordingEndLabel) ?: "—", b.end?.let(::recordingEndLabel) ?: "—")
                    }
                }
            }
            item("frames") {
                AnalysisPanel("Frame performance") {
                    ReadingRow("", "First", "Second", header = true)
                    ReadingRow("Average FPS", recordingNumber(a.frames.averageFps), recordingNumber(b.frames.averageFps))
                    ReadingRow("1% low", recordingNumber(a.frames.low1), recordingNumber(b.frames.low1))
                    ReadingRow("0.1% low", recordingNumber(a.frames.low01), recordingNumber(b.frames.low01))
                    ReadingRow("Frame-time spread", frameTimeSpread(a.frames.spreadMs), frameTimeSpread(b.frames.spreadMs))
                    ReadingRow("Longest interval", recordingMeasure(a.frames.longestMs, "ms"), recordingMeasure(b.frames.longestMs, "ms"))
                }
            }
            item("temperature") {
                AnalysisPanel("Temperatures") {
                    ReadingRow("", "First", "Second", header = true)
                    temperatureSensors.forEach { (label, key) ->
                        ReadingRow("$label average", recordingMeasure(a.averages["temp.$key"], "°C"), recordingMeasure(b.averages["temp.$key"], "°C"))
                        ReadingRow("$label peak", recordingMeasure(a.peaks["temp.$key"], "°C"), recordingMeasure(b.peaks["temp.$key"], "°C"))
                    }
                }
            }
            item("power") {
                AnalysisPanel("Power usage") {
                    ReadingRow("", "First", "Second", header = true)
                    ReadingRow("Average", recordingMeasure(a.power.averageWatts, "W", 2), recordingMeasure(b.power.averageWatts, "W", 2))
                    ReadingRow("Peak", recordingMeasure(a.power.peakWatts, "W", 2), recordingMeasure(b.power.peakWatts, "W", 2))
                }
            }
        }
    }
}

@Composable
private fun MetricValue(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.titleMedium)
        Text(label, style = MaterialTheme.typography.labelMedium)
    }
}
