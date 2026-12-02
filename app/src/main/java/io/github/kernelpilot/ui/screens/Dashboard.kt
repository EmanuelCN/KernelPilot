package io.github.kernelpilot.ui.screens

import android.content.Context
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import io.github.kernelpilot.monitor.BusSample
import io.github.kernelpilot.monitor.CpuSample
import io.github.kernelpilot.monitor.GpuSample
import io.github.kernelpilot.monitor.SwapKind
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.sharedContainer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.R
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.GlInfo
import io.github.kernelpilot.kernel.PowerSupply
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.revealInitialValue
import io.github.kernelpilot.ui.nav.BatteryMonitor
import io.github.kernelpilot.ui.nav.KernelSection
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Slow-changing dashboard facts, re-read every few seconds while visible. */
data class SystemFacts(
    val governor: String? = null,
    val gl: GlInfo.Strings? = null,
    val kernel: String? = null,
    val wireguard: String? = null,
    val battery: BatteryFacts? = null,
    val uptimeMs: Long? = null,
    val deepSleepMs: Long? = null,
)

data class BatteryFacts(val now: BatteryNow?, val designMah: Int?, val fullMah: Int?)

private suspend fun AppGraph.readFacts(
    ctx: Context, gl: GlInfo.Strings?, batteryPath: String?, designFallback: Int?, version: String?, wireguard: String?,
): SystemFacts = withContext(Dispatchers.IO) {
    val t = topology()
    val bat = batteryPath
    val v = io.readMany(t.clusters.map { "${it.dir}/scaling_governor" } +
        bat?.let { listOf("$it/charge_full_design", "$it/charge_full") }.orEmpty())
    fun mah(raw: String?) = raw?.toLongOrNull()?.let { if (it > 100_000) (it / 1000).toInt() else it.toInt() }?.takeIf { it > 0 }
    val design = mah(v["$bat/charge_full_design"]) ?: designFallback
    val awakeMs = SystemClock.uptimeMillis()
    val uptimeMs = SystemClock.elapsedRealtime()
    SystemFacts(
        governor = t.clusters.mapNotNull { v["${it.dir}/scaling_governor"] }.distinct().joinToString(", ").ifBlank { null },
        gl = gl,
        kernel = version,
        wireguard = wireguard,
        battery = BatteryFacts(BatteryReader.read(ctx), design, mah(v["$bat/charge_full"])),
        uptimeMs = uptimeMs,
        deepSleepMs = uptimeMs - awakeMs,
    )
}

internal fun AppGraph.dashboardFacts(): kotlinx.coroutines.flow.StateFlow<SystemFacts> {
    val graphics = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { GlInfo.get() }
    val fallback = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { powerProfileCapacity(app) }
    val version = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { io.read("/proc/version") }
    val wireguard = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { KernelInfo.wireguard(io) }
    var battery: String? = null
    var batteryRoot = false
    return flow {
        graphics.start()
        while (true) {
            if (battery == null || batteryRoot != priv.isRoot) {
                batteryRoot = priv.isRoot
                battery = PowerSupply.batteryDir(io)
            }
            emit(readFacts(app, if (graphics.isCompleted) graphics.await() else null, battery, fallback.await(), version.await(), wireguard.await()))
            delay(3000)
        }
    }.stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 1500), SystemFacts())
}

/** Design capacity from the framework power profile (works without root); hidden API, so guarded. */
private fun powerProfileCapacity(ctx: Context): Int? = runCatching {
    val c = Class.forName("com.android.internal.os.PowerProfile")
    val p = c.getConstructor(Context::class.java).newInstance(ctx)
    (c.getMethod("getBatteryCapacity").invoke(p) as Double).toInt().takeIf { it > 0 }
}.getOrNull()

// The entry outlives Dashboard's composition. Keep its last samples for the first layout
// on return while letting the shared monitor stop sampling when there are no subscribers.
private class DashboardModel : ViewModel() {
    private fun <T> kotlinx.coroutines.flow.Flow<T>.retainLatest(graphs: SharedFlow<T>) =
        stateIn(viewModelScope, SharingStarted.WhileSubscribed(), graphs.replayCache.lastOrNull())

    private val intervalMs = graph.monitor.intervalMs
    val cpu = graph.monitor.cpuReadings.dashboardState(
        viewModelScope, graph.monitor.cpu.replayCache.lastOrNull(), intervalMs, ::resumeDashboardCpu,
    )
    val gpu = graph.monitor.gpuReadings.dashboardState(
        viewModelScope, graph.monitor.gpu.replayCache.lastOrNull(), intervalMs, ::resumeDashboardGpu,
    )
    val memory = graph.monitor.memoryReadings.retainLatest(graph.monitor.memory)
    val swaps = graph.monitor.swapReadings.retainLatest(graph.monitor.swaps)
    val bus = graph.monitor.busReadings.retainLatest(graph.monitor.bus)
}

@Composable
internal fun gpuMetric(value: String, issue: ReadIssue?): String = when (issue) {
    ReadIssue.PERMISSION -> {
        val root by graph.priv.state.collectAsStateWithLifecycle()
        stringResource(if (root == RootState.GRANTED) R.string.access_denied else R.string.root_required_message)
    }
    ReadIssue.MISSING -> stringResource(R.string.metric_unsupported)
    ReadIssue.INVALID -> stringResource(R.string.invalid_kernel_value)
    ReadIssue.IO -> stringResource(R.string.unavailable)
    ReadIssue.STUCK -> stringResource(R.string.not_responding)
    null -> value
}

/** Shared spacing and typography for Dashboard cards. */
private object DashboardLayout {
    val padding = Space.l
    val cardGap = Space.s
    val groupGap = Space.m
    val columnGap = Space.m
    val rowGap = Space.m
    val labelGap = Space.xxs
    val iconBox = 36.dp
    val icon = 20.dp
    val indicator = 8.dp

    val title: TextStyle
        @Composable get() = MaterialTheme.typography.titleMediumEmphasized
    val label: TextStyle
        @Composable get() = MaterialTheme.typography.labelMedium
    val value: TextStyle
        @Composable get() = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum")
    val meta: TextStyle
        @Composable get() = MaterialTheme.typography.bodySmall
}

@Composable
fun DashboardScreen() {
    val navigate = LocalNavigate.current
    val samples = viewModel { DashboardModel() }
    val root by graph.priv.state.collectAsStateWithLifecycle()
    // Navigation retains visible cards in STARTED while a shared container is moving. Keep
    // their last readings through the handoff and resume telemetry once Dashboard settles.
    val facts = graph.dashboard.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val governor by remember(facts) { derivedStateOf { facts.value.governor } }
    val graphics by remember(facts) { derivedStateOf { facts.value.gl } }
    val batteryFacts by remember(facts) { derivedStateOf { facts.value.battery } }
    val busNodes by produceState(graph.monitor.cachedBusNodes(), root) { value = graph.monitor.busNodes() }
    val interconnect = busNodes?.takeIf { it.hasDashboardDdrReading || it.clocks.isNotEmpty() }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val cpuSettings = KernelSection(KernelPage.CPU)
    val gpuSettings = KernelSection(KernelPage.GPU)
    val memorySettings = KernelSection(KernelPage.MEMORY)
    val ddrSettings = KernelSection(KernelPage.DDR)
    val scheme = MaterialTheme.motionScheme
    val direction = LocalLayoutDirection.current

    ScreenScaffold(modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) { pad ->
        ProvideTextStyle(LocalTextStyle.current.copy(fontFamily = FontFamily.Default)) {
            SearchLazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = list,
                contentPadding = PaddingValues(
                    start = pad.calculateStartPadding(direction) + Space.gutter,
                    end = pad.calculateEndPadding(direction) + Space.gutter,
                    top = pad.calculateTopPadding() + DashboardLayout.cardGap,
                    bottom = pad.calculateBottomPadding() + DashboardLayout.cardGap,
                ),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.cardGap),
            ) {
                if (root != RootState.GRANTED) item("root", contentType = "notice") {
                    val waiting = root == RootState.UNKNOWN || root == RootState.CHECKING
                    Notice(Icons.Rounded.Security, stringResource(when (root) {
                        RootState.DENIED -> R.string.root_denied_banner
                        RootState.UNAVAILABLE -> R.string.root_unavailable_banner
                        RootState.LOST -> R.string.root_lost_banner
                        else -> R.string.root_pending_banner
                    }), modifier = Modifier.animateItem(
                        fadeInSpec = scheme.defaultEffectsSpec(), placementSpec = scheme.defaultSpatialSpec(),
                        fadeOutSpec = scheme.fastEffectsSpec(),
                    )) {
                        if (!waiting) TextButton(onClick = { scope.launch { graph.priv.request() } }) {
                            DashboardText(stringResource(if (root == RootState.LOST) R.string.retry else R.string.grant))
                        }
                    }
                }
                item("cpu", contentType = "dashboard_card") {
                    val cpu by samples.cpu.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    DashboardCard(R.string.cpu, Icons.Rounded.DeveloperBoard, Modifier.sharedContainer(cpuSettings, dashboardCard = true),
                        percentage = cpu?.totalLoad?.let { Format.percent(it) }, endDetail = governor,
                        onClick = { navigate(cpuSettings) }) {
                        CpuReadings(cpu)
                    }
                }
                item("gpu", contentType = "dashboard_card") {
                    val gpu by samples.gpu.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    DashboardCard(R.string.gpu, Icons.Rounded.ViewInAr, Modifier.sharedContainer(gpuSettings, dashboardCard = true),
                        percentage = gpu?.load?.let { Format.percent(it) }, onClick = { navigate(gpuSettings) }) {
                        GpuReadings(gpu, graphics ?: GlInfo.lastKnown())
                    }
                }
                item("mem", contentType = "dashboard_card") {
                    val mem by samples.memory.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val swaps by samples.swaps.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val zram = swaps?.devices?.firstOrNull { it.kind == SwapKind.ZRAM }
                    DashboardCard(R.string.memory, Icons.Rounded.Memory, Modifier.sharedContainer(memorySettings, dashboardCard = true),
                        onClick = { navigate(memorySettings) }) {
                        val ram = MemoryUse(R.string.tab_ram, mem?.totalKb, mem?.let { m -> m.availKb?.let { m.totalKb?.minus(it) } })
                        MemoryReadings(ram, mem == null,
                            zram?.let { MemoryUse(R.string.tab_zram, it.totalKb, it.usedKb) }, swaps == null)
                    }
                }
                if (interconnect != null) item("ddr", contentType = "dashboard_card") {
                    val bus by samples.bus.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val onClick = if (interconnect.cur != null || interconnect.qualcomm.isNotEmpty()) ({ navigate(ddrSettings) }) else null
                    DashboardCard(R.string.memory_interconnect, Icons.Rounded.Layers,
                        modifier = if (onClick != null) Modifier.sharedContainer(ddrSettings, dashboardCard = true) else Modifier,
                        onClick = onClick) {
                        InterconnectReadings(interconnect, bus)
                    }
                }
                item("battery", contentType = "dashboard_card") {
                    val fahrenheit by graph.settings.flow(Settings.batteryFahrenheit).collectAsStateWithLifecycle(Settings.batteryFahrenheit.default)
                    val battery = batteryFacts
                    DashboardCard(R.string.battery, Icons.Rounded.BatteryFull,
                        modifier = Modifier.sharedContainer(BatteryMonitor, dashboardCard = true),
                        headerDetail = battery?.designMah?.let { "$it mAh" },
                        onClick = { navigate(BatteryMonitor) }) {
                        BatteryReadings(battery, fahrenheit)
                    }
                }
                item("system", contentType = "dashboard_card") {
                    DashboardCard(R.string.system, Icons.Rounded.PhoneAndroid) {
                        val system = facts.value
                        RuntimeMetrics(system.uptimeMs, system.deepSleepMs)
                        KernelMetadata(system.kernel, system.wireguard)
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardCard(
    title: Int, icon: ImageVector, modifier: Modifier = Modifier,
    percentage: String? = null, headerDetail: String? = null, endDetail: String? = null,
    onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit,
) {
    val shape = MaterialTheme.shapes.extraLarge
    val colors = MaterialTheme.colorScheme
    val click = if (onClick != null) Modifier.clip(shape).clickable(role = Role.Button, onClick = onClick) else Modifier
    Surface(
        modifier.fillMaxWidth().then(click), shape = shape,
        color = searchCardColor(colors.surfaceContainer),
        contentColor = colors.onSurface,
    ) {
        Column(Modifier.padding(DashboardLayout.padding), verticalArrangement = Arrangement.spacedBy(DashboardLayout.groupGap)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(DashboardLayout.iconBox).clip(MaterialTheme.shapes.medium).background(colors.primaryContainer),
                    contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(DashboardLayout.icon), tint = colors.onPrimaryContainer)
                }
                val titleText = stringResource(title)
                val titleStyle = DashboardLayout.title
                Row(
                    Modifier.weight(1f).padding(horizontal = Space.m),
                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalAlignment = Alignment.CenterVertically) {
                        val titleAlignment = if (percentage == null && headerDetail != null) Modifier.alignByBaseline() else Modifier
                        DashboardText(titleText, Modifier.weight(1f, fill = false).then(titleAlignment).semantics { heading() }, style = titleStyle)
                        if (percentage != null) {
                            val offset = percentageVerticalOffset(titleText, titleStyle)
                            DashboardText(percentage, Modifier.offset(y = offset),
                                style = titleStyle.copy(fontFamily = FontFamily.Default, fontFeatureSettings = "tnum"), color = colors.primary)
                        } else if (headerDetail != null) {
                            // Capacity is supporting detail: smaller, regular weight, secondary color.
                            DashboardText("· $headerDetail", Modifier.weight(1f, fill = false).alignByBaseline(),
                                style = DashboardLayout.value.copy(fontWeight = FontWeight.Normal), color = colors.onSurfaceVariant)
                        }
                    }
                    if (endDetail != null) {
                        DashboardText(endDetail, Modifier.weight(1f), style = DashboardLayout.meta,
                            color = colors.onSurfaceVariant, textAlign = TextAlign.End)
                    }
                }
                if (onClick != null) {
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant)
                }
            }
            content()
        }
    }
}

/** Match the visible centers in the platform font while keeping the header's line height. */
@Composable
private fun percentageVerticalOffset(title: String, style: TextStyle): Dp {
    val density = LocalDensity.current
    return remember(title, style.fontSize, style.fontWeight, density) {
        val weight = style.fontWeight ?: FontWeight.Normal
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = with(density) { style.fontSize.toPx() }
            typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(Typeface.DEFAULT, weight.weight, false)
            } else {
                Typeface.create(Typeface.DEFAULT, if (weight >= FontWeight.SemiBold) Typeface.BOLD else Typeface.NORMAL)
            }
        }
        val bounds = Rect()
        paint.getTextBounds(title, 0, title.length, bounds)
        val titleCenter = bounds.exactCenterY()
        // Digits share the same height, so this stays stable as telemetry updates.
        paint.getTextBounds("0%", 0, 2, bounds)
        with(density) { (titleCenter - bounds.exactCenterY()).toDp() }
    }
}

@Composable
private fun CpuReadings(cpu: CpuSample?) {
    val topology = graph.cachedTopology()
    val cores = cpu?.cores
    val ids = topology?.possible ?: cores.orEmpty().map { it.cpu }
    val byCpu = remember(cores) { cores.orEmpty().associateBy { it.cpu } }
    MetricGrid(ids.size, maxColumns = 4, cellWidth = 72.dp) { index ->
        val id = ids[index]
        val core = byCpu[id]
        val value = if (core?.online == false) stringResource(R.string.offline) else Format.mhzFromKhz(core?.freqKhz)
        Column(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DashboardText(stringResource(R.string.dashboard_core, id), style = DashboardLayout.label,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            DashboardText(if (cpu == null) "" else nbsp(value), Modifier.revealInitialValue(cpu == null),
                style = DashboardLayout.value, textAlign = TextAlign.Center)
        }
    }
    val limits = cpu?.clusterMax ?: topology?.clusters.orEmpty().map { it.name to null }
    CpuClusterSummary(limits, DashboardLayout.meta)
}

@Composable
private fun GpuReadings(gpu: GpuSample?, gl: GlInfo.Strings?) {
    val stackLimits = gpu?.stackMinKhz != null || gpu?.stackMaxKhz != null
    val hardwareRange = !stackLimits && gpu?.minKhz == null && gpu?.maxKhz == null && gpu?.supportedMinKhz != null
    val (minLabel, maxLabel) = when {
        stackLimits -> R.string.stack_min_freq to R.string.stack_max_freq
        hardwareRange -> R.string.gpu_hardware_min_freq to R.string.gpu_hardware_max_freq
        else -> R.string.min_freq to R.string.max_freq
    }
    val (min, max) = when {
        stackLimits -> gpu.stackMinKhz to gpu.stackMaxKhz
        hardwareRange -> gpu.supportedMinKhz to gpu.supportedMaxKhz
        else -> gpu?.minKhz to gpu?.maxKhz
    }
    val frequencies = listOf(
        R.string.dashboard_current to gpuMetric(Format.gpuClock(gpu?.freqKhz, exact = true), gpu?.frequencyIssue),
        minLabel to Format.mhzFromKhz(min, exact = true),
        maxLabel to Format.mhzFromKhz(max, exact = true),
    )
    MetricGrid(frequencies.size, maxColumns = 3, cellWidth = 78.dp) { index ->
        val (label, value) = frequencies[index]
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            MetricLabel(stringResource(label))
            DashboardFrequency(value)
        }
    }
    GpuIdentification(gl)
}

@Composable
private fun GpuIdentification(gl: GlInfo.Strings?) {
    val hardware = remember(gl?.vendor, gl?.renderer) {
        listOfNotNull(gl?.vendor, gl?.renderer).filter { it.isNotBlank() }.joinToString(" · ")
    }
    val version = remember(gl?.version, gl?.renderer) { GlInfo.displayVersion(gl?.version, gl?.renderer) }
    if (hardware.isEmpty() && version == null) return
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
        if (hardware.isNotEmpty()) DashboardText(hardware,
            style = DashboardLayout.value.copy(fontWeight = FontWeight.Medium), color = secondary)
        if (version != null) DashboardText(version, style = DashboardLayout.meta, color = secondary)
    }
}

@Composable
private fun DashboardFrequency(
    value: String,
    modifier: Modifier = Modifier,
    emphasized: Boolean = true,
    textAlign: TextAlign = TextAlign.Start,
) {
    val colors = MaterialTheme.colorScheme
    val unitSize = DashboardLayout.label.fontSize
    val text = remember(value, unitSize, colors.onSurfaceVariant) {
        val unit = value.substringAfterLast(' ', "")
        when (unit) {
            "MHz", "kHz", "MB/s", "MT/s" -> buildAnnotatedString {
                append(value.substringBeforeLast(' '))
                withStyle(SpanStyle(color = colors.onSurfaceVariant, fontSize = unitSize, fontWeight = FontWeight.Normal)) {
                    append('\u00A0')
                    append(unit)
                }
            }
            else -> buildAnnotatedString { append(value) }
        }
    }
    Text(text, modifier, textAlign = textAlign,
        color = if (emphasized) colors.onSurface else colors.onSurfaceVariant,
        style = DashboardLayout.value.copy(fontFamily = FontFamily.Default,
            fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Normal))
}

/** Used and total capacity in KiB; one fraction drives both the percentage and the indicator. */
private data class MemoryUse(val title: Int, val totalKb: Long?, val usedKb: Long?) {
    val fraction: Float? get() = if (totalKb != null && usedKb != null && totalKb > 0)
        (usedKb.toFloat() / totalKb).coerceIn(0f, 1f) else null

    val summary: String get() {
        val total = totalKb ?: return "—"
        val used = usedKb ?: return "—"
        val gib = total >= 1_048_576
        fun amount(kib: Long) = if (gib) String.format(Locale.US, "%.1f", kib / 1_048_576.0) else (kib / 1024).toString()
        val percent = fraction?.let { " (${(it * 100).roundToInt()}%)" }.orEmpty()
        return "${amount(used)} / ${amount(total)} ${if (gib) "GiB" else "MiB"}$percent"
    }
}

@Composable
private fun MemoryReadings(ram: MemoryUse, ramPending: Boolean, zram: MemoryUse?, zramPending: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap * 2)) {
        MemoryReading(ram, ramPending, Modifier.weight(1f))
        // Keep both column anchors even before swap discovery and on devices without ZRAM.
        Box(Modifier.weight(1f)) {
            val reveal = Modifier.revealInitialValue(zramPending)
            if (zram != null) MemoryReading(zram, false, reveal.fillMaxWidth())
        }
    }
}

@Composable
private fun MemoryReading(use: MemoryUse, pending: Boolean, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap)) {
        Metric(stringResource(use.title), use.summary, waiting = pending)
        Spacer(Modifier.height(DashboardLayout.labelGap))
        UsageIndicator(use.fraction)
    }
}

@Composable
private fun UsageIndicator(fraction: Float?, modifier: Modifier = Modifier.fillMaxWidth()) {
    val colors = MaterialTheme.colorScheme
    LinearProgressIndicator(
        progress = { fraction ?: 0f },
        modifier = modifier.height(DashboardLayout.indicator).clearAndSetSemantics {},
        color = colors.primary,
        trackColor = colors.surfaceContainerHighest,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

private val Bus.Nodes.hasDashboardDdrReading: Boolean
    get() = dataRatePath != null || (cur != null && !isDvfsrc)

private data class InterconnectReading(
    val name: Int,
    val liveHeading: Int,
    val maximumHeading: Int?,
    val live: String,
    val maximum: String,
)

@Composable
private fun InterconnectReadings(nodes: Bus.Nodes, bus: BusSample?) {
    // Discovery defines the rows and headings even when a sample temporarily lacks a reading.
    val rows = buildList {
        if (nodes.hasDashboardDdrReading) {
            val liveHeading = when {
                nodes.dataRatePath != null -> R.string.dram_transfer_rate
                nodes.isBandwidth -> R.string.ddr_bandwidth_vote
                nodes.isVote -> R.string.dashboard_vote
                else -> R.string.dashboard_current
            }
            val maximumHeading = when {
                nodes.isDvfsrc || (nodes.max == null && nodes.hardwareMax == null) -> null
                nodes.isBandwidth -> R.string.dashboard_max_bandwidth
                nodes.isMif -> if (nodes.hardwareMax != null) R.string.hardware_max_freq else R.string.devfreq_maximum
                else -> R.string.dashboard_max_freq
            }
            val max = bus?.maxKhz ?: if (nodes.isMif && nodes.hardwareMax == null) bus?.devfreqMax else nodes.hardwareMax
            val live = when {
                nodes.dataRatePath != null -> bus?.dataRate?.let { stringResource(R.string.megatransfers_per_second, it) } ?: "—"
                nodes.isBandwidth -> bus?.curKhz?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else -> Format.mhzFromKhz(bus?.curKhz, exact = true)
            }
            val maximum = if (nodes.isBandwidth) max?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else Format.mhzFromKhz(max, exact = true)
            val name = if (nodes.isVote) R.string.tab_ddr else nodes.memoryTabLabel()
            add(InterconnectReading(name, liveHeading, maximumHeading, live, maximum))
        }
        nodes.clocks.forEach { clock ->
            val name = when (clock.domain) {
                Bus.ClockDomain.LLCC -> R.string.dashboard_llcc
                Bus.ClockDomain.L3 -> R.string.dashboard_l3
                Bus.ClockDomain.L3_1 -> R.string.dashboard_l3_secondary
                Bus.ClockDomain.INT -> R.string.internal_bus_clock
                Bus.ClockDomain.CCI -> R.string.cci_clock
            }
            val liveHeading = when {
                clock.bandwidth -> R.string.ddr_bandwidth_vote
                clock.domain in setOf(Bus.ClockDomain.INT, Bus.ClockDomain.CCI) -> R.string.dashboard_current
                else -> R.string.dashboard_vote
            }
            val maximumHeading = if (clock.bandwidth) R.string.dashboard_max_bandwidth else R.string.dashboard_max_freq
            val live = bus?.clocks?.get(clock.domain)
            add(InterconnectReading(name, liveHeading, maximumHeading.takeIf { clock.maxKhz != null },
                if (clock.bandwidth) live?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else Format.mhzFromKhz(live, exact = true),
                if (clock.bandwidth) clock.maxKhz?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else Format.mhzFromKhz(clock.maxKhz, exact = true)))
        }
    }
    InterconnectTable(rows)
}

@Composable
private fun InterconnectTable(rows: List<InterconnectReading>) {
    if (rows.isEmpty()) return
    val liveHeadings = rows.map { it.liveHeading }.distinct()
    val maximumHeadings = rows.mapNotNull { it.maximumHeading }.distinct()
    val liveHeading = liveHeadings.singleOrNull() ?: R.string.dashboard_reading
    val maximumHeading = when (maximumHeadings.size) {
        0 -> null
        1 -> maximumHeadings.single()
        else -> R.string.dashboard_maximum
    }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
            DashboardText(stringResource(R.string.dashboard_domain), Modifier.weight(0.8f).alignByBaseline(),
                style = DashboardLayout.meta, color = secondary)
            DashboardText(stringResource(liveHeading), Modifier.weight(1f).alignByBaseline(),
                style = DashboardLayout.meta, color = secondary, textAlign = TextAlign.End)
            if (maximumHeading != null) DashboardText(stringResource(maximumHeading), Modifier.weight(1.2f).alignByBaseline(),
                style = DashboardLayout.meta, color = secondary, textAlign = TextAlign.End)
        }
        rows.forEach { reading ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
                MetricLabel(stringResource(reading.name), Modifier.weight(0.8f).alignByBaseline())
                InterconnectCell(reading.live, reading.liveHeading.takeIf { liveHeadings.size > 1 }, Modifier.weight(1f).alignByBaseline(), emphasized = reading.live != "—")
                if (maximumHeading != null) {
                    InterconnectCell(reading.maximum.takeIf { reading.maximumHeading != null } ?: "—",
                        reading.maximumHeading.takeIf { maximumHeadings.size > 1 },
                        Modifier.weight(1.2f).alignByBaseline(), emphasized = false)
                }
            }
        }
    }
}

@Composable
private fun InterconnectCell(value: String, qualifier: Int?, modifier: Modifier, emphasized: Boolean) {
    if (qualifier == null) {
        DashboardFrequency(value, modifier, emphasized, TextAlign.End)
    } else {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            DashboardFrequency(value, Modifier.fillMaxWidth(), emphasized, TextAlign.End)
            DashboardText(stringResource(qualifier), Modifier.fillMaxWidth(), style = DashboardLayout.meta,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun BatteryReadings(battery: BatteryFacts?, fahrenheit: Boolean) {
    val now = battery?.now
    val capacity = battery?.designMah
    val health = if (battery?.fullMah != null && capacity != null) battery.fullMah * 100 / capacity else null
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap),
        verticalAlignment = Alignment.CenterVertically) {
        val level = now?.level?.roundToInt()
        DashboardText(if (battery == null) "" else level?.let { "$it%" } ?: "—",
            Modifier.revealInitialValue(battery == null),
            style = MaterialTheme.typography.titleLargeEmphasized
                .copy(fontFeatureSettings = "tnum"),
            color = colors.primary)
        UsageIndicator(level?.let { it / 100f }, Modifier.weight(1f))
    }
    val status = stringResource(when {
        now == null -> R.string.status
        now.charging -> R.string.charging
        else -> R.string.discharging
    })
    val current = now?.currentMa?.let { "${kotlin.math.abs(it)} mA" } ?: "—"
    val healthValue = health?.let { stringResource(R.string.dashboard_health, it) } ?: stringResource(R.string.needs_root_or_unsupported)
    val healthDescription = health?.let { stringResource(R.string.dashboard_health_description, it) }
    val stats = listOf(
        Triple(status, current, null),
        Triple(stringResource(R.string.temperature), Format.temperature(now?.tempC, fahrenheit), null),
        Triple(stringResource(R.string.health), healthValue, healthDescription),
    )
    MetricGrid(stats.size, maxColumns = 3, cellWidth = 88.dp) { index ->
        val (label, value, description) = stats[index]
        Metric(label, value, description = description?.let { "$label, $it" }, waiting = battery == null)
    }
}

@Composable
private fun KernelMetadata(version: String?, wireguard: String?) {
    val release = remember { System.getProperty("os.version") }
    val rawKernel = version ?: release.orEmpty()
    val kernel = remember(rawKernel) { KernelInfo.buildDetails(rawKernel) }
    val rows = buildList {
        add(stringResource(R.string.kernel) to (release ?: kernel.release ?: "—"))
        when {
            kernel.clang != null && kernel.lld != null -> add(stringResource(R.string.kernel_clang_lld) to "${kernel.clang} / ${kernel.lld}")
            kernel.clang != null -> add(stringResource(R.string.kernel_clang) to kernel.clang)
            kernel.lld != null -> add(stringResource(R.string.kernel_lld) to kernel.lld)
        }
        kernel.compiledOn?.let { add(stringResource(R.string.kernel_compiled_on) to it.replace('\n', ' ')) }
        wireguard?.let { add(stringResource(R.string.wireguard) to it) }
    }
    LabelValueBlock(rows)
}

@Composable
private fun RuntimeMetrics(uptimeMs: Long?, deepSleepMs: Long?) {
    Column(verticalArrangement = Arrangement.spacedBy(DashboardLayout.groupGap)) {
        RuntimeDurations(
            Format.duration(uptimeMs, compact = true),
            remember(deepSleepMs) { Format.duration(deepSleepMs, compact = true) },
        )
        val awakeFraction = if (uptimeMs != null && uptimeMs > 0 && deepSleepMs != null && deepSleepMs in 0L..uptimeMs) {
            (uptimeMs - deepSleepMs).toDouble() / uptimeMs
        } else null
        RuntimeDistribution(awakeFraction)
    }
}

@Composable
private fun RuntimeDurations(uptime: String, deepSleep: String) {
    val labels = listOf(stringResource(R.string.uptime), stringResource(R.string.deep_sleep))
    val values = listOf(uptime, deepSleep)
    val icons = listOf(Icons.Rounded.Schedule, Icons.Outlined.Bedtime)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    val iconSize = 12.dp
    val labelStyle = DashboardLayout.meta.copy(fontFamily = FontFamily.Default)
    val valueStyle = DashboardLayout.value.copy(fontWeight = FontWeight.SemiBold)
    val placeholder = with(LocalDensity.current) {
        Placeholder((iconSize + Space.xs).toSp(), iconSize.toSp(), PlaceholderVerticalAlign.TextCenter)
    }
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            for (column in labels.indices) {
                val label = labels[column]
                val value = values[column]
                val textAlign = if (column == 0) TextAlign.Start else TextAlign.End
                val labelText = remember(label) {
                    buildAnnotatedString {
                        appendInlineContent("icon")
                        append('\u2060')
                        append(label)
                    }
                }
                Text(
                    labelText,
                    Modifier.clearAndSetSemantics { contentDescription = "$label, $value" },
                    style = labelStyle,
                    color = tint,
                    textAlign = textAlign,
                    inlineContent = mapOf("icon" to InlineTextContent(placeholder) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                            Icon(icons[column], null, Modifier.size(iconSize), tint = tint)
                        }
                    }),
                )
                DashboardText(value, Modifier.clearAndSetSemantics { }, style = valueStyle, textAlign = textAlign)
            }
        },
    ) { measurables, constraints ->
        val columnGap = DashboardLayout.columnGap.roundToPx()
        val leftWidth = (constraints.maxWidth - columnGap).coerceAtLeast(0) / 2
        val starts = intArrayOf(0, leftWidth + columnGap)
        val textWidths = intArrayOf(leftWidth, constraints.maxWidth - starts[1])
        val textConstraints = textWidths.map { Constraints(maxWidth = it) }
        val labels = List(2) { measurables[it * 2].measure(textConstraints[it]) }
        val values = List(2) { measurables[it * 2 + 1].measure(textConstraints[it]) }
        val labelBaseline = labels.maxOf { it[FirstBaseline] }
        val labelBottom = labelBaseline + labels.maxOf { it.height - it[FirstBaseline] }
        val valueBaseline = labelBottom + Space.xs.roundToPx() + values.maxOf { it[FirstBaseline] }
        val valueBottom = valueBaseline + values.maxOf { it.height - it[FirstBaseline] }
        layout(constraints.maxWidth, valueBottom) {
            for (column in starts.indices) {
                val start = starts[column]
                val end = start + textWidths[column]
                val labelX = if (column == 0) start else end - labels[column].width
                val valueX = if (column == 0) start else end - values[column].width
                labels[column].placeRelative(labelX, labelBaseline - labels[column][FirstBaseline])
                values[column].placeRelative(valueX, valueBaseline - values[column][FirstBaseline])
            }
        }
    }
}

@Composable
private fun RuntimeDistribution(awakeFraction: Double?) {
    val colors = MaterialTheme.colorScheme
    val asleepColor = lerp(colors.surfaceContainer, colors.onSurfaceVariant, 0.24f)
    val awakePercent = awakeFraction?.let { (it * 100).roundToInt() }
    val asleepPercent = awakePercent?.let { 100 - it }
    val style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal, fontFeatureSettings = "tnum")
    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Canvas(Modifier.fillMaxWidth().height(DashboardLayout.indicator)) {
            fun segment(color: Color, start: Float, width: Float) {
                if (width <= 0f) return
                val x = if (layoutDirection == LayoutDirection.Ltr) start else size.width - start - width
                drawRoundRect(color, Offset(x, 0f), Size(width, size.height), CornerRadius(size.height / 2))
            }

            if (awakeFraction == null) {
                segment(colors.surfaceContainerHighest, 0f, size.width)
            } else {
                val gap = if (awakeFraction > 0.0 && awakeFraction < 1.0) {
                    Space.segment.toPx().coerceAtMost(size.width)
                } else 0f
                val available = size.width - gap
                val awakeWidth = (available * awakeFraction).toFloat()
                segment(colors.primary, 0f, awakeWidth)
                segment(asleepColor, awakeWidth + gap, available - awakeWidth)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
            DashboardText(
                stringResource(R.string.dashboard_awake_share, awakePercent?.let { "$it%" } ?: "—"),
                Modifier.weight(1f).alignByBaseline(),
                style = style,
                color = colors.primary,
            )
            DashboardText(
                stringResource(R.string.dashboard_asleep_share, asleepPercent?.let { "$it%" } ?: "—"),
                Modifier.weight(1f).alignByBaseline(),
                style = style,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.End,
            )
        }
    }
}

/**
 * A two-column label/value block aligned with the card's content edge: labels share one column and
 * every value starts at the same x. Long values wrap inside the value column instead of moving it.
 */
@Composable
private fun LabelValueBlock(rows: List<Pair<String, String>>) {
    val density = LocalDensity.current
    val gap = with(density) { DashboardLayout.columnGap.roundToPx() }
    val rowGap = with(density) { Space.s.roundToPx() }
    val colors = MaterialTheme.colorScheme
    Layout(
        content = {
            rows.forEach { (label, value) ->
                DashboardText(label, style = DashboardLayout.meta, color = colors.onSurfaceVariant)
                DashboardText(value, style = DashboardLayout.meta, color = colors.onSurface)
            }
        },
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val labels = measurables.filterIndexed { i, _ -> i % 2 == 0 }
        val values = measurables.filterIndexed { i, _ -> i % 2 == 1 }
        val minLabelWidth = labels.maxOf { it.minIntrinsicWidth(Constraints.Infinity) }
        val labelLimit = maxOf(width * 2 / 5, minLabelWidth).coerceAtMost((width - gap).coerceAtLeast(0) / 2)
        val labelWidth = labels.maxOf { it.maxIntrinsicWidth(Constraints.Infinity) }.coerceAtMost(labelLimit)
        val valueMax = (width - labelWidth - gap).coerceAtLeast(0)
        val labelPlaceables = labels.map { it.measure(Constraints(maxWidth = labelWidth)) }
        val valuePlaceables = values.map { it.measure(Constraints(maxWidth = valueMax)) }
        val left = 0
        val tops = ArrayList<Int>()
        var y = 0
        labelPlaceables.indices.forEach { i ->
            val label = labelPlaceables[i]; val value = valuePlaceables[i]
            val baseline = maxOf(label[FirstBaseline], value[FirstBaseline])
            tops += y
            y += maxOf(baseline - label[FirstBaseline] + label.height, baseline - value[FirstBaseline] + value.height) + rowGap
        }
        val height = (y - rowGap).coerceAtLeast(0)
        layout(width, height) {
            labelPlaceables.indices.forEach { i ->
                val label = labelPlaceables[i]; val value = valuePlaceables[i]
                val baseline = maxOf(label[FirstBaseline], value[FirstBaseline])
                label.placeRelative(left, tops[i] + baseline - label[FirstBaseline])
                value.placeRelative(left + labelWidth + gap, tops[i] + baseline - value[FirstBaseline])
            }
        }
    }
}

@Composable
private fun DashboardText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    textAlign: TextAlign = TextAlign.Unspecified,
) {
    Text(text, modifier, style = style.copy(fontFamily = FontFamily.Default), color = color, textAlign = textAlign)
}

@Composable
private fun MetricLabel(label: String, modifier: Modifier = Modifier) {
    DashboardText(label, modifier, style = DashboardLayout.label, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Keeps a number with its unit when a reading wraps. */
private fun nbsp(value: String) = value.replace(" MHz", " MHz").replace(" kHz", " kHz")
    .replace(" mA", " mA").replace(" GiB", " GiB").replace(" MiB", " MiB")

@Composable
private fun Metric(label: String, value: String, description: String? = null, waiting: Boolean = false) {
    val semantics = if (description != null) Modifier.clearAndSetSemantics { contentDescription = description }
        else Modifier.semantics(mergeDescendants = true) {}
    Column(semantics, verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap)) {
        MetricLabel(label)
        DashboardText(if (waiting) "" else nbsp(value), Modifier.revealInitialValue(waiting), style = DashboardLayout.value)
    }
}

private fun fittingColumns(maxColumns: Int, width: Dp, cellWidth: Dp, fontScale: Float): Int =
    minOf(maxColumns, (width.value / (cellWidth.value * fontScale)).toInt().coerceAtLeast(1))

/** Rows of equal-width cells, balanced so 6 cores use 3+3 rather than 4+2. */
@Composable
private fun MetricGrid(size: Int, maxColumns: Int, cellWidth: Dp, cell: @Composable (Int) -> Unit) {
    if (size == 0) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fit = minOf(size, fittingColumns(maxColumns, maxWidth, cellWidth, LocalDensity.current.fontScale))
        val rows = (size + fit - 1) / fit
        val count = (size + rows - 1) / rows
        Column(verticalArrangement = Arrangement.spacedBy(DashboardLayout.rowGap)) {
            for (first in 0 until size step count) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
                    repeat(count) { offset ->
                        Box(Modifier.weight(1f)) {
                            val index = first + offset
                            if (index < size) cell(index)
                        }
                    }
                }
            }
        }
    }
}
