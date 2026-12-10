package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.recording.MILLI_NS
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingStore
import io.github.kernelpilot.monitor.recording.RecordingSummary
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartUnit
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat

private enum class AnalysisPage(val label: Int) {
    SUMMARY(R.string.recording_summary_tab),
    FRAMES(R.string.recording_frames_tab),
    HARDWARE(R.string.recording_hardware_tab),
    POWER(R.string.recording_power_tab),
}

internal val temperatureSensors = listOf("CPU" to "cpu", "GPU" to "gpu", "Battery" to "battery")

private data class ChartWindow(val range: LongRange, val series: Map<String, Series>)

@Composable
internal fun PerformanceResultScreen(id: Long) {
    val history = recordingHistory()
    val session = history?.firstOrNull { it.id == id }
    val pages = AnalysisPage.entries
    val pager = rememberPagerState { pages.size }
    RecordingScaffold(
        title = "Recording results",
        tabs = { if (session != null) ExpressiveTabs(pager, pages.map { it.label }) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            if (session == null) {
                if (history == null) Loading(Modifier.fillMaxSize()) else RecordingNote("This recording is unavailable.")
                return@Column
            }
            val store = graph.recorder.store
            val duration = ((session.durationNs.coerceAtLeast(1) - 1) / MILLI_NS) + 1
            val timeline = rememberRecordingTimeline(id, duration)
            val fullRange = remember(duration) { 0L..duration }
            val selectedRange = timeline.range
            val overview by produceState(store.cachedOverview(session, 0, duration), id, duration) {
                if (value == null) value = withContext(Dispatchers.IO) { store.overview(session, 0, duration) }
            }
            val fullOverview = overview.takeIf { selectedRange == fullRange }
            val displayedWindow by produceState<ChartWindow?>(null, id, selectedRange, fullOverview) {
                if (value?.range != selectedRange) {
                    val data = if (selectedRange == fullRange) fullOverview else withContext(Dispatchers.IO) {
                        store.overview(session, selectedRange.first, selectedRange.last)
                    }
                    if (data != null) value = ChartWindow(selectedRange, data)
                }
            }
            val shown = displayedWindow ?: overview?.let { ChartWindow(fullRange, it) }
            val overviewSeries = overview?.get("fps") ?: overview?.get("battery.power") ?: overview?.get("load.cpu")
            val allKeys = remember(overview, session) {
                val keys = overview.orEmpty().keys + session.averages.keys
                if (session.frames.p50Ms != null) keys + "ft" else keys
            }
            val clusterNames = remember(allKeys, session.cpuClusterNames) { clusterLabels(allKeys, session.cpuClusterNames) }
            val hardware = remember(allKeys, clusterNames) { hardwarePlots(allKeys, clusterNames) }
            var category by rememberSaveable(id) { mutableStateOf(HardwareCategory.CPU) }
            val currentCategory = category.takeIf { it in hardware } ?: hardware.keys.firstOrNull()
            val active = pager.targetPage == AnalysisPage.FRAMES.ordinal
            val hasFrameTimes = "ft" in allKeys
            val frameTimes by produceState<Pair<LongRange, Series>?>(null, id, selectedRange, active, hasFrameTimes) {
                if (active && hasFrameTimes && value?.first != selectedRange) {
                    val frames = withContext(Dispatchers.IO) { store.frameTimes(session, selectedRange.first, selectedRange.last) }
                    value = selectedRange to frames
                }
            }
            val distribution by produceState<RecordingStore.Distribution?>(null, id, active) {
                if (active && value == null) value = withContext(Dispatchers.IO) { store.distribution(session.id) }
            }
            var targetFps by rememberSaveable(id) { mutableStateOf<Double?>(null) }

            HorizontalPager(pager, Modifier.weight(1f), beyondViewportPageCount = 0) { index ->
                val page = pages[index]
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.m,
                        bottom = padding.calculateBottomPadding() + Space.xl),
                    verticalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    if (page == AnalysisPage.SUMMARY) {
                        item("session") { SessionHeading(session) }
                        item("metrics") { SessionMetrics(session, overview, fullRange) }
                        item("temperature") { TemperatureSummary(session) }
                        item("clocks") { AverageClocks(session, clusterNames) }
                        return@LazyColumn
                    }
                    if (page == AnalysisPage.POWER) item("power") { PowerSummary(session) }
                    if (page == AnalysisPage.HARDWARE && currentCategory != null && hardware.size > 1) {
                        item("categories") {
                            RecordingChoices(hardware.keys.toList(), currentCategory, { it.label },
                                modifier = Modifier.fillMaxWidth(), compact = true) { category = it }
                        }
                    }
                    item("window") { TimelineCard(timeline, overviewSeries, compact = page == AnalysisPage.HARDWARE) }
                    if (page == AnalysisPage.HARDWARE && currentCategory != null) {
                        item("hardware_summary_${currentCategory.name}") {
                            HardwareSummary(currentCategory, session, clusterNames, hardware.getValue(currentCategory))
                        }
                    }
                    val plots = when (page) {
                        AnalysisPage.FRAMES -> framePlots
                        AnalysisPage.HARDWARE -> hardware[currentCategory].orEmpty()
                        AnalysisPage.POWER -> powerPlots
                        AnalysisPage.SUMMARY -> emptyList()
                    }.filter { plot -> plot.metrics.any { it.first in allKeys } }
                    if (shown == null) {
                        item("plot_loading") { Loading(Modifier.fillMaxWidth().height(100.dp)) }
                    } else if (plots.isEmpty()) {
                        item("plot_unavailable") {
                            RecordingSurface {
                                Text(when (page) {
                                    AnalysisPage.FRAMES -> "No frame history was recorded."
                                    AnalysisPage.HARDWARE -> "No hardware samples were recorded."
                                    else -> "No battery discharge samples were recorded."
                                }, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    } else {
                        plots.forEach { plot ->
                            item("plot_${plot.title}") {
                                val readsFrameTimes = plot == framePlots.last()
                                val framesInWindow = frameTimes?.second
                                val plotRange = if (readsFrameTimes) frameTimes?.first ?: shown.range else shown.range
                                val series = if (readsFrameTimes) remember(framesInWindow) {
                                    framesInWindow?.takeIf { data -> data.values.any(Float::isFinite) }
                                        ?.let { mapOf("ft" to it) }.orEmpty()
                                } else shown.series
                                RecordingPlot(plot, series, plotRange, session, clusterNames, timeline,
                                    targetFps, onTargetFps = { targetFps = it },
                                    loading = plotRange != selectedRange || (readsFrameTimes && framesInWindow == null))
                            }
                        }
                    }
                    if (page == AnalysisPage.FRAMES) {
                        item("percentiles") { FramePercentiles(session) }
                        item("long_intervals") { LongIntervals(session) }
                        distribution?.takeIf { it.counts.any { count -> count > 0 } }?.let {
                            item("distribution") { FrameDistribution(it) }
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
private fun SessionMetrics(session: RecordingSummary, data: Map<String, Series>?, range: LongRange) {
    val frames = session.frames
    RecordingSurface(tonal = true, spacing = Space.m) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            HeadlineMetric("Average FPS", recordingNumber(frames.averageFps), Modifier.weight(1f)) {
                RecordingSparkline(data?.get("fps"), range, Modifier.fillMaxWidth().height(25.dp))
            }
            HeadlineMetric("Average power", recordingMeasure(session.power.averageWatts, "W", 2), Modifier.weight(1f)) {
                RecordingSparkline(data?.get("battery.power"), range, Modifier.fillMaxWidth().height(25.dp))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            RecordingMetric("1% low (P99)", recordingNumber(frames.low1), Modifier.weight(1f))
            RecordingMetric("0.1% low (P99.9)", recordingNumber(frames.low01), Modifier.weight(1f))
            RecordingMetric("Min / max FPS", frames.minFps?.let { "$it / ${frames.maxFps}" } ?: "—", Modifier.weight(1f))
        }
        if (frames.low1 != null || frames.low01 != null) {
            Text("FPS lows are the inverse of the frame-time percentiles.", style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            val coverage = if (session.durationNs > 0) " · ${(100.0 * frames.measuredNs / session.durationNs).toInt()}% coverage" else ""
            val frameNote = if (frames.measuredNs > 0) "${recordingCount(frames.count)} frames$coverage"
                else "Frame data unavailable"
            Text(frameNote, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Text("Peak ${recordingMeasure(session.power.peakWatts, "W", 2)}",
                style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun HeadlineMetric(label: String, value: String, modifier: Modifier = Modifier, detail: @Composable () -> Unit = {}) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(value, style = MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"))
        detail()
    }
}

@Composable
private fun TemperatureSummary(session: RecordingSummary, colored: Boolean = false) {
    val standard = temperatureSensors.map { (label, key) -> "temp.$key" to label }
    val extra = (session.averages.keys + session.peaks.keys).asSequence()
        .filter { it.startsWith("temp.") && standard.none { sensor -> sensor.first == it } }.distinct().sorted()
        .map { it to sensorLabel(it.substringAfter("temp.")) }.toList()
    AnalysisPanel("Temperatures") {
        (standard + extra).chunked(3).forEach { metrics ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                metrics.forEach { (key, label) ->
                    val color = if (colored) recordingSeriesColor(key, emptyMap()) else LocalContentColor.current
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        RecordingMetric(label, recordingMeasure(session.averages[key], "°C"), valueColor = color, large = true)
                        Text("Peak ${recordingMeasure(session.peaks[key], "°C")}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun PowerSummary(session: RecordingSummary) {
    val power = session.power
    RecordingSurface(tonal = true, spacing = Space.m) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            HeadlineMetric("Average power", recordingMeasure(power.averageWatts, "W", 2), Modifier.weight(1f))
            Icon(Icons.Rounded.Bolt, null)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            RecordingMetric("Peak power", recordingMeasure(power.peakWatts, "W", 2), Modifier.weight(1f), large = true)
            val energy = power.joules ?: power.observedJoules
            RecordingMetric(if (power.joules == null && energy != null) "Measured periods" else "Estimated energy",
                energy?.let { "≈${recordingMeasure(it / 3600, "Wh", 3)}" } ?: "—", Modifier.weight(1f), large = true)
        }
        Text("Whole-device battery discharge", style = MaterialTheme.typography.bodySmall)
        if (power.joules == null) {
            Text(if (power.observedJoules != null) "Energy covers ${recordingElapsed(power.observedNs / MILLI_NS)} of valid discharge readings."
                else "Discharge energy is unavailable without consecutive valid readings.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun FramePercentiles(session: RecordingSummary) {
    val frames = session.frames
    AnalysisPanel("Frame-time statistics", "Full session") {
        MetricPairs(listOf(
            "Median" to recordingMeasure(frames.p50Ms, "ms", 2),
            "P95" to recordingMeasure(frames.p95Ms, "ms", 2),
            "P99" to recordingMeasure(frames.p99Ms, "ms", 2),
            "P99.9" to recordingMeasure(frames.p999Ms, "ms", 2),
        ))
    }
}

@Composable
private fun LongIntervals(session: RecordingSummary) {
    val frames = session.frames
    val perMinute = frames.longFrames?.takeIf { frames.measuredNs > 0 }?.let { it * 60_000_000_000.0 / frames.measuredNs }
    AnalysisPanel("Long frame intervals", "Full session") {
        MetricPairs(listOf(
            "Long intervals" to (frames.longFrames?.let(::recordingCount) ?: "—"),
            "Per covered minute" to recordingNumber(perMinute),
            "Longest interval" to recordingMeasure(frames.longestMs, "ms", 2),
            "Combined duration" to recordingMeasure(frames.longFrameMs, "ms"),
        ))
        ReadingRow("Frame-time spread (P95 − median)", frameTimeSpread(frames.spreadMs))
    }
}

@Composable
private fun MetricPairs(values: List<Pair<String, String>>) {
    values.chunked(2).forEach { pair ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m)) {
            pair.forEach { (label, value) -> RecordingMetric(label, value, Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun AverageClocks(session: RecordingSummary, clusterNames: Map<String, String>) {
    fun clockLabel(key: String) = when {
        key == "freq.cpu" -> "CPU average"
        key == "freq.gpu" -> "GPU"
        key == "freq.gpuStack" -> "GPU stack"
        key == "freq.memory" -> "DDR / MIF"
        key == "freq.ufs" -> "UFS"
        key.startsWith("freq.ufs.") -> "UFS (${key.removePrefix("freq.ufs.")})"
        key.startsWith("freq.bus.") -> busDomainLabel(key.removePrefix("freq.bus."))
        else -> clusterNames[key.substringAfter("freq.cluster.")] ?: sensorLabel(key.substringAfterLast('.'))
    }
    val clocks = remember(session, clusterNames) {
        val keys = listOf("freq.cpu") + clusterNames.keys.map { "freq.cluster.$it" } +
            listOf("freq.gpu", "freq.gpuStack", "freq.memory") +
            session.averages.keys.filter { it.startsWith("freq.bus.") }.sorted() +
            listOf("freq.ufs") + session.averages.keys.filter { it.startsWith("freq.ufs.") }.sorted()
        keys.mapNotNull { key -> session.averages[key]?.let { Triple(key, clockLabel(key), it) } }
    }
    if (clocks.isEmpty()) return
    AnalysisPanel("Average frequencies", "MHz") {
        clocks.forEach { (key, label, value) ->
            val max = session.clockStepsKhz[key]?.maxOrNull()?.toDouble()?.takeIf { it >= value }
                ?: session.peaks[key]?.takeIf { it > 0 && it >= value }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(label, Modifier.weight(1.3f), style = MaterialTheme.typography.bodyMedium)
                val color = MaterialTheme.colorScheme.primary
                val track = MaterialTheme.colorScheme.surfaceContainerHighest
                Canvas(Modifier.weight(1.6f).height(7.dp)) {
                    if (max != null && max > 0) {
                        val radius = CornerRadius(size.height / 2)
                        drawRoundRect(track, cornerRadius = radius)
                        drawRoundRect(color, size = Size((size.width * value / max).toFloat().coerceIn(0f, size.width), size.height),
                            cornerRadius = radius)
                    }
                }
                Text(recordingNumber(value / 1000, 0), Modifier.weight(.65f), style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.End)
            }
        }
    }
}

@Composable
internal fun AnalysisPanel(title: String, trailing: String? = null, content: @Composable ColumnScope.() -> Unit) {
    RecordingSurface {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            trailing?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        content()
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

@Composable
private fun FrameDistribution(distribution: RecordingStore.Distribution) {
    val colors = MaterialTheme.colorScheme
    val counts = distribution.counts
    val largest = counts.maxOrNull()?.coerceAtLeast(1) ?: 1
    val dominant = counts.indexOf(largest)
    val ratio = largest.toDouble() / counts.sum()
    fun label(index: Int): String {
        val lower = distribution.limits.getOrNull(index - 1)
        val upper = distribution.limits.getOrNull(index)
        return when {
            lower == null -> "≤$upper ms"
            upper == null -> ">$lower ms"
            else -> ">$lower–$upper ms"
        }
    }
    AnalysisPanel("Frame-time distribution", "Full session") {
        LinearProgressIndicator(progress = { ratio.toFloat() }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Text("${recordingNumber(ratio * 100, 2)}%", style = MaterialTheme.typography.headlineSmall)
            Text("of intervals in ${label(dominant)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        counts.forEachIndexed { index, count ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text(label(index), Modifier.weight(1.25f), style = MaterialTheme.typography.labelMedium)
                Canvas(Modifier.weight(2f).height(7.dp)) {
                    val radius = CornerRadius(size.height / 2)
                    drawRoundRect(colors.surfaceContainerHighest, cornerRadius = radius)
                    if (count > 0) drawRoundRect(colors.primary, Offset.Zero,
                        Size((size.width * count / largest).coerceAtLeast(1.dp.toPx()), size.height), radius)
                }
                Text(recordingCount(count), Modifier.weight(.8f), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End)
            }
        }
    }
}

private fun recordingCount(value: Long) = NumberFormat.getIntegerInstance().format(value)

internal fun sensorLabel(value: String): String =
    value.replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable
private fun HardwareSummary(
    category: HardwareCategory, session: RecordingSummary, clusters: Map<String, String>, plots: List<RecordingPlotSpec>,
) {
    val average = session.averages
    fun mhz(key: String) = recordingMeasure(average[key]?.div(1_000), "MHz", 0)
    when (category) {
        HardwareCategory.CPU -> AnalysisPanel("Average frequencies", "Full session") {
            val metrics = clusters.map { (id, label) -> "freq.cluster.$id" to label }
                .filter { (key, _) -> key in average }.ifEmpty { listOf("freq.cpu" to "CPU average") }
            metrics.chunked(3).forEach { group ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    group.forEach { (key, label) ->
                        RecordingMetric(label, mhz(key), Modifier.weight(1f), recordingSeriesColor(key, clusters))
                    }
                }
            }
        }
        HardwareCategory.GPU -> AnalysisPanel("GPU frequencies", "Full session") {
            MetricPairs(listOf("Average frequency" to mhz("freq.gpu"), "Thermal limit average" to mhz("freq.gpuThermalCeiling")))
        }
        HardwareCategory.MEMORY -> {
            val readings = plots.filter { it.unit != ChartUnit.BYTES }.flatMap { plot ->
                plot.metrics.mapNotNull { (key, label) -> average[key]?.let { label to ChartMath.format(plot.unit, it) } }
            }
            if (readings.isNotEmpty()) AnalysisPanel("Average memory hardware", "Full session") {
                MetricPairs(readings)
            }
        }
        HardwareCategory.THERMALS -> TemperatureSummary(session, colored = true)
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
                    ReadingRow("1% low (P99)", recordingNumber(a.frames.low1), recordingNumber(b.frames.low1))
                    ReadingRow("0.1% low (P99.9)", recordingNumber(a.frames.low01), recordingNumber(b.frames.low01))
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
