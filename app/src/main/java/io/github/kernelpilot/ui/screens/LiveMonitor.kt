package io.github.kernelpilot.ui.screens

import android.content.Intent
import androidx.core.net.toUri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TextButton
import io.github.kernelpilot.monitor.ProcessTermination
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.FilterMenu
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Wakelocks
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Processes
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.ui.components.ChartLine
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartUnit
import io.github.kernelpilot.ui.components.CompactCards
import io.github.kernelpilot.ui.components.CompactMetricCard
import io.github.kernelpilot.ui.components.CompactModeButton
import io.github.kernelpilot.ui.components.ClusterSelector
import io.github.kernelpilot.ui.components.LineChart
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.SwapKind
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.KeyValue
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.ResolvedText
import io.github.kernelpilot.ui.components.ResultTransition
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.theme.motion
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// Keep the stored preference IDs stable. Removed destinations resolve to their new parent.
internal enum class MonitorPage(val label: Int, val preferenceId: Int) {
    PERFMON(R.string.tab_perfmon, 0),
    PROCESSES(R.string.tab_processes, 1),
    CPU_STATS(R.string.tab_cpu_stats, 3),
    HARDWARE(R.string.tab_cpu_gpu, 2),
    MEMORY(R.string.tab_memory_monitor, 5),
    DRAM_IO(R.string.tab_dram_io, 7),
    WAKES(R.string.tab_wakelocks, 9),
    SENSORS(R.string.tab_thermal, 10),
    LOG(R.string.tab_kernel_log, 11);

    companion object {
        fun fromPreference(id: Int): MonitorPage = when (id) {
            4 -> HARDWARE
            6 -> MEMORY
            8 -> DRAM_IO
            else -> entries.firstOrNull { it.preferenceId == id } ?: PERFMON
        }
    }
}

/** Pages are composed only while visible, so each tab samples only while shown. */
@Composable
fun LiveMonitorScreen(modifier: Modifier = Modifier, onRecording: () -> Unit = {}) {
    // Read the saved tab from the warm in-memory copy for the first frame.
    val app = graph
    val start = remember { app.liveMonitorStartTab.value }
    fun toggleCompact(pref: Pref<Boolean>) {
        // A layout preference must survive leaving this destination as soon as it is tapped.
        app.scope.launch(start = CoroutineStart.UNDISPATCHED) { app.settings.toggle(pref) }
    }
    val pages = MonitorPage.entries
    val pager = rememberPagerState(initialPage = MonitorPage.fromPreference(start).ordinal) { pages.size }
    val logPage = MonitorPage.LOG.ordinal
    val kernelLog = rememberKernelLogSession(pager.targetPage == logPage)
    ScreenScaffold(
        modifier = modifier, belowBar = {
            ExpressiveTabs(pager, pages.map { it.label })
        },
    ) { pad ->
        HorizontalPager(pager, Modifier.padding(top = pad.calculateTopPadding()).fillMaxSize(),
            beyondViewportPageCount = 0, key = { pages[it].preferenceId }) { page ->
            when (pages[page]) {
                MonitorPage.PERFMON -> PerfMonTab(onRecording)
                MonitorPage.HARDWARE -> CpuGpuTab(pref(Settings.monitorCpuGpuCompact)) {
                    toggleCompact(Settings.monitorCpuGpuCompact)
                }
                MonitorPage.MEMORY -> MemoryMonitorTab()
                MonitorPage.DRAM_IO -> DramIoTab()
                MonitorPage.CPU_STATS -> CpuStatsTab()
                MonitorPage.PROCESSES -> ProcessesTab()
                MonitorPage.WAKES -> WakelocksTab(pref(Settings.monitorWakelocksCompact)) {
                    toggleCompact(Settings.monitorWakelocksCompact)
                }
                MonitorPage.SENSORS -> ThermalTab(pref(Settings.fahrenheit), pref(Settings.monitorSensorsCompact)) {
                    toggleCompact(Settings.monitorSensorsCompact)
                }
                MonitorPage.LOG -> KernelLogTab(kernelLog, pager.settledPage == page && pager.currentPage == page)
            }
        }
    }
}

@Composable
private fun <T> pref(p: Pref<T>): T {
    val app = graph
    return remember(app, p) { app.settings.flow(p) }
        .collectAsStateWithLifecycle(app.settingsSnapshot.value?.get(p.key) ?: p.default).value
}

@Composable
private fun PerfMonTab(onRecording: () -> Unit) {
    val preferences by graph.settingsSnapshot.collectAsStateWithLifecycle()
    val saved = preferences ?: return Loading(Modifier.fillMaxSize())
    fun <T> value(pref: Pref<T>): T = saved[pref.key] ?: pref.default

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by PerfMonService.running.collectAsStateWithLifecycle()
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (AndroidSettings.canDrawOverlays(ctx)) PerfMonService.start(ctx)
    }
    fun <T> set(p: Pref<T>, v: T) = scope.launch { graph.settings.set(p, v) }
    val refresh = value(Settings.refreshMs)
    val opacity = value(Settings.perfmonOpacity)
    DisposableEffect(Unit) {
        onDispose {
            PerfMonService.endOpacityPreview()
            PerfMonService.endSizePreview(true)
            PerfMonService.endSizePreview(false)
        }
    }
    val width = value(Settings.perfmonWidthDp).takeIf { it > 0 } ?: Settings.perfmonWidthDp.default
    val height = value(Settings.perfmonHeightDp).takeIf { it > 0 } ?: Settings.perfmonHeightDp.default
    var intervalSheet by remember { mutableStateOf(false) }
    var slidersExpanded by rememberSaveable { mutableStateOf(false) }
    val appearanceMotion = motion
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.l)) {
        section(R.string.perfmon_app_performance)
        item("performance_recording") {
            Segment(0, 1, stringResource(R.string.performance_recording),
                supporting = stringResource(R.string.performance_recording_summary), onClick = onRecording,
                trailing = { Icon(Icons.Rounded.ChevronRight, contentDescription = null) })
        }
        section(R.string.perfmon_window)
        item {
            SwitchSegment(0, 2, stringResource(R.string.perfmon_window), enabled, supporting = stringResource(R.string.perfmon_window_summary), onChange = { on ->
                if (on && !AndroidSettings.canDrawOverlays(ctx)) {
                    overlayLauncher.launch(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${ctx.packageName}".toUri()))
                } else {
                    if (on) PerfMonService.start(ctx) else PerfMonService.stop(ctx)
                }
            })
        }
        item { Segment(1, 2, stringResource(R.string.refresh_interval), supporting = stringResource(R.string.refresh_interval_value, refresh), onClick = { intervalSheet = true }) }
        section(R.string.appearance)
        item("perfmon_appearance") {
            val state = stringResource(if (slidersExpanded) R.string.appearance_expanded else R.string.appearance_collapsed)
            Column {
                Segment(0, 1, stringResource(R.string.appearance_sliders),
                    modifier = Modifier.semantics { stateDescription = state },
                    onClick = { slidersExpanded = !slidersExpanded },
                    trailing = { Icon(if (slidersExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null) },
                )
                Spacer(Modifier.height(Space.xs))
                AnimatedVisibility(
                    visible = slidersExpanded,
                    enter = appearanceMotion.enterExpand(Alignment.Top),
                    exit = appearanceMotion.exitCollapse(Alignment.Top),
                ) {
                    Surface(
                        // Collapse the gap below the sliders as part of the same animation.
                        modifier = Modifier.fillMaxWidth().padding(start = Space.gutter, end = Space.gutter, bottom = Space.xs),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        Column {
                            SliderRow(stringResource(R.string.window_opacity), opacity, 0.2f..1f, { "${(it * 100).roundToInt()}%" },
                                onChange = PerfMonService::previewOpacity, horizontalPadding = Space.l) { value ->
                                scope.launch {
                                    try {
                                        graph.settings.set(Settings.perfmonOpacity, PerfMonService.windowOpacity(value))
                                    } finally {
                                        PerfMonService.endOpacityPreview(value)
                                    }
                                }
                            }
                            for (horizontal in listOf(true, false)) {
                                val label = if (horizontal) R.string.width else R.string.height
                                val size = if (horizontal) width else height
                                val range = if (horizontal) 80f..360f else 120f..600f
                                SliderRow(stringResource(label), size.toFloat(), range, { "${it.roundToInt()} dp" },
                                    onChange = { PerfMonService.previewSize(horizontal, it.roundToInt()) }, horizontalPadding = Space.l) { value ->
                                    val dp = value.roundToInt()
                                    scope.launch {
                                        try {
                                            graph.settings.set(if (horizontal) Settings.perfmonWidthDp else Settings.perfmonHeightDp, dp)
                                        } finally {
                                            PerfMonService.endSizePreview(horizontal, dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Segment(0, 1, stringResource(R.string.restore_defaults), onClick = {
                    scope.launch {
                        graph.settings.set(Settings.perfmonOpacity, Settings.perfmonOpacity.default)
                        graph.settings.set(Settings.perfmonWidthDp, Settings.perfmonWidthDp.default)
                        graph.settings.set(Settings.perfmonHeightDp, Settings.perfmonHeightDp.default)
                        graph.settings.set(Settings.refreshMs, Settings.refreshMs.default)
                    }
                })
            }
        }
        section(R.string.components_visibility)
        val comps = listOf(
            Settings.perfmonCpus to R.string.comp_cpus, Settings.perfmonClusters to R.string.comp_clusters, Settings.perfmonFreq to R.string.comp_freq,
            Settings.perfmonLoad to R.string.comp_load, Settings.perfmonTemp to R.string.comp_temp,
            Settings.perfmonBatteryTemp to R.string.battery_temperature,
            Settings.perfmonGpu to R.string.comp_gpu, Settings.perfmonRam to R.string.comp_ram,
            Settings.perfmonBus to R.string.memory_interconnect,
            Settings.perfmonFps to R.string.comp_fps,
            Settings.perfmonPower to R.string.perfmon_power,
        )
        itemsIndexed(comps) { i, (p, label) ->
            val v = value(p)
            SwitchSegment(i, comps.size, stringResource(label), v, onChange = { set(p, it) },
                supporting = when (p) {
                    Settings.perfmonFps -> stringResource(R.string.fps_hint)
                    Settings.perfmonPower -> stringResource(R.string.perfmon_power_hint)
                    else -> null
                })
        }
    }
    if (intervalSheet) ChoiceSheet(stringResource(R.string.refresh_interval), listOf(500L, 1000L, 2000L, 3000L, 5000L), refresh, { "$it ms" },
        { v -> scope.launch { graph.settings.set(Settings.refreshMs, v) }; intervalSheet = false }, { intervalSheet = false })
}

@Composable
fun SliderRow(label: String, current: Float, range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String, onChange: (Float) -> Unit = {},
    horizontalPadding: Dp = Space.gutter + Space.l, onDone: (Float) -> Unit,
) {
    val state = remember(range) { SliderState(current, trackRange = range) }
    SideEffect(state, current) { state.value = current }
    Column(Modifier.padding(horizontal = horizontalPadding, vertical = Space.s)) {
        Row {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            SliderReadout(state, format)
        }
        Slider(state = state, modifier = Modifier.motionFrameRate(state.isDragging), onValueChange = { state.value = it; onChange(it) }, onValueChangeFinished = { onDone(state.value) })
    }
}

@Composable
private fun SliderReadout(state: SliderState, format: (Float) -> String) {
    val formatter by rememberUpdatedState(format)
    val label by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) { formatter(state.value) }
    }
    Text(label, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
}

@Composable
fun <T> ChoiceSheet(title: String, options: List<T>, current: T, label: (T) -> String, onPick: (T) -> Unit, onDismiss: () -> Unit) {
    AppSheet(onDismiss) { close ->
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = Space.xl, vertical = Space.s))
        LazyColumn(Modifier.navigationBarsPadding().padding(bottom = Space.l)) {
            itemsIndexed(options) { i, o ->
                Segment(i, options.size, label(o), onClick = { close { onPick(o) } },
                    leading = { androidx.compose.material3.RadioButton(selected = o == current, onClick = null) })
            }
        }
    }
}

@Composable
private fun ProcessesTab() {
    val scope = rememberCoroutineScope()
    val terminate = remember { ProcessTermination(graph.app, graph.priv) }
    val snackbar = LocalSnackbar.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    var confirmKill by remember { mutableStateOf<Processes.Row?>(null) }
    val data by graph.processes.collectMonitorSample()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    var sheet by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Processes.Row?>(null) }
    var sort by rememberSaveable { mutableStateOf(Processes.Sort.CPU_HIGH) }
    var filter by rememberSaveable { mutableStateOf(Processes.Filter.ALL) }
    val limit = pref(Settings.procMax).coerceIn(5, 200)
    val list = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        val d = data
        when {
            d == null -> io.github.kernelpilot.ui.components.Loading()
            root != RootState.GRANTED -> EmptyState(Icons.Rounded.Lock, stringResource(R.string.processes_need_root))
            !d.available -> EmptyState(Icons.Rounded.Warning, stringResource(R.string.unavailable))
            else -> Column {
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = Space.gutter, vertical = Space.xxs),
                    horizontalArrangement = Arrangement.spacedBy(Space.s), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                    FilterMenu(Icons.Rounded.FilterList, filter.label(), Processes.Filter.entries, filter, { it.label() }) { filter = it }
                    FilterMenu(Icons.AutoMirrored.Rounded.Sort, sort.label(), Processes.Sort.entries, sort, { it.label() }) { sort = it }
                }
                ResultTransition(filter to sort, Modifier.weight(1f)) { (appliedFilter, appliedSort), current ->
                    val rows = remember(d, appliedFilter, appliedSort, limit) {
                        d.rows.asSequence().filter { appliedFilter.accepts(it.category) }
                            .sortedWith(appliedSort.order()).take(limit).toList()
                    }
                    LaunchedEffect(appliedFilter, appliedSort) { list.requestScrollToItem(0) }
                    if (rows.isEmpty()) EmptyState(Icons.Rounded.FilterList, stringResource(R.string.processes_empty_filter), Modifier.fillMaxSize())
                    else LazyColumn(
                        Modifier.fillMaxSize(), state = list,
                        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.xs, bottom = LocalToolbarClearance.current + 88.dp),
                        verticalArrangement = Arrangement.spacedBy(Space.segment),
                    ) {
                        // A stable first item keeps the top pinned when the highest-ranked process changes.
                        item(key = "process-list-start", contentType = "anchor") { Spacer(Modifier.height(1.dp)) }
                        items(rows, key = { "${it.pid}:${it.startTicks}" }, contentType = { "process" }) { row ->
                            Surface(
                                onClick = { if (current) selected = row },
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Column(Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m)) {
                                    Text(row.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val details = stringResource(R.string.process_row_summary, row.pid,
                                        Format.percent(row.cpu, 1), Format.bytes(row.rssBytes))
                                    Text(details, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = Space.xs))
                                }
                            }
                        }
                    }
                }
            }
        }
        ExtendedFloatingActionButton(onClick = { sheet = true }, icon = { Icon(Icons.Rounded.Settings, null) }, text = { Text(stringResource(R.string.settings)) },
            modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = LocalToolbarClearance.current).padding(Space.l))
    }
    if (sheet) {
        val s = pref(Settings.procSampleMs); val m = pref(Settings.procMax)
        AppSheet(onDismiss = { sheet = false }, allowPartialExpansion = true) { _ ->
            Column(Modifier.navigationBarsPadding().padding(bottom = Space.l)) {
                SliderRow(stringResource(R.string.sample_rate), s.toFloat(), 500f..10_000f, { "${(it / 500).toLong() * 500} ms" }) { v -> scope.launch { graph.settings.set(Settings.procSampleMs, (v / 500).toLong() * 500) } }
                SliderRow(stringResource(R.string.max_processes), m.toFloat(), 5f..200f, { it.toInt().toString() }) { v -> scope.launch { graph.settings.set(Settings.procMax, v.toInt()) } }
            }
        }
    }
    LaunchedEffect(root) {
        if (root != RootState.GRANTED) {
            selected = null
            confirmKill = null
        }
    }
    selected?.takeIf { root == RootState.GRANTED }?.let { snapshot ->
        val live = data?.rows?.find { it.pid == snapshot.pid && it.startTicks == snapshot.startTicks }
        val row = live ?: snapshot
        val canKill by produceState(false, live?.pid, live?.startTicks, live?.uid, live?.name, live?.category) {
            value = live != null && terminate.canKill(live)
        }
        AppSheet(onDismiss = { selected = null }) { close ->
            Column(Modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = Space.s).navigationBarsPadding()) {
                Text(stringResource(R.string.process_details), style = MaterialTheme.typography.titleLargeEmphasized)
                Text(row.name, style = AppTheme.ext.mono, modifier = Modifier.padding(vertical = Space.m))
                KeyValue(stringResource(R.string.col_pid), row.pid.toString())
                row.uid?.let { KeyValue(stringResource(R.string.col_uid), it.toString()) }
                row.parentPid?.let { KeyValue(stringResource(R.string.parent_pid), it.toString()) }
                KeyValue(stringResource(R.string.process_state), row.state)
                row.threads?.let { KeyValue(stringResource(R.string.process_threads), it.toString()) }
                KeyValue(stringResource(R.string.col_cpu), Format.percent(row.cpu, 1))
                KeyValue(stringResource(R.string.col_ram), Format.bytes(row.rssBytes))
                if (live != null && canKill) {
                    Button(
                        onClick = { close { confirmKill = row } },
                        modifier = Modifier.fillMaxWidth().padding(top = Space.l),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer),
                    ) { Text(stringResource(R.string.process_kill)) }
                }
                Spacer(Modifier.height(Space.l))
            }
        }
    }
    confirmKill?.takeIf { root == RootState.GRANTED }?.let { row ->
        AppDialog(onDismissRequest = { confirmKill = null },
            title = { Text(stringResource(R.string.process_kill_title, row.name)) },
            text = { Text(stringResource(R.string.process_kill_details, row.pid)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmKill = null
                        scope.launch {
                            val result = terminate.kill(row)
                            val message = when (result) {
                                ProcessTermination.Result.Signalled -> resources.getString(R.string.process_kill_success, row.pid)
                                ProcessTermination.Result.Protected -> resources.getString(R.string.process_kill_protected)
                                ProcessTermination.Result.Changed -> resources.getString(R.string.process_kill_changed)
                                is ProcessTermination.Result.Failed -> resources.getString(R.string.process_kill_failed, result.reason)
                            }
                            snackbar.showSnackbar(message)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError),
                ) { Text(stringResource(R.string.process_kill)) }
            },
            dismissButton = { TextButton(onClick = { confirmKill = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun Processes.Filter.label() = stringResource(when (this) {
    Processes.Filter.ALL -> R.string.process_filter_all
    Processes.Filter.APPS -> R.string.process_filter_apps
    Processes.Filter.USER_APPS -> R.string.process_filter_user
    Processes.Filter.SYSTEM_APPS -> R.string.process_filter_system
    Processes.Filter.NATIVE -> R.string.process_filter_native
})

@Composable
private fun Processes.Sort.label() = stringResource(when (this) {
    Processes.Sort.CPU_HIGH -> R.string.process_sort_cpu_high
    Processes.Sort.CPU_LOW -> R.string.process_sort_cpu_low
    Processes.Sort.RAM_HIGH -> R.string.process_sort_ram_high
    Processes.Sort.RAM_LOW -> R.string.process_sort_ram_low
})

@Composable
private fun CpuStatsTab() {
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val topo by produceState(graph.cachedTopology()) { value = graph.topology() }
    val showDeep = pref(Settings.statsShowDeepSleep)
    val showRare = pref(Settings.statsShowRare)
    var sheet by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val clusters = topo?.clusters.orEmpty()
    val pager = rememberPagerState { clusters.size.coerceAtLeast(1) }
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(
            pager, Modifier.weight(1f).fillMaxWidth(), userScrollEnabled = false,
            key = { clusters.getOrNull(it)?.key.orEmpty() },
        ) { page ->
            val cluster = clusters.getOrNull(page)
            val states by produceState<List<Pair<Long, Long>>?>(null, cluster, tick, topo != null) {
                if (cluster != null) {
                    while (true) {
                        value = Parse.timeInState(graph.io.read("${cluster.dir}/stats/time_in_state"))
                        delay(2000)
                    }
                } else if (topo != null) {
                    value = emptyList()
                }
            }
            val reading = states
            if (reading == null) Loading(Modifier.fillMaxSize())
            else CpuResidency(cluster, reading, showDeep, showRare)
        }
        ClusterSelector(clusters.map { it.name }, pager, sheet, onSettings = { sheet = true },
            modifier = Modifier.padding(bottom = LocalToolbarClearance.current).padding(Space.m))
    }
    if (sheet) {
        AppSheet({ sheet = false }) { close ->
            Column(Modifier.navigationBarsPadding().padding(bottom = Space.l)) {
                Segment(0, 3, stringResource(R.string.reset_cluster_stats), supporting = stringResource(R.string.reset_cluster_stats_hint), onClick = {
                    close {}
                    scope.launch {
                        val c = clusters.getOrNull(pager.currentPage) ?: return@launch
                        val r = graph.priv.run("echo 1 > ${q("${c.dir}/stats/reset")}")
                        snackbar.showSnackbar(if (r.ok) graph.app.getString(R.string.stats_reset_done) else graph.app.getString(R.string.stats_reset_failed, r.error))
                        tick++
                    }
                })
                SwitchSegment(1, 3, stringResource(R.string.show_deep_sleep), showDeep, { scope.launch { graph.settings.set(Settings.statsShowDeepSleep, it) } })
                SwitchSegment(2, 3, stringResource(R.string.show_rare), showRare, { scope.launch { graph.settings.set(Settings.statsShowRare, it) } })
            }
        }
    }
}

@Composable
private fun windowMs(samples: Int = 60): Long = graph.monitor.intervalMs.collectAsStateWithLifecycle().value * samples

@Composable
private fun MonitorGrid(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    content: androidx.compose.foundation.lazy.grid.LazyGridScope.() -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (compact) 150.dp * fontScale else 310.dp),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter,
            top = if (compact) Space.xxs else Space.s, bottom = LocalToolbarClearance.current + Space.l),
        horizontalArrangement = Arrangement.spacedBy(if (compact) Space.s else Space.m),
        verticalArrangement = Arrangement.spacedBy(Space.s),
        content = content,
    )
}

@Composable
private fun MonitorSection(title: String) {
    Text(title, Modifier.padding(start = Space.xs, top = Space.xs).semantics { heading() },
        style = MaterialTheme.typography.titleMediumEmphasized, color = MaterialTheme.colorScheme.onSurface)
}

private data class GraphDetail(val name: String, val value: String)

@Composable
private fun MonitorPlotPanel(content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainer,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.44f)),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(Space.xxs), content = content)
    }
}

@Composable
private fun MonitorPlotHeading(title: String, highlight: String) {
    val style = MaterialTheme.typography.titleSmallEmphasized
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, Modifier.semantics { heading() }, style = style)
        Text(highlight, style = style.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun MetricChartCard(
    title: String, value: String, lines: List<ChartLine>, unit: ChartUnit, window: Long,
    details: List<GraphDetail> = emptyList(),
    frequencyLine: ChartLine? = null,
    floor: Double = 0.0, min: Long? = null, max: Long? = null, plotHeight: Dp = 112.dp,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val extraPlotHeight = 64.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
    MonitorPlotPanel {
        MonitorPlotHeading(title, value)
        if (details.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.m),
                verticalArrangement = Arrangement.spacedBy(Space.xxs),
            ) {
                details.forEach { detail ->
                    Row(Modifier.alignByBaseline(), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(detail.name, Modifier.alignByBaseline(), style = type.labelSmall, color = colors.onSurfaceVariant)
                        Text(detail.value, Modifier.alignByBaseline(),
                            style = type.labelMediumEmphasized.copy(fontFeatureSettings = "tnum"))
                    }
                }
            }
        }
        LineChart(title, lines, unit, window,
            Modifier.fillMaxWidth().padding(top = Space.xs).height(plotHeight + extraPlotHeight),
            floor = floor, frequencyMin = min, frequencyMax = max, frequencyLine = frequencyLine,
            showSummary = false, sampleAnimationMs = 160)
    }
}

@Composable
private fun CompactUtilizationPlot(
    title: String,
    utilization: String,
    frequency: String,
    history: Series,
    window: Long,
    cluster: String? = null,
    plotHeight: Dp = 69.dp,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val extraPlotHeight = 48.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
    MonitorPlotPanel {
        MonitorPlotHeading(title, utilization)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(frequency, style = type.labelLarge.copy(fontFeatureSettings = "tnum"), color = colors.onSurfaceVariant)
            cluster?.let { Text(it, style = type.labelMedium, color = colors.onSurfaceVariant) }
        }
        LineChart(title, listOf(line(stringResource(R.string.usage)) { history }), ChartUnit.PERCENT, window,
            Modifier.fillMaxWidth().height(plotHeight + extraPlotHeight), compact = true,
            showSummary = false, sampleAnimationMs = 160)
    }
}

@Composable
private fun line(label: String, data: () -> Series) = ChartLine(label, AppTheme.ext.chartLine, data)

@Composable
private fun clockReadings(current: String, min: Long?, max: Long?): List<GraphDetail> =
    listOf(GraphDetail(stringResource(R.string.monitor_clock_current), current)) + clockLimits(min, max)

@Composable
private fun clockLimits(min: Long?, max: Long?, hardware: Boolean = false): List<GraphDetail> = buildList {
    min?.let {
        val label = if (hardware) R.string.hardware_min_freq else R.string.monitor_clock_min
        add(GraphDetail(stringResource(label), Format.mhzFromKhz(it)))
    }
    max?.let {
        val label = if (hardware) R.string.hardware_max_freq else R.string.monitor_clock_max
        add(GraphDetail(stringResource(label), Format.mhzFromKhz(it)))
    }
}

private data class MonitorReading<T>(val value: T?)

@Composable
private fun <T> SharedFlow<T?>.collectReading(): State<MonitorReading<T>?> {
    val readings = remember(this) { map { MonitorReading<T>(it) } }
    val initial = remember(this) {
        val cache = replayCache
        if (cache.isEmpty()) null else MonitorReading(cache.last())
    }
    return readings.collectMonitorSample(initial)
}

@Composable
internal fun <T> SharedFlow<T>.collectMonitorSample(): State<T?> =
    collectMonitorSample(remember(this) { replayCache.lastOrNull() })

/** Keep the sampling subscription while the entry is STARTED. Publish only once it owns the UI. */
@Composable
private fun <T> Flow<T>.collectMonitorSample(initial: T): State<T> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(initial, this, lifecycle) {
        var latest = value
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val resume = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) value = latest
            }
            lifecycle.addObserver(resume)
            try {
                collect { sample ->
                    latest = sample
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) value = sample
                }
            } finally {
                lifecycle.removeObserver(resume)
            }
        }
    }
}

@Composable
private fun CpuGpuTab(compact: Boolean, onToggleCompact: () -> Unit) {
    val app = graph
    val cpu = app.monitor.cpu.collectMonitorSample()
    val graphics = app.monitor.gpu.collectReading()
    val topology by produceState(app.cachedTopology(), app) { value = app.topology() }
    val root by app.priv.state.collectAsStateWithLifecycle()
    val ready by remember(cpu, graphics) { derivedStateOf { cpu.value != null || graphics.value != null } }
    if (!ready) { Loading(); return }
    val window = windowMs(30)
    val hasGpu by remember(graphics) { derivedStateOf { graphics.value?.value != null } }
    val usage = stringResource(R.string.usage)
    val frequency = stringResource(R.string.frequency)
    val clockColor = MaterialTheme.colorScheme.tertiary
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = Space.gutter + Space.xs, end = Space.gutter, top = Space.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(if (compact) R.string.chart_utilization_history else R.string.monitor_utilization),
                Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmallEmphasized)
            CompactModeButton(compact, stringResource(if (compact) R.string.chart_show_detailed else R.string.chart_show_compact),
                onClick = onToggleCompact)
        }
        key(compact) {
            MonitorGrid(Modifier.weight(1f), compact = compact) {
                val cores = cpu.value?.cores.orEmpty()
                if (!compact && hasGpu) item("gpu", contentType = "metric_chart") {
                    val gpu = graphics.value?.value ?: return@item
                    val current = gpuMetric(Format.gpuClock(gpu.freqKhz), gpu.frequencyIssue)
                    val details = buildList {
                        add(GraphDetail(stringResource(R.string.monitor_clock_current), current))
                        gpu.minKhz?.let {
                            add(GraphDetail(stringResource(R.string.min_freq), Format.mhzFromKhz(it)))
                        }
                        gpu.maxKhz?.let {
                            add(GraphDetail(stringResource(R.string.max_freq), Format.mhzFromKhz(it)))
                        }
                        if (gpu.hasRequestedFloor) {
                            gpu.thermalMaxKhz?.takeIf { it != gpu.maxKhz }?.let {
                                add(GraphDetail(stringResource(R.string.gpu_thermal_max_freq), Format.mhzFromKhz(it)))
                            }
                        }
                    }
                    MetricChartCard(stringResource(R.string.chart_gpu), gpuMetric(Format.percent(gpu.load), gpu.utilizationIssue),
                        listOf(line(usage) { gpu.history }), ChartUnit.PERCENT, window,
                        details,
                        frequencyLine = ChartLine(frequency, clockColor) { gpu.frequencyHistory },
                        min = gpu.minKhz, max = gpu.maxKhz, plotHeight = 128.dp)
                }
                if (cores.any { it.online } && cores.none { it.load != null }) {
                    item("cpu_load", span = { GridItemSpan(maxLineSpan) }, contentType = "notice") {
                        val label = when (root) {
                            RootState.DENIED, RootState.UNAVAILABLE -> R.string.load_needs_root
                            RootState.GRANTED -> R.string.unavailable
                            else -> R.string.metric_waiting
                        }
                        Text(stringResource(label), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (compact) {
                    items(cores.sortedBy { it.cpu }, key = { it.cpu }, contentType = { "compact_plot" }) { core ->
                        CompactUtilizationPlot(
                            "CPU ${core.cpu}", Format.percent(core.load),
                            if (core.online) Format.mhzFromKhz(core.freqKhz) else stringResource(R.string.offline),
                            core.history, window, cluster = topology?.clusterOf(core.cpu)?.name,
                        )
                    }
                    if (hasGpu) item("gpu", span = { GridItemSpan(maxLineSpan) }, contentType = "compact_plot") {
                        val gpu = graphics.value?.value ?: return@item
                        CompactUtilizationPlot(
                            stringResource(R.string.chart_gpu), gpuMetric(Format.percent(gpu.load), gpu.utilizationIssue),
                            gpuMetric(Format.gpuClock(gpu.freqKhz), gpu.frequencyIssue), gpu.history, window, plotHeight = 82.dp,
                        )
                    }
                } else {
                    cores.groupBy { topology?.clusterOf(it.cpu)?.name }.forEach { (cluster, group) ->
                        item("cluster_" + cluster, span = { GridItemSpan(maxLineSpan) }, contentType = "heading") {
                            MonitorSection(cluster ?: stringResource(R.string.tab_cpu))
                        }
                        items(group, key = { it.cpu }, contentType = { "metric_chart" }) { core ->
                            val current = if (core.online) Format.mhzFromKhz(core.freqKhz) else stringResource(R.string.offline)
                            MetricChartCard("CPU ${core.cpu}", Format.percent(core.load),
                                listOf(line(usage) { core.history }), ChartUnit.PERCENT, window,
                                clockReadings(current, core.minKhz, core.maxKhz),
                                frequencyLine = ChartLine(frequency, clockColor) { core.frequencyHistory },
                                min = core.minKhz, max = core.maxKhz, plotHeight = 128.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryMonitorTab() {
    val monitor = graph.monitor
    val mem by monitor.memory.collectMonitorSample()
    val swap by monitor.swaps.collectMonitorSample()
    val window = windowMs()
    val plotHeight = 154.dp
    fun capacity(bytes: Long?): String = ChartMath.format(ChartUnit.BYTES, bytes?.toDouble() ?: Double.NaN)
    val total = mem?.totalKb
    val free = mem?.availKb
    val used = if (total != null && free != null) total - free else null
    val usedLabel = stringResource(R.string.used)
    val totalLabel = stringResource(R.string.total)
    if (mem == null && swap == null) { Loading(); return }
    MonitorGrid {
        item("ram", contentType = "metric_chart") {
            val utilization = Format.percent(used?.let { it * 100f / (total ?: 1L).coerceAtLeast(1) })
            MetricChartCard(stringResource(R.string.tab_ram), utilization,
                listOf(line(usedLabel) { mem?.history ?: Series.EMPTY }), ChartUnit.PERCENT, window,
                listOf(
                    GraphDetail(usedLabel, capacity(used?.times(1024))),
                    GraphDetail(totalLabel, capacity(total?.times(1024))),
                    GraphDetail(stringResource(R.string.available_memory), capacity(free?.times(1024))),
                ), plotHeight = plotHeight)
        }
        items(swap?.devices.orEmpty(), key = { it.kind.name }, contentType = { "metric_chart" }) { device ->
            val label = when (device.kind) {
                SwapKind.ZRAM -> R.string.tab_zram
                SwapKind.VBSWAP -> R.string.vbswap_title
                SwapKind.SWAP -> R.string.swap_title
            }
            val details = buildList {
                add(GraphDetail(usedLabel, capacity(device.usedKb * 1024)))
                add(GraphDetail(totalLabel, capacity(device.totalKb * 1024)))
                device.residentBytes?.let { add(GraphDetail(stringResource(R.string.zram_physical_ram), capacity(it))) }
            }
            MetricChartCard(stringResource(label), Format.percent(device.usedKb * 100f / device.totalKb),
                listOf(line(usedLabel) { device.history }), ChartUnit.PERCENT, window, details, plotHeight = plotHeight)
        }
        val cache = mem?.zswap
        if (swap?.zswapEnabled == true || (cache?.poolBytes ?: 0) > 0 || (cache?.storedBytes ?: 0) > 0) item("zswap", contentType = if (cache?.poolBytes != null) "metric_chart" else "notice") {
            val title = stringResource(R.string.zswap_cache_title)
            val details = listOfNotNull(cache?.storedBytes?.let {
                GraphDetail(stringResource(R.string.zswap_stored), capacity(it))
            })
            if (cache?.poolBytes != null) {
                MetricChartCard(title, capacity(cache.poolBytes), listOf(line(title) { cache.history }),
                    ChartUnit.BYTES, window, details, floor = 1024.0 * 1024, plotHeight = plotHeight)
            } else {
                MonitorPlotPanel {
                    Text(title, style = MaterialTheme.typography.titleSmallEmphasized)
                    Text(stringResource(R.string.memory_cache_stats_unavailable), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

internal fun Bus.Nodes?.memoryTabLabel(): Int = when {
    this?.isMif == true -> R.string.memory_mif
    this?.isDramController == true -> R.string.memory_dram_controller
    this?.isBandwidth == true && this.clocks.isEmpty() -> R.string.memory_bandwidth
    this?.cur == null && this?.clocks?.isNotEmpty() == true -> R.string.tab_memory
    else -> R.string.tab_ddr
}

@Composable
internal fun memoryTabLabel(): Int {
    val app = graph
    val root by app.priv.state.collectAsStateWithLifecycle()
    val bus by produceState(app.monitor.cachedBusNodes(), app, root) { value = app.monitor.busNodes() }
    return bus.memoryTabLabel()
}

@Composable
private fun DramIoTab() {
    val monitor = graph.monitor
    val busReading by monitor.bus.collectReading()
    val storage by monitor.blockIo.collectMonitorSample()
    val bus = busReading?.value
    val nodes = monitor.cachedBusNodes()
    val window = windowMs()
    val colors = MaterialTheme.colorScheme
    val frequency = stringResource(R.string.frequency)
    val read = stringResource(R.string.read_speed)
    val write = stringResource(R.string.write_speed)
    if (busReading == null && storage == null) { Loading(); return }
    MonitorGrid {
        if (bus != null) {
            if (bus.dataRate != null || bus.curKhz != null || nodes?.isVote == true) item("bus", contentType = "metric_chart") {
                val rate = bus.dataRate
                val title = when {
                    rate != null -> stringResource(R.string.dram_transfer_rate)
                    bus.bandwidth -> stringResource(R.string.ddr_bandwidth_vote_title)
                    nodes?.isMif == true -> stringResource(R.string.mif_clock_title)
                    nodes?.isVote == true -> stringResource(R.string.ddr_clock_vote)
                    else -> stringResource(R.string.chart_bus_freq, bus.name)
                }
                val current = when {
                    rate != null -> stringResource(R.string.megatransfers_per_second, rate)
                    bus.bandwidth -> bus.curKhz?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                    else -> Format.mhzFromKhz(bus.curKhz, exact = true)
                }
                val unit = when {
                    rate != null -> ChartUnit.MTS
                    bus.bandwidth -> ChartUnit.MBPS
                    else -> ChartUnit.KHZ
                }
                val details = when {
                    rate != null -> emptyList()
                    bus.bandwidth -> listOfNotNull(
                        bus.minKhz?.let { GraphDetail(stringResource(R.string.min_speed), stringResource(R.string.ddr_mbps, it)) },
                        bus.maxKhz?.let { GraphDetail(stringResource(R.string.max_speed), stringResource(R.string.ddr_mbps, it)) },
                    )
                    else -> clockLimits(bus.minKhz, bus.maxKhz, nodes?.isMif == true)
                }
                MetricChartCard(title, current, listOf(line(title) { bus.history }), unit, window, details,
                    floor = 100.0, min = bus.minKhz.takeIf { unit == ChartUnit.KHZ },
                    max = bus.maxKhz.takeIf { unit == ChartUnit.KHZ })
            }
            val domains = bus.clockHistories.keys
            items(domains.toList(), key = { it.name }, contentType = { "metric_chart" }) { domain ->
                val clock = nodes?.clocks?.firstOrNull { it.domain == domain }
                val bandwidth = domain in bus.bandwidthDomains
                val label = when (domain) {
                    Bus.ClockDomain.LLCC -> if (bandwidth) R.string.llcc_bandwidth_vote else R.string.llcc_clock_vote
                    Bus.ClockDomain.L3 -> if (bandwidth) R.string.l3_bandwidth_vote else R.string.l3_clock_vote
                    Bus.ClockDomain.L3_1 -> R.string.l3_secondary_vote
                    Bus.ClockDomain.INT -> R.string.internal_bus_clock
                    Bus.ClockDomain.CCI -> R.string.cci_clock
                }
                val min = clock?.minKhz
                val max = clock?.maxKhz
                val current = bus.clocks[domain]
                val unit = if (bandwidth) ChartUnit.MBPS else ChartUnit.KHZ
                val reading = if (bandwidth) current?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                    else Format.mhzFromKhz(current, exact = true)
                val details = if (bandwidth) emptyList() else clockLimits(min, max, hardware = clock?.voters.isNullOrEmpty())
                MetricChartCard(stringResource(label), reading,
                    listOf(line(if (bandwidth) stringResource(R.string.ddr_bandwidth_vote) else frequency) {
                        bus.clockHistories[domain] ?: Series.EMPTY
                    }), unit, window, details, min = min.takeUnless { bandwidth }, max = max.takeUnless { bandwidth })
            }
        }
        if (storage?.readBps != null || storage?.writeBps != null) item("storage", contentType = "metric_chart") {
            val rate = (storage?.readBps ?: 0.0) + (storage?.writeBps ?: 0.0)
            MetricChartCard(stringResource(R.string.chart_io), ChartMath.format(ChartUnit.BYTES_PER_SEC, rate),
                listOf(ChartLine(read, colors.primary) { storage?.readHistory ?: Series.EMPTY },
                    ChartLine(write, colors.tertiary) { storage?.writeHistory ?: Series.EMPTY }),
                ChartUnit.BYTES_PER_SEC, window,
                listOf(GraphDetail(stringResource(R.string.storage_busy), Format.percent(storage?.busy)),
                    GraphDetail(read, ChartMath.format(ChartUnit.BYTES_PER_SEC, storage?.readBps ?: Double.NaN)),
                    GraphDetail(write, ChartMath.format(ChartUnit.BYTES_PER_SEC, storage?.writeBps ?: Double.NaN))),
                floor = 64.0 * 1024)
        }
        if (bus?.let { it.curKhz != null || it.dataRate != null || it.clocks.isNotEmpty() } != true &&
            storage?.readBps == null && storage?.writeBps == null) item("empty", contentType = "notice") {
            Text(stringResource(R.string.not_available_device), Modifier.padding(Space.m))
        }
    }
}

@Composable
private fun WakelocksTab(compact: Boolean, onToggleCompact: () -> Unit) {
    val w by graph.monitor.wakelocks.collectMonitorSample()
    val sample = w
    val root by graph.priv.state.collectAsStateWithLifecycle()
    if (sample == null) { io.github.kernelpilot.ui.components.Loading(); return }
    if (sample.status != Wakelocks.Status.AVAILABLE || sample.sources.isEmpty()) {
        val message = when (sample.status) {
            Wakelocks.Status.PERMISSION -> if (root == RootState.GRANTED) R.string.access_denied else R.string.wakelocks_need_root
            Wakelocks.Status.UNSUPPORTED -> R.string.wakelocks_unsupported
            Wakelocks.Status.UNAVAILABLE -> R.string.wakelocks_unavailable
            Wakelocks.Status.AVAILABLE -> R.string.wakelocks_empty
        }
        EmptyState(Icons.Rounded.Lock, stringResource(message))
        return
    }
    val list = rememberLazyGridState()
    val sources = sample.sources
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = Space.gutter + Space.xs, end = Space.gutter, top = Space.xxs, bottom = Space.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.all_wakelocks), Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
            CompactModeButton(compact, stringResource(if (compact) R.string.wakelocks_show_list else R.string.wakelocks_show_grid),
                onClick = onToggleCompact)
        }
        ResultTransition(compact, Modifier.weight(1f)) { grid, _ ->
            CompactCards(grid, list, bottomPadding = 48.dp) {
                itemsIndexed(sources, key = { _, source -> source.name }, contentType = { _, _ -> grid }) { index, source ->
                    val duration = Format.duration(source.totalMs)
                    val activations = stringResource(R.string.activations, source.activeCount)
                    if (grid) CompactMetricCard(source.name, duration, activations, uniform = true)
                    else Segment(index, sources.size, source.name, supporting = "$duration · $activations")
                }
            }
        }
    }
}
