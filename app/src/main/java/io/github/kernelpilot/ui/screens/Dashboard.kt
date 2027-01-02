package io.github.kernelpilot.ui.screens

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.R
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.GlInfo
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.kernel.PowerSupply
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.monitor.BusSample
import io.github.kernelpilot.monitor.UfsSample
import io.github.kernelpilot.monitor.CpuSample
import io.github.kernelpilot.monitor.GpuSample
import io.github.kernelpilot.monitor.SwapKind
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.revealInitialValue
import io.github.kernelpilot.ui.nav.BatteryMonitor
import io.github.kernelpilot.ui.nav.KernelPage
import io.github.kernelpilot.ui.nav.KernelSection
import io.github.kernelpilot.ui.nav.LocalNavigate
import io.github.kernelpilot.ui.nav.sharedContainer
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchCardColor
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Slow-changing dashboard facts, re-read every few seconds while visible. */
data class SystemFacts(
    val governor: String? = null,
    val gl: GlInfo.Strings? = null,
    val wireguard: String? = null,
    val battery: BatteryFacts? = null,
    val uptimeMs: Long? = null,
    val deepSleepMs: Long? = null,
)

data class BatteryFacts(val now: BatteryNow?, val designMah: Int?, val fullMah: Int?)

private suspend fun AppGraph.readFacts(
    ctx: Context, gl: GlInfo.Strings?, batteryPath: String?, designFallback: Deferred<Int?>, wireguard: String?,
): SystemFacts = withContext(Dispatchers.IO) {
    val t = topology()
    val bat = batteryPath
    val v = io.readMany(t.clusters.map { "${it.dir}/scaling_governor" } +
        bat?.let { listOf("$it/charge_full_design", "$it/charge_full") }.orEmpty())
    fun mah(raw: String?) = raw?.toLongOrNull()?.let { if (it > 100_000) (it / 1000).toInt() else it.toInt() }?.takeIf { it > 0 }
    val design = mah(v["$bat/charge_full_design"]) ?: designFallback.await()
    val awakeMs = SystemClock.uptimeMillis()
    val uptimeMs = SystemClock.elapsedRealtime()
    SystemFacts(
        governor = t.clusters.mapNotNull { v["${it.dir}/scaling_governor"] }.distinct().joinToString(", ").ifBlank { null },
        gl = gl,
        wireguard = wireguard,
        battery = BatteryFacts(BatteryReader.read(ctx), design, mah(v["$bat/charge_full"])),
        uptimeMs = uptimeMs,
        deepSleepMs = uptimeMs - awakeMs,
    )
}

internal fun AppGraph.dashboardFacts(): kotlinx.coroutines.flow.StateFlow<SystemFacts> {
    val graphics = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { GlInfo.get() }
    val fallback = scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { powerProfileCapacity(app) }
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
            emit(readFacts(app, if (graphics.isCompleted) graphics.await() else null, battery, fallback, wireguard.await()))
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
    init {
        // Once per dashboard entry owner. Opening Battery joins this same history read via its mutex.
        viewModelScope.launch(Dispatchers.IO) {
            if (!graph.settings.get(Settings.batteryService)) return@launch
            graph.priv.state.first { it != RootState.UNKNOWN && it != RootState.CHECKING }
            if (graph.activityVisible.value) graph.batteryUsage.history()
        }
    }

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
    val ufs = graph.monitor.ufsReadings.retainLatest(graph.monitor.ufs)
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
    val footerVerticalPadding = Space.m
    val cardGap = Space.s
    val groupGap = Space.m
    val columnGap = Space.m
    val rowGap = Space.m
    val labelGap = Space.xxs
    val barGap = 6.dp
    val iconBox = 36.dp
    val icon = 20.dp
    val indicator = 6.dp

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
    val kernelVersion = graph.kernelVersion.collectAsStateWithLifecycle()
    val facts = graph.dashboard.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val governor by remember(facts) { computedStateOf { facts.value.governor } }
    val graphics by remember(facts) { computedStateOf { facts.value.gl } }
    val batteryFacts by remember(facts) { computedStateOf { facts.value.battery } }
    val busNodes by produceState(graph.monitor.cachedBusNodes(), root) { value = graph.monitor.busNodes() }
    val interconnect = busNodes?.takeIf { it.hasReadings }
    val ufs = samples.ufs.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val hasUfs by remember(ufs) { computedStateOf { !ufs.value.isNullOrEmpty() } }
    val batteryFahrenheit by remember { graph.settings.flow(Settings.batteryFahrenheit) }
        .collectAsStateWithLifecycle(
            initialValue = graph.settingsSnapshot.value?.get(Settings.batteryFahrenheit.key)
                ?: Settings.batteryFahrenheit.default,
            minActiveState = Lifecycle.State.RESUMED,
        )
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val cpuSettings = KernelSection(KernelPage.CPU)
    val gpuSettings = KernelSection(KernelPage.GPU)
    val memorySettings = KernelSection(KernelPage.MEMORY)
    val memoryHardwareSettings = KernelSection(KernelPage.DDR)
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
                    val topology = graph.cachedTopology()
                    val limits = cpu?.clusterMax ?: topology?.clusters.orEmpty().map { it.name to null }
                    DashboardCard(
                        title = R.string.cpu,
                        icon = Icons.Rounded.DeveloperBoard,
                        modifier = Modifier.sharedContainer(cpuSettings, dashboardCard = true),
                        percentage = cpu?.totalLoad?.let { Format.percent(it) },
                        endDetail = governor,
                        onClick = { navigate(cpuSettings) },
                        footer = limits.takeIf { it.isNotEmpty() }?.let { { CpuClusterLimits(it) } },
                    ) {
                        CpuReadings(cpu, topology?.possible)
                    }
                }
                item("gpu", contentType = "dashboard_card") {
                    val gpu by samples.gpu.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val gl = graphics ?: GlInfo.lastKnown()
                    val gpuSpec = remember(gl?.vendor, gl?.renderer, gl?.version) { gpuSpecLines(gl) }
                    DashboardCard(
                        title = R.string.gpu,
                        icon = Icons.Rounded.ViewInAr,
                        modifier = Modifier.sharedContainer(gpuSettings, dashboardCard = true),
                        percentage = gpu?.load?.let(Format::gpuLoad),
                        onClick = { navigate(gpuSettings) },
                        footer = gpuSpec?.let { (hardware, version) -> { GpuIdentification(hardware, version) } },
                    ) {
                        GpuReadings(gpu)
                    }
                }
                item("mem", contentType = "dashboard_card") {
                    val mem by samples.memory.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val swaps by samples.swaps.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val zram = swaps?.devices?.firstOrNull { it.kind == SwapKind.ZRAM }
                    val ramUsed = mem?.let { m -> m.availKb?.let { m.totalKb?.minus(it) } }
                    val ram = MemoryUse(R.string.tab_ram, mem?.totalKb, ramUsed)
                    val zramUse = zram?.let { MemoryUse(R.string.tab_zram, it.totalKb, it.usedKb) }
                    val aggregated = aggregatedMemoryFraction(ramUsed, mem?.totalKb, zram?.usedKb, zram?.totalKb)
                    DashboardCard(
                        title = R.string.memory,
                        icon = Icons.Rounded.Memory,
                        modifier = Modifier.sharedContainer(memorySettings, dashboardCard = true),
                        percentage = aggregated?.let { Format.percent(it * 100f) },
                        onClick = { navigate(memorySettings) },
                    ) {
                        MemoryReadings(ram, mem == null, zramUse)
                    }
                }
                if (interconnect != null || hasUfs) item("ddr", contentType = "dashboard_card") {
                    val bus by samples.bus.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
                    val onClick = if (hasUfs || interconnect?.cur != null || !interconnect?.qualcomm.isNullOrEmpty()) {
                        { navigate(memoryHardwareSettings) }
                    } else null
                    DashboardCard(
                        title = R.string.memory_interconnect,
                        icon = Icons.Rounded.Layers,
                        modifier = if (onClick != null) Modifier.sharedContainer(memoryHardwareSettings, dashboardCard = true) else Modifier,
                        onClick = onClick,
                    ) {
                        InterconnectReadings(interconnect, bus, ufs.value.orEmpty())
                    }
                }
                item("battery", contentType = "dashboard_card") {
                    val battery = batteryFacts
                    DashboardCard(
                        title = R.string.battery,
                        icon = Icons.Rounded.BatteryFull,
                        modifier = Modifier.sharedContainer(BatteryMonitor, dashboardCard = true),
                        percentage = battery?.now?.level?.let { "${it.roundToInt()}%" },
                        endDetail = battery?.designMah?.let { "$it mAh" },
                        onClick = { navigate(BatteryMonitor) },
                    ) {
                        BatteryReadings(battery, batteryFahrenheit)
                    }
                }
                item("system", contentType = "dashboard_card") {
                    val system = facts.value
                    DashboardCard(
                        title = R.string.system,
                        icon = Icons.Rounded.PhoneAndroid,
                        footer = { SystemBuildMetadata(kernelVersion.value, system.wireguard) },
                    ) {
                        SystemUptimeSummary(system.uptimeMs, system.deepSleepMs)
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardCard(
    title: Int,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    percentage: String? = null,
    endDetail: String? = null,
    onClick: (() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shapes = MaterialTheme.shapes
    val colors = MaterialTheme.colorScheme
    val appearance = LocalThemeAppearance.current
    val cardColor = searchCardColor(colors.surfaceContainer)
    val outerShape = shapes.extraLarge
    val click = if (onClick != null) Modifier.clip(outerShape).clickable(role = Role.Button, onClick = onClick) else Modifier

    Surface(
        modifier.fillMaxWidth().then(click),
        shape = outerShape,
        color = cardColor,
        contentColor = colors.onSurface,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().padding(DashboardLayout.padding),
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.groupGap),
            ) {
                DashboardCardHeader(
                    title = title,
                    icon = icon,
                    percentage = percentage,
                    endDetail = endDetail,
                    showChevron = onClick != null,
                )
                content()
            }
            if (footer != null) {
                val highlightStrength = if (appearance == ThemeAppearance.Light) 0.026f else 0.032f
                val footerColor = lerp(cardColor, colors.onSurface, highlightStrength)
                Column(
                    Modifier.fillMaxWidth()
                        .background(footerColor)
                        .padding(
                            horizontal = DashboardLayout.padding,
                            vertical = DashboardLayout.footerVerticalPadding,
                        ),
                    verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
                    content = footer,
                )
            }
        }
    }
}

@Composable
private fun DashboardCardHeader(
    title: Int,
    icon: ImageVector,
    percentage: String?,
    endDetail: String?,
    showChevron: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val titleText = stringResource(title)
    val titleStyle = DashboardLayout.title
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(DashboardLayout.iconBox)
                .clip(MaterialTheme.shapes.medium)
                .background(colors.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(DashboardLayout.icon), tint = colors.onPrimaryContainer)
        }
        val headerModifier = Modifier.weight(1f).padding(horizontal = Space.m)
        if (endDetail == null) {
            Row(
                headerModifier,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DashboardText(
                    titleText,
                    Modifier.weight(1f, fill = false).alignByBaseline().semantics { heading() },
                    style = titleStyle,
                )
                if (percentage != null) {
                    DashboardText(
                        percentage,
                        Modifier.alignByBaseline(),
                        style = titleStyle.copy(fontFamily = FontFamily.Default, fontFeatureSettings = "tnum"),
                        color = colors.primary,
                    )
                }
            }
        } else {
            Layout(
                modifier = headerModifier,
                content = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DashboardText(
                            titleText,
                            Modifier.weight(1f, fill = false).alignByBaseline().semantics { heading() },
                            style = titleStyle,
                        )
                        if (percentage != null) {
                            DashboardText(
                                percentage,
                                Modifier.alignByBaseline(),
                                style = titleStyle.copy(fontFamily = FontFamily.Default, fontFeatureSettings = "tnum"),
                                color = colors.primary,
                            )
                        }
                    }
                    DashboardText(
                        endDetail,
                        style = DashboardLayout.meta.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.End,
                    )
                },
            ) { measurables, constraints ->
                val gap = Space.s.roundToPx()
                val detailMaxWidth = (constraints.maxWidth * 0.45f).roundToInt().coerceAtLeast(0)
                val detail = measurables[1].measure(
                    constraints.copy(minWidth = 0, maxWidth = detailMaxWidth, minHeight = 0),
                )
                val leadWidth = (constraints.maxWidth - detail.width - gap).coerceAtLeast(0)
                val lead = measurables[0].measure(
                    constraints.copy(minWidth = 0, maxWidth = leadWidth, minHeight = 0),
                )
                val height = maxOf(lead.height, detail.height)
                layout(constraints.maxWidth, height) {
                    lead.placeRelative(0, (height - lead.height) / 2)
                    detail.placeRelative(constraints.maxWidth - detail.width, (height - detail.height) / 2)
                }
            }
        }
        if (showChevron) {
            Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                null,
                Modifier.size(20.dp),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CpuReadings(cpu: CpuSample?, possible: List<Int>?) {
    val cores = cpu?.cores
    val ids = possible ?: cores.orEmpty().map { it.cpu }
    val byCpu = remember(cores) { cores.orEmpty().associateBy { it.cpu } }
    MetricGrid(ids.size, maxColumns = 4, cellWidth = 72.dp) { index ->
        val id = ids[index]
        val core = byCpu[id]
        val offline = core?.online == false
        val value = if (offline) stringResource(R.string.offline) else Format.mhzFromKhz(core?.freqKhz)
        Column(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
        ) {
            MetricLabel(stringResource(R.string.dashboard_core, id))
            DashboardValue(
                value = if (cpu == null) "" else value,
                modifier = Modifier.revealInitialValue(cpu == null),
                emphasized = !offline,
                mutedWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun CpuClusterLimits(limits: List<Pair<String, Long?>>) {
    MetricGrid(
        size = limits.size,
        maxColumns = maxOf(3, limits.size).coerceAtMost(4),
        cellWidth = 78.dp,
        minColumns = 3,
    ) { index ->
        val (name, khz) = limits[index]
        val formatted = Format.mhzFromKhz(khz)
        val description = stringResource(R.string.dashboard_cluster_description, name, formatted)
        Column(
            Modifier.clearAndSetSemantics { contentDescription = description },
            verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
        ) {
            MetricLabel(stringResource(R.string.dashboard_cluster_max, name))
            DashboardValue(formatted)
        }
    }
}

@Composable
private fun GpuReadings(gpu: GpuSample?) {
    val stackLimits = gpu?.stackMinKhz != null || gpu?.stackMaxKhz != null
    val hardwareRange = !stackLimits && gpu?.minKhz == null && gpu?.maxKhz == null && gpu?.supportedMinKhz != null
    val (minLabel, maxLabel) = when {
        stackLimits -> R.string.stack_min_freq to R.string.stack_max_freq
        hardwareRange -> R.string.gpu_hardware_min_freq to R.string.gpu_hardware_max_freq
        else -> R.string.dashboard_min to R.string.dashboard_max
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
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap)) {
            MetricLabel(stringResource(label))
            DashboardValue(value)
        }
    }
}

private fun gpuSpecLines(gl: GlInfo.Strings?): Pair<String, String?>? {
    val hardware = listOfNotNull(gl?.vendor, gl?.renderer).filter { it.isNotBlank() }.joinToString(" · ")
    val version = GlInfo.displayVersion(gl?.version, gl?.renderer)
    if (hardware.isEmpty() && version == null) return null
    return hardware to version
}

@Composable
private fun GpuIdentification(hardware: String, version: String?) {
    val colors = MaterialTheme.colorScheme
    if (hardware.isNotEmpty()) {
        DashboardText(
            hardware,
            style = DashboardLayout.meta.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurface,
        )
    }
    if (version != null) {
        DashboardText(version, style = DashboardLayout.meta, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun DashboardValue(
    value: String,
    modifier: Modifier = Modifier,
    emphasized: Boolean = true,
    mutedWeight: FontWeight = FontWeight.Normal,
    textAlign: TextAlign = TextAlign.Start,
    waiting: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val unitSize = DashboardLayout.label.fontSize
    val display = if (waiting) "" else value
    val text = remember(display, unitSize, colors.onSurfaceVariant) {
        val (lead, unit) = splitMetricUnit(display)
        buildAnnotatedString {
            append(lead)
            if (unit != null) {
                withStyle(SpanStyle(color = colors.onSurfaceVariant, fontSize = unitSize, fontWeight = FontWeight.Normal)) {
                    append(unit)
                }
            }
        }
    }
    Text(
        text,
        modifier.revealInitialValue(waiting),
        textAlign = textAlign,
        color = if (emphasized) colors.onSurface else colors.onSurfaceVariant,
        style = DashboardLayout.value.copy(
            fontFamily = FontFamily.Default,
            fontWeight = if (emphasized) FontWeight.SemiBold else mutedWeight,
        ),
    )
}

/** Used and total capacity in KiB; one fraction drives both the percentage and the indicator. */
private data class MemoryUse(val title: Int, val totalKb: Long?, val usedKb: Long?) {
    val fraction: Float? get() = if (totalKb != null && usedKb != null && totalKb > 0)
        (usedKb.toFloat() / totalKb).coerceIn(0f, 1f) else null

    val percentText: String? get() = fraction?.let { "${(it * 100).roundToInt()}%" }

    val summary: String get() {
        val total = totalKb ?: return "—"
        val used = usedKb ?: return "—"
        val gib = total >= 1_048_576
        fun amount(kib: Long) = if (gib) String.format(Locale.US, "%.1f", kib / 1_048_576.0) else (kib / 1024).toString()
        val unit = if (gib) "GiB" else "MiB"
        return "${amount(used)}\u00A0/\u00A0${amount(total)} $unit"
    }
}

@Composable
private fun MemoryReadings(ram: MemoryUse, ramPending: Boolean, zram: MemoryUse?) {
    if (zram != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
            MemoryReading(ram, ramPending, showPercent = true, Modifier.weight(1f))
            MemoryReading(zram, pending = false, showPercent = true, Modifier.weight(1f))
        }
    } else {
        MemoryReading(ram, ramPending, showPercent = false, Modifier.fillMaxWidth())
    }
}

@Composable
private fun MemoryReading(use: MemoryUse, pending: Boolean, showPercent: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val fraction = use.fraction ?: 0f
    // Follow active dynamic/theme palette: intensify RAM tone as usage rises, and distinguish ZRAM with the chart alternate role.
    val accent = if (use.title == R.string.tab_zram) {
        lerp(colors.secondary, AppTheme.ext.chartAlternate, 0.45f + 0.55f * fraction)
    } else {
        lerp(colors.secondary, colors.primary, 0.35f + 0.65f * fraction)
    }
    Column(
        modifier.semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(DashboardLayout.barGap),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetricLabel(stringResource(use.title))
            if (showPercent && !pending) {
                use.percentText?.let { pct ->
                    DashboardText(
                        pct,
                        style = DashboardLayout.label.copy(fontFeatureSettings = "tnum"),
                        color = accent,
                    )
                }
            }
        }
        UsageIndicator(use.fraction, barColor = accent)
        DashboardValue(
            value = if (pending) "" else use.summary,
            modifier = Modifier.revealInitialValue(pending),
        )
    }
}

@Composable
private fun UsageIndicator(fraction: Float?, modifier: Modifier = Modifier, barColor: Color = Color.Unspecified) {
    val colors = MaterialTheme.colorScheme
    LinearProgressIndicator(
        progress = { fraction ?: 0f },
        modifier = modifier.fillMaxWidth().height(DashboardLayout.indicator).clearAndSetSemantics {},
        color = if (barColor == Color.Unspecified) colors.primary else barColor,
        trackColor = colors.surfaceContainerHighest,
        gapSize = 0.dp,
        drawStopIndicator = {},
    )
}

private data class InterconnectReading(
    val name: String,
    val live: String,
    val maximum: String?,
)

@Composable
private fun InterconnectReadings(nodes: Bus.Nodes?, bus: BusSample?, ufs: List<UfsSample>) {
    // Discovery defines the rows even when a sample temporarily lacks a reading.
    val rows = buildList {
        if (nodes?.hasPrimaryReading == true) {
            val max = bus?.maxKhz ?: if (nodes.isMif && nodes.hardwareMax == null) bus?.devfreqMax else nodes.hardwareMax
            val live = when {
                nodes.dataRatePath != null -> bus?.dataRate?.let { stringResource(R.string.megatransfers_per_second, it) } ?: "—"
                nodes.isBandwidth -> bus?.curKhz?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else -> Format.mhzFromKhz(bus?.curKhz, exact = true)
            }
            val maximum = when {
                nodes.dataRatePath != null -> dashboardMaxDataRate(nodes, bus)?.let {
                    stringResource(R.string.megatransfers_per_second, it)
                }
                nodes.isDvfsrc || (nodes.max == null && nodes.hardwareMax == null) -> null
                nodes.isBandwidth -> max?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else -> Format.mhzFromKhz(max, exact = true)
            }
            val name = if (nodes.isVote) R.string.tab_ddr else nodes.memoryTabLabel()
            add(InterconnectReading(stringResource(name), live, maximum))
        }
        nodes?.clocks.orEmpty().forEach { clock ->
            val name = when (clock.domain) {
                Bus.ClockDomain.LLCC -> R.string.dashboard_llcc
                Bus.ClockDomain.L3 -> R.string.dashboard_l3
                Bus.ClockDomain.L3_1 -> R.string.dashboard_l3_secondary
                Bus.ClockDomain.INT -> R.string.internal_bus_clock
                Bus.ClockDomain.CCI -> R.string.cci_clock
            }
            val live = bus?.clocks?.get(clock.domain)
            val frequencyUnit = clock.domain.frequencyChartUnit
            add(InterconnectReading(
                stringResource(name),
                if (clock.bandwidth) live?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                else formatInterconnectClock(live, frequencyUnit),
                clock.maxKhz?.let {
                    if (clock.bandwidth) stringResource(R.string.ddr_mbps, it)
                    else formatInterconnectClock(it, frequencyUnit)
                },
            ))
        }
        ufs.forEach { drive ->
            val name = if (ufs.size > 1) stringResource(R.string.dashboard_ufs_device, drive.device)
                else stringResource(R.string.dashboard_ufs)
            add(InterconnectReading(
                name,
                Format.mhzFromKhz(drive.clockKhz, exact = true),
                drive.maxKhz?.let { Format.mhzFromKhz(it, exact = true) },
            ))
        }
    }
    InterconnectTable(rows)
}

@Composable
private fun InterconnectTable(rows: List<InterconnectReading>) {
    if (rows.isEmpty()) return
    val hasMaximum = rows.any { it.maximum != null }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap)) {
            MetricLabel(stringResource(R.string.dashboard_domain), Modifier.weight(1f).alignByBaseline())
            MetricLabel(stringResource(R.string.dashboard_reading), Modifier.weight(1f).alignByBaseline())
            if (hasMaximum) {
                MetricLabel(stringResource(R.string.dashboard_maximum), Modifier.weight(1f).alignByBaseline())
            }
        }
        rows.forEach { reading ->
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(DashboardLayout.columnGap),
            ) {
                DashboardText(
                    reading.name,
                    Modifier.weight(1f).alignByBaseline(),
                    style = DashboardLayout.value.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurface,
                )
                DashboardValue(
                    reading.live,
                    Modifier.weight(1f).alignByBaseline(),
                    emphasized = reading.live != "—",
                )
                if (hasMaximum) {
                    if (reading.maximum == null) {
                        Spacer(Modifier.weight(1f))
                    } else {
                        DashboardValue(
                            reading.maximum,
                            Modifier.weight(1f).alignByBaseline(),
                            emphasized = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BatteryReadings(battery: BatteryFacts?, fahrenheit: Boolean) {
    val now = battery?.now
    val capacity = battery?.designMah
    val health = if (battery?.fullMah != null && capacity != null) battery.fullMah * 100 / capacity else null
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
private fun SystemUptimeSummary(uptimeMs: Long?, deepSleepMs: Long?) {
    val uptime = Format.duration(uptimeMs, compact = true)
    val deepSleep = remember(deepSleepMs) { Format.duration(deepSleepMs, compact = true) }
    val asleepFraction = if (uptimeMs != null && deepSleepMs != null && uptimeMs > 0L) {
        (deepSleepMs.toFloat() / uptimeMs.toFloat()).coerceIn(0f, 1f)
    } else null
    val awakeFraction = asleepFraction?.let { (1f - it).coerceIn(0f, 1f) }
    val awakePercent = awakeFraction?.let { (it * 100f).roundToInt() }
    val asleepPercent = awakePercent?.let { 100 - it }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(
                Modifier.weight(1f).semantics(mergeDescendants = true) {},
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
            ) {
                MetricLabel(stringResource(R.string.uptime))
                DashboardValue(uptime, waiting = uptimeMs == null)
            }
            Column(
                Modifier.weight(1f).semantics(mergeDescendants = true) {},
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap),
            ) {
                MetricLabel(stringResource(R.string.deep_sleep))
                DashboardValue(deepSleep, textAlign = TextAlign.End, waiting = deepSleepMs == null)
            }
        }
        UsageIndicator(awakeFraction)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DashboardText(
                awakePercent?.let { stringResource(R.string.dashboard_awake_percent, it) } ?: "—",
                style = DashboardLayout.meta.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
            DashboardText(
                asleepPercent?.let { stringResource(R.string.dashboard_asleep_percent, it) } ?: "—",
                style = DashboardLayout.meta.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SystemBuildMetadata(version: String?, wireguard: String?) {
    val release = remember { System.getProperty("os.version") }
    val rawKernel = version ?: release.orEmpty()
    val kernel = remember(rawKernel) { KernelInfo.buildDetails(rawKernel) }
    val rows = buildList {
        add(stringResource(R.string.kernel) to (release ?: kernel.release ?: "—"))
        val clang = kernel.clang?.let { version -> kernel.clangName?.let { "$it $version" } ?: version }
        when {
            clang != null && kernel.lld != null -> add(stringResource(R.string.kernel_clang_lld) to "$clang / ${kernel.lld}")
            clang != null -> add(stringResource(R.string.kernel_clang) to clang)
            kernel.lld != null -> add(stringResource(R.string.kernel_lld) to kernel.lld)
        }
        kernel.compiledOn?.let { add(stringResource(R.string.kernel_compiled_on) to it.replace('\n', ' ')) }
        wireguard?.let { add(stringResource(R.string.wireguard) to it) }
    }
    LabelValueBlock(rows)
}

/**
 * A two-column label/value block aligned with the card's content edge: labels share one column and
 * every value starts at the same x. Long values wrap inside the value column instead of moving it.
 */
@Composable
private fun LabelValueBlock(rows: List<Pair<String, String>>) {
    val density = LocalDensity.current
    val gap = with(density) { DashboardLayout.columnGap.roundToPx() }
    val rowGap = with(density) { DashboardLayout.barGap.roundToPx() }
    val colors = MaterialTheme.colorScheme
    val valueStyle = DashboardLayout.meta.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    Layout(
        content = {
            rows.forEach { (label, value) ->
                DashboardText(label, style = DashboardLayout.meta, color = colors.onSurfaceVariant)
                DashboardText(value, style = valueStyle, color = colors.onSurface)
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

@Composable
private fun Metric(label: String, value: String, description: String? = null, waiting: Boolean = false) {
    val semantics = if (description != null) Modifier.clearAndSetSemantics { contentDescription = description }
        else Modifier.semantics(mergeDescendants = true) {}
    Column(semantics, verticalArrangement = Arrangement.spacedBy(DashboardLayout.labelGap)) {
        MetricLabel(label)
        DashboardValue(if (waiting) "" else value, Modifier.revealInitialValue(waiting))
    }
}

private fun fittingColumns(maxColumns: Int, width: Dp, cellWidth: Dp, fontScale: Float): Int =
    minOf(maxColumns, (width.value / (cellWidth.value * fontScale)).toInt().coerceAtLeast(1))

/** Rows of equal-width cells, balanced so 6 cores use 3+3 rather than 4+2. */
@Composable
private fun MetricGrid(
    size: Int,
    maxColumns: Int,
    cellWidth: Dp,
    minColumns: Int = 1,
    cell: @Composable (Int) -> Unit,
) {
    if (size == 0) return
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            for (index in 0 until size) {
                Box { cell(index) }
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val fit = fittingColumns(maxColumns, width.toDp(), cellWidth, fontScale)
        val effectiveFit = minOf(maxOf(size, minColumns), fit)
        val rows = (size + effectiveFit - 1) / effectiveFit
        val count = if (rows == 1) maxOf(size, minOf(minColumns, fit)) else (size + rows - 1) / rows
        val colGap = DashboardLayout.columnGap.roundToPx()
        val rowGap = DashboardLayout.rowGap.roundToPx()
        val cellPx = (width - colGap * (count - 1)).coerceAtLeast(0) / count
        val childConstraints = Constraints(minWidth = cellPx, maxWidth = cellPx)
        val placeables = measurables.map { it.measure(childConstraints) }
        val rowHeights = IntArray(rows)
        for (i in placeables.indices) {
            val r = i / count
            if (placeables[i].height > rowHeights[r]) rowHeights[r] = placeables[i].height
        }
        val totalHeight = rowHeights.sum() + rowGap * (rows - 1).coerceAtLeast(0)
        layout(width, totalHeight) {
            var y = 0
            for (r in 0 until rows) {
                var x = 0
                val start = r * count
                val end = minOf(start + count, placeables.size)
                for (i in start until end) {
                    placeables[i].placeRelative(x, y)
                    x += cellPx + colGap
                }
                y += rowHeights[r] + rowGap
            }
        }
    }
}
