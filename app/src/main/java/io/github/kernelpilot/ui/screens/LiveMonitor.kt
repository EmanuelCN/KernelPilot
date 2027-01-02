package io.github.kernelpilot.ui.screens

import android.content.Intent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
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
import io.github.kernelpilot.monitor.ProcessSample
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.computedStateOf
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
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
import io.github.kernelpilot.ui.components.ActionTooltip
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
import io.github.kernelpilot.ui.components.ToolbarButton
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.theme.motion
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.RevealSearchPosition
import io.github.kernelpilot.ui.search.SearchAnchoredCard
import io.github.kernelpilot.ui.search.searchAnchor
import io.github.kernelpilot.ui.search.searchDetail
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    LOG(R.string.tab_kernel_log, 11),
    LOGCAT(R.string.tab_logcat, 12);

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
fun LiveMonitorScreen(
    modifier: Modifier = Modifier,
    onPerfMonOpened: (() -> Unit)? = null,
    shortcutTab: Int? = null,
    onRecording: () -> Unit = {},
) {
    // Read the saved tab from the warm in-memory copy for the first frame.
    val app = graph
    val perfMonPage = MonitorPage.PERFMON.ordinal
    val requestedTab = shortcutTab ?: LocalSearchLanding.current?.tab
    val start = remember(requestedTab) {
        if (onPerfMonOpened != null) perfMonPage else MonitorPage.fromPreference(requestedTab ?: app.liveMonitorStartTab.value).ordinal
    }
    fun toggleCompact(pref: Pref<Boolean>) {
        // A layout preference must survive leaving this destination as soon as it is tapped.
        app.scope.launch(start = CoroutineStart.UNDISPATCHED) { app.settings.toggle(pref) }
    }
    val pages = MonitorPage.entries
    val pager = rememberPagerState(initialPage = start) { pages.size }
    LaunchedEffect(onPerfMonOpened != null) {
        if (onPerfMonOpened != null) {
            pager.scrollToPage(perfMonPage)
            onPerfMonOpened()
        }
    }
    val kernelLog = rememberKernelLogSession(pager.targetPage == MonitorPage.LOG.ordinal)
    val logcat = rememberKernelLogSession(pager.targetPage == MonitorPage.LOGCAT.ordinal, logcat = true)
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
                MonitorPage.LOGCAT -> KernelLogTab(logcat, pager.settledPage == page && pager.currentPage == page)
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
fun SliderRow(label: String, current: Float, range: ClosedFloatingPointRange<Float>,
    format: (Float) -> String, modifier: Modifier = Modifier, onChange: (Float) -> Unit = {},
    horizontalPadding: Dp = Space.gutter + Space.l, verticalPadding: Dp = Space.s,
    onDone: (Float) -> Unit,
) {
    val state = remember(range) { SliderState(current, trackRange = range) }
    SideEffect(state, current) { state.value = current }
    Column(modifier.padding(horizontal = horizontalPadding, vertical = verticalPadding)) {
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
    val data = graph.processes.collectMonitorSample()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val openOptions = LocalSearchLanding.current?.anchor == "process_options"
    var sheet by rememberSaveable { mutableStateOf(openOptions) }
    var selected by remember { mutableStateOf<Processes.Row?>(null) }
    var sort by rememberSaveable { mutableStateOf(Processes.Sort.CPU_HIGH) }
    var filter by rememberSaveable { mutableStateOf(Processes.Filter.ALL) }
    val list = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        ProcessToolbar(filter, sort, onFilter = {
            if (filter != it) list.requestScrollToItem(0)
            filter = it
        }, onSort = {
            if (sort != it) list.requestScrollToItem(0)
            sort = it
        }, onSettings = { sheet = true })
        ProcessResults(data, root, list, filter, sort, Modifier.weight(1f)) { selected = it }
    }
    if (sheet) ProcessSettingsSheet { sheet = false }
    LaunchedEffect(root) {
        if (root != RootState.GRANTED) {
            selected = null
            confirmKill = null
        }
    }
    selected?.takeIf { root == RootState.GRANTED }?.let { snapshot ->
        val live = data.value?.rows?.find { it.pid == snapshot.pid && it.startTicks == snapshot.startTicks }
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
        val detailsRes = if (row.category == Processes.Category.USER_APP) R.string.process_kill_details
        else R.string.process_kill_system_details
        AppDialog(onDismissRequest = { confirmKill = null },
            title = { Text(stringResource(R.string.process_kill_title, row.name)) },
            text = { Text(stringResource(detailsRes, row.pid)) },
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

internal val MonitorToolbarHeight = 40.dp

@Composable
private fun ProcessToolbar(
    filter: Processes.Filter,
    sort: Processes.Sort,
    onFilter: (Processes.Filter) -> Unit,
    onSort: (Processes.Sort) -> Unit,
    onSettings: () -> Unit,
) {
    val filterLabel = filter.label()
    val sortLabel = sort.label()
    val settingsLabel = stringResource(R.string.process_settings)
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.s, bottom = Space.xs)) {
        val available = (maxWidth - MonitorToolbarHeight - Space.s * 2).coerceAtLeast(1.dp)
        val half = available / 2
        val (filterNeed, sortNeed) = remember(filterLabel, sortLabel, measurer, style, density) {
            with(density) {
                fun labelWidth(text: String) = measurer.measure(text, style, maxLines = 1).size.width.toDp() +
                    18.dp + Space.xs + (Space.m + Space.xs) * 2
                labelWidth(filterLabel) to labelWidth(sortLabel)
            }
        }
        val filterWidth = half + (filterNeed - half).coerceAtLeast(0.dp)
            .coerceAtMost((half - sortNeed).coerceAtLeast(0.dp)) -
            (sortNeed - half).coerceAtLeast(0.dp).coerceAtMost((half - filterNeed).coerceAtLeast(0.dp))
        val button = Modifier.fillMaxWidth().height(MonitorToolbarHeight)
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            FilterMenu(Icons.Rounded.FilterList, filterLabel, Processes.Filter.entries, filter, { it.label() },
                modifier = Modifier.width(filterWidth), buttonModifier = button, onSelect = onFilter)
            FilterMenu(Icons.AutoMirrored.Rounded.Sort, sortLabel, Processes.Sort.entries, sort, { it.label() },
                modifier = Modifier.weight(1f), buttonModifier = button, onSelect = onSort)
            ActionTooltip(settingsLabel, Modifier.size(MonitorToolbarHeight)) {
                ToolbarButton(onSettings, Modifier.fillMaxSize(), contentPadding = PaddingValues(0.dp)) {
                    Icon(Icons.Rounded.Settings, settingsLabel, Modifier.size(18.dp))
                }
            }
        }
    }
}

private data class ProcessRanking(
    val sample: ProcessSample?,
    val filter: Processes.Filter,
    val sort: Processes.Sort,
    val limit: Int,
    val browsing: Boolean,
)

@Composable
private fun ProcessResults(
    data: State<ProcessSample?>,
    root: RootState,
    list: LazyListState,
    filter: Processes.Filter,
    sort: Processes.Sort,
    modifier: Modifier,
    onSelect: (Processes.Row) -> Unit,
) {
    val appliedFilter by rememberUpdatedState(filter)
    val appliedSort by rememberUpdatedState(sort)
    val limit by rememberUpdatedState(pref(Settings.procMax).coerceIn(5, 200))
    val columnsLayout = pref(Settings.procColumnsLayout)
    val rows by produceState<List<Processes.Row>?>(null, data, list) {
        var previous: ProcessRanking? = null
        snapshotFlow {
            ProcessRanking(data.value, appliedFilter, appliedSort, limit, list.isScrollInProgress || list.canScrollBackward)
        }.collectLatest { input ->
            val oldRows = value.orEmpty()
            val keepOrder = input.browsing && previous?.filter == input.filter && previous?.sort == input.sort
            value = withContext(Dispatchers.Default) {
                input.sample?.rows?.asSequence()?.filter { input.filter.accepts(it.category) }
                    ?.sortedWith(input.sort.order())?.take(input.limit)?.toList()?.let { ranked ->
                        if (!keepOrder) ranked else {
                            val positions = oldRows.withIndex().associateBy { it.value.pid }
                            // Keep visible processes in place while browsing, with new ranks appended.
                            ranked.sortedBy { row ->
                                positions[row.pid]?.takeIf { it.value.startTicks == row.startTicks }?.index ?: Int.MAX_VALUE
                            }
                        }
                    }
            }
            previous = input
        }
    }
    Box(modifier.fillMaxWidth()) {
        val ranked = rows
        when {
            root == RootState.DENIED || root == RootState.UNAVAILABLE ->
                EmptyState(Icons.Rounded.Lock, stringResource(R.string.processes_need_root))
            ranked == null -> Loading()
            root != RootState.GRANTED -> EmptyState(Icons.Rounded.Lock, stringResource(R.string.processes_need_root))
            data.value?.available != true -> EmptyState(Icons.Rounded.Warning, stringResource(R.string.unavailable))
            ranked.isEmpty() -> EmptyState(Icons.Rounded.FilterList, stringResource(R.string.processes_empty_filter), Modifier.fillMaxSize())
            columnsLayout -> {
                val colors = MaterialTheme.colorScheme
                val fontScale = LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
                val pidWidth = 56.dp * fontScale
                val ramWidth = 72.dp * fontScale
                val cpuWidth = 52.dp * fontScale
                val sortByRam = sort == Processes.Sort.RAM_HIGH || sort == Processes.Sort.RAM_LOW
                val headerStyle = MaterialTheme.typography.labelSmall
                val valueStyle = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                Column(Modifier.fillMaxSize()) {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = Space.gutter)
                            .padding(top = Space.xs, bottom = Space.xs)
                            .padding(horizontal = Space.m),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        Text(stringResource(R.string.col_name), Modifier.weight(1f),
                            style = headerStyle, color = colors.onSurfaceVariant, maxLines = 1)
                        Text(stringResource(R.string.col_pid), Modifier.width(pidWidth),
                            style = headerStyle, color = colors.onSurfaceVariant, textAlign = TextAlign.End, maxLines = 1)
                        Text(stringResource(R.string.col_ram), Modifier.width(ramWidth),
                            style = headerStyle, color = if (sortByRam) colors.primary else colors.onSurfaceVariant,
                            textAlign = TextAlign.End, maxLines = 1)
                        Text(stringResource(R.string.col_cpu), Modifier.width(cpuWidth),
                            style = headerStyle, color = if (!sortByRam) colors.primary else colors.onSurfaceVariant,
                            textAlign = TextAlign.End, maxLines = 1)
                    }
                    LazyColumn(
                        Modifier.weight(1f).fillMaxWidth(), state = list,
                        contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter,
                            bottom = LocalToolbarClearance.current + Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.segment),
                    ) {
                        item(key = "process-list-start", contentType = "anchor") { Spacer(Modifier.height(1.dp)) }
                        items(ranked, key = { it.listKey }, contentType = { "process_column" }) { row ->
                            Surface(
                                onClick = { onSelect(row) },
                                shape = MaterialTheme.shapes.small,
                                color = colors.surfaceContainerLow,
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().heightIn(min = 44.dp)
                                        .padding(horizontal = Space.m, vertical = Space.s),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Space.s),
                                ) {
                                    Text(row.name, Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(row.pid.toString(), Modifier.width(pidWidth),
                                        style = valueStyle, color = colors.onSurfaceVariant,
                                        textAlign = TextAlign.End, maxLines = 1, softWrap = false)
                                    Text(Format.bytes(row.rssBytes), Modifier.width(ramWidth),
                                        style = valueStyle,
                                        color = if (sortByRam) colors.primary else colors.onSurfaceVariant,
                                        textAlign = TextAlign.End, maxLines = 1, softWrap = false)
                                    Text(Format.percent(row.cpu, 1), Modifier.width(cpuWidth),
                                        style = valueStyle,
                                        color = if (!sortByRam && row.cpu > 0f) colors.primary else colors.onSurfaceVariant,
                                        textAlign = TextAlign.End, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            }
            else -> LazyColumn(
                Modifier.fillMaxSize(), state = list,
                contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter, top = Space.xs,
                    bottom = LocalToolbarClearance.current + Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.segment),
            ) {
                item(key = "process-list-start", contentType = "anchor") { Spacer(Modifier.height(1.dp)) }
                itemsIndexed(ranked, key = { _, row -> row.listKey }, contentType = { _, _ -> "process" }) { index, row ->
                    val colors = MaterialTheme.colorScheme
                    val metaStyle = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                    Surface(
                        onClick = { onSelect(row) },
                        shape = ListItemDefaults.segmentedShapes(index, ranked.size).shape,
                        color = colors.surfaceContainer,
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.m),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.m),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                                Text(
                                    row.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${stringResource(R.string.process_row_pid, row.pid)} · ${row.state}",
                                    style = metaStyle,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            Column(
                                horizontalAlignment = Alignment.End,
                                verticalArrangement = Arrangement.spacedBy(Space.xxs),
                            ) {
                                Text(
                                    Format.percent(row.cpu, 1),
                                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                                    color = if (row.cpu > 0f) colors.primary else colors.onSurfaceVariant,
                                    maxLines = 1,
                                )
                                Text(
                                    Format.bytes(row.rssBytes),
                                    style = metaStyle,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val Processes.Row.listKey get() = "$pid:$startTicks"

@Composable
private fun ProcessSettingsSheet(onDismiss: () -> Unit) {
    val app = graph
    val interval = pref(Settings.procSampleMs)
    val limit = pref(Settings.procMax)
    val columnsLayout = pref(Settings.procColumnsLayout)
    val colors = MaterialTheme.colorScheme
    val toggleColors = ToggleButtonDefaults.colors(
        containerColor = colors.surfaceContainerHigh,
        contentColor = colors.onSurfaceVariant,
        checkedContainerColor = colors.secondaryContainer,
        checkedContentColor = colors.onSecondaryContainer,
    )
    fun setColumns(columns: Boolean) {
        app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            app.settings.set(Settings.procColumnsLayout, columns)
        }
    }
    AppSheet(onDismiss = onDismiss, allowPartialExpansion = true) { _ ->
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = Space.l)) {
            Text(stringResource(R.string.process_settings), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = Space.xl, vertical = Space.s).semantics { heading() })
            SliderRow(stringResource(R.string.sample_rate), interval.toFloat(), 500f..10_000f,
                { "${(it / 500).toLong() * 500} ms" }, horizontalPadding = Space.xl,
                modifier = Modifier.searchDetail(R.string.sample_rate)) { value ->
                app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    app.settings.set(Settings.procSampleMs, (value / 500).toLong() * 500L)
                }
            }
            SliderRow(stringResource(R.string.max_processes), limit.toFloat(), 5f..200f,
                { it.toInt().toString() }, horizontalPadding = Space.xl,
                modifier = Modifier.searchDetail(R.string.max_processes)) { value ->
                app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    app.settings.set(Settings.procMax, value.toInt())
                }
            }
            Column(
                Modifier.fillMaxWidth().searchDetail(R.string.process_layout)
                    .padding(horizontal = Space.xl, vertical = Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Text(stringResource(R.string.process_layout), style = MaterialTheme.typography.titleSmall)
                Row(
                    Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                ) {
                    ToggleButton(
                        checked = !columnsLayout,
                        onCheckedChange = { if (it) setColumns(false) },
                        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                        colors = toggleColors,
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                    ) {
                        Icon(Icons.Rounded.ViewAgenda, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.xs))
                        Text(stringResource(R.string.process_layout_rows))
                    }
                    ToggleButton(
                        checked = columnsLayout,
                        onCheckedChange = { if (it) setColumns(true) },
                        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton },
                        colors = toggleColors,
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                    ) {
                        Icon(Icons.Rounded.ViewColumn, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.xs))
                        Text(stringResource(R.string.process_layout_columns))
                    }
                }
            }
        }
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
    val openOptions = LocalSearchLanding.current?.anchor == "cpu_stats_options"
    var sheet by rememberSaveable { mutableStateOf(openOptions) }
    var settingsActive by rememberSaveable { mutableStateOf(openOptions) }
    var tick by remember { mutableIntStateOf(0) }
    val clusters = topo?.clusters.orEmpty()
    val pager = rememberPagerState { clusters.size.coerceAtLeast(1) }
    val clearance = LocalToolbarClearance.current
    val density = LocalDensity.current
    var selectorHeightPx by remember { mutableIntStateOf(0) }
    val selectorHeight = if (selectorHeightPx > 0) with(density) { selectorHeightPx.toDp() } else 48.dp
    val listBottomPadding = clearance + selectorHeight + Space.l
    Box(Modifier.fillMaxSize()) {
        HorizontalPager(
            pager, Modifier.fillMaxSize(), userScrollEnabled = false,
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
            else CpuResidency(cluster, reading, showDeep, showRare, bottomPadding = listBottomPadding)
        }
        ClusterSelector(
            clusters.map { it.name }, pager, settingsActive,
            onSettings = {
                settingsActive = true
                sheet = true
            },
            modifier = Modifier.align(Alignment.BottomCenter)
                .padding(horizontal = Space.gutter)
                .padding(bottom = clearance + Space.s)
                .onSizeChanged { selectorHeightPx = it.height },
        )
    }
    if (sheet) {
        AppSheet(
            onDismiss = {
                sheet = false
                settingsActive = false
            },
            onTargetOpenChange = { open -> settingsActive = open },
        ) { close ->
            Column(Modifier.navigationBarsPadding().padding(bottom = Space.l)) {
                Segment(0, 3, stringResource(R.string.reset_cluster_stats), modifier = Modifier.searchDetail(R.string.reset_cluster_stats), supporting = stringResource(R.string.reset_cluster_stats_hint), onClick = {
                    close {}
                    scope.launch {
                        val c = clusters.getOrNull(pager.currentPage) ?: return@launch
                        val r = graph.priv.run("echo 1 > ${q("${c.dir}/stats/reset")}")
                        snackbar.showSnackbar(if (r.ok) graph.app.getString(R.string.stats_reset_done) else graph.app.getString(R.string.stats_reset_failed, r.error))
                        tick++
                    }
                })
                SwitchSegment(1, 3, stringResource(R.string.show_deep_sleep), showDeep, { scope.launch { graph.settings.set(Settings.statsShowDeepSleep, it) } }, modifier = Modifier.searchDetail(R.string.show_deep_sleep))
                SwitchSegment(2, 3, stringResource(R.string.show_rare), showRare, { scope.launch { graph.settings.set(Settings.statsShowRare, it) } }, modifier = Modifier.searchDetail(R.string.show_rare))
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
    searchPosition: Int = -1,
    content: androidx.compose.foundation.lazy.grid.LazyGridScope.() -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val grid = rememberLazyGridState()
    if (LocalSearchLanding.current?.anchor != null) RevealSearchPosition(searchPosition) { grid.scrollToItem(it) }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(if (compact) 150.dp * fontScale else 310.dp),
        modifier = modifier.fillMaxSize(),
        state = grid,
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
private fun MonitorPlotPanel(anchor: String? = null, content: @Composable ColumnScope.() -> Unit) {
    SearchAnchoredCard(anchor) {
        val colors = MaterialTheme.colorScheme
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = searchCardColor(colors.surfaceContainer),
        ) {
            Column(Modifier.padding(horizontal = Space.m, vertical = Space.s),
                verticalArrangement = Arrangement.spacedBy(Space.xs), content = content)
        }
    }
}

@Composable
private fun MonitorPlotHeading(title: String, highlight: String, accentColor: Color = Color.Unspecified, dotColor: Color? = null) {
    val style = MaterialTheme.typography.titleSmallEmphasized
    val resolvedAccent = if (accentColor == Color.Unspecified) MaterialTheme.colorScheme.primary else accentColor
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            if (dotColor != null) Box(Modifier.size(6.dp).background(dotColor, CircleShape))
            Text(title, Modifier.semantics { heading() }, style = style, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(highlight, style = style.copy(fontFeatureSettings = "tnum"), color = resolvedAccent)
    }
}

@Composable
private fun MetricChartCard(
    title: String, value: String, lines: List<ChartLine>, unit: ChartUnit, window: Long,
    details: List<GraphDetail> = emptyList(),
    frequencyLine: ChartLine? = null,
    floor: Double = 0.0, min: Long? = null, max: Long? = null, plotHeight: Dp = 112.dp, anchor: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val extraPlotHeight = 64.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
    MonitorPlotPanel(anchor) {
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
private fun monitorClusterColor(cluster: String?): Color {
    val colors = MaterialTheme.colorScheme
    val ext = AppTheme.ext
    val lower = cluster.orEmpty().lowercase(java.util.Locale.US)
    return when {
        "prime" in lower -> ext.chartAlternate
        "big" in lower || "mid" in lower || "perf" in lower -> colors.primary
        "little" in lower || "small" in lower || "eff" in lower -> colors.secondary
        else -> ext.chartLine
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
    plotHeight: Dp = 66.dp,
    anchor: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val seriesColor = if (cluster != null) monitorClusterColor(cluster) else AppTheme.ext.chartLine
    val extraPlotHeight = 48.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
    MonitorPlotPanel(anchor) {
        MonitorPlotHeading(title, utilization, accentColor = seriesColor, dotColor = if (cluster != null) seriesColor else null)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(frequency, style = type.labelLarge.copy(fontFeatureSettings = "tnum"), color = colors.onSurfaceVariant)
            cluster?.let { Text(it, style = type.labelMedium, color = colors.onSurfaceVariant) }
        }
        LineChart(title, listOf(ChartLine(stringResource(R.string.usage), seriesColor) { history }), ChartUnit.PERCENT, window,
            Modifier.fillMaxWidth().height(plotHeight + extraPlotHeight), compact = true,
            showSummary = false, sampleAnimationMs = 160)
    }
}

@Composable
private fun line(label: String, data: () -> Series) = ChartLine(label, AppTheme.ext.chartLine, data = data)

@Composable
private fun clockReadings(current: String, min: Long?, max: Long?): List<GraphDetail> =
    listOf(GraphDetail(stringResource(R.string.monitor_clock_current), current)) + clockLimits(min, max)

@Composable
private fun clockLimits(
    min: Long?, max: Long?, hardware: Boolean = false, wholeMhz: Boolean = false,
): List<GraphDetail> = buildList {
    fun format(khz: Long): String =
        if (wholeMhz) formatInterconnectClock(khz, ChartUnit.KHZ_WHOLE_MHZ) else Format.mhzFromKhz(khz)
    min?.let {
        val label = if (hardware) R.string.hardware_min_freq else R.string.monitor_clock_min
        add(GraphDetail(stringResource(label), format(it)))
    }
    max?.let {
        val label = if (hardware) R.string.hardware_max_freq else R.string.monitor_clock_max
        add(GraphDetail(stringResource(label), format(it)))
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

/** Show the first sample during entry, then hold ongoing updates until the menu is resumed. */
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
                    if (value == null || lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) value = sample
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
    val ready by remember(cpu, graphics) { computedStateOf { cpu.value != null || graphics.value != null } }
    if (!ready) { Loading(); return }
    val window = windowMs(30)
    val hasGpu by remember(graphics) { computedStateOf { graphics.value?.value != null } }
    val usage = stringResource(R.string.usage)
    val frequency = stringResource(R.string.frequency)
    val clockColor = AppTheme.ext.chartAlternate
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = Space.gutter + Space.xs, end = Space.gutter, top = Space.xxs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).searchAnchor("cpu_monitor")) {
                Text(stringResource(if (compact) R.string.chart_utilization_history else R.string.monitor_utilization),
                    Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmallEmphasized)
                if (compact) {
                    val windowSec = (window / 1000L).coerceAtLeast(1L)
                    val windowLabel = if (windowSec >= 120L && windowSec % 60L == 0L) "${windowSec / 60L}m" else "${windowSec}s"
                    Text(
                        stringResource(R.string.chart_compact_scale_window, windowLabel),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            CompactModeButton(compact, stringResource(if (compact) R.string.chart_show_detailed else R.string.chart_show_compact),
                onClick = onToggleCompact)
        }
        key(compact) {
            val target = LocalSearchLanding.current?.anchor
            val searchPosition = if (target == null) -1 else {
                val position by remember(target, cpu, compact, hasGpu, topology) {
                    derivedStateOf {
                        val cores = cpu.value?.cores.orEmpty()
                        val hasNotice = cores.any { it.online } && cores.none { it.load != null }
                        if (target == "gpu") {
                            if (!hasGpu) -1 else if (compact) cores.size + if (hasNotice) 1 else 0 else 0
                        } else {
                            val coreId = target.removePrefix("cpu_").toIntOrNull()
                            if (coreId == null) -1
                            else if (compact) cores.sortedBy { it.cpu }.indexOfFirst { it.cpu == coreId }
                                .takeIf { it >= 0 }?.plus(if (hasNotice) 1 else 0) ?: -1
                            else {
                                val orderedKeys = buildList {
                                    if (hasGpu) add("gpu")
                                    if (hasNotice) add("cpu_load")
                                    for ((cluster, group) in cores.groupBy { topology?.clusterOf(it.cpu)?.name }) {
                                        add("cluster_$cluster")
                                        group.forEach { add("cpu_${it.cpu}") }
                                    }
                                }
                                orderedKeys.indexOf(target)
                            }
                        }
                    }
                }
                position
            }
            MonitorGrid(Modifier.weight(1f), compact = compact, searchPosition = searchPosition) {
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
                    MetricChartCard(stringResource(R.string.chart_gpu), gpuMetric(Format.gpuLoad(gpu.load), gpu.utilizationIssue),
                        listOf(line(usage) { gpu.history }), ChartUnit.PERCENT, window,
                        details,
                        frequencyLine = ChartLine(frequency, clockColor) { gpu.frequencyHistory },
                        min = gpu.minKhz, max = gpu.maxKhz, plotHeight = 128.dp, anchor = "gpu")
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
                            core.history, window, cluster = topology?.clusterOf(core.cpu)?.name, anchor = "cpu_${core.cpu}",
                        )
                    }
                    if (hasGpu) item("gpu", span = { GridItemSpan(maxLineSpan) }, contentType = "compact_plot") {
                        val gpu = graphics.value?.value ?: return@item
                        CompactUtilizationPlot(
                            stringResource(R.string.chart_gpu), gpuMetric(Format.gpuLoad(gpu.load), gpu.utilizationIssue),
                            gpuMetric(Format.gpuClock(gpu.freqKhz), gpu.frequencyIssue), gpu.history, window, plotHeight = 82.dp, anchor = "gpu",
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
                                min = core.minKhz, max = core.maxKhz, plotHeight = 128.dp, anchor = "cpu_${core.cpu}")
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
    val cache = mem?.zswap
    val hasZswap = swap?.zswapEnabled == true || (cache?.poolBytes ?: 0) > 0 || (cache?.storedBytes ?: 0) > 0
    val target = LocalSearchLanding.current?.anchor
    val searchPosition = if (target == null) -1 else buildList {
        add("ram")
        swap?.devices.orEmpty().forEach { add(it.kind.name) }
        if (hasZswap) add("zswap")
    }.indexOf(target)
    MonitorGrid(searchPosition = searchPosition) {
        item("ram", contentType = "metric_chart") {
            val utilization = Format.percent(used?.let { it * 100f / (total ?: 1L).coerceAtLeast(1) })
            MetricChartCard(stringResource(R.string.tab_ram), utilization,
                listOf(line(usedLabel) { mem?.history ?: Series.EMPTY }), ChartUnit.PERCENT, window,
                listOf(
                    GraphDetail(usedLabel, capacity(used?.times(1024))),
                    GraphDetail(totalLabel, capacity(total?.times(1024))),
                    GraphDetail(stringResource(R.string.available_memory), capacity(free?.times(1024))),
                ), plotHeight = plotHeight, anchor = "ram")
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
                val algorithms = device.compressionAlgorithms
                if (device.compressionSavingsPercent != null) {
                    val savings = Format.percent(device.compressionSavingsPercent, decimals = 1)
                    add(GraphDetail(stringResource(R.string.zram_compression_savings),
                        if (algorithms == null) savings else stringResource(R.string.zram_savings_with_algorithm, savings, algorithms)))
                } else if (algorithms != null) {
                    add(GraphDetail(stringResource(R.string.zram_compression_algorithm), algorithms))
                }
            }
            val swapColor = if (device.kind == SwapKind.ZRAM) AppTheme.ext.chartAlternate else AppTheme.ext.chartLine
            MetricChartCard(stringResource(label), Format.percent(device.usedKb * 100f / device.totalKb),
                listOf(ChartLine(usedLabel, swapColor) { device.history }), ChartUnit.PERCENT, window, details, plotHeight = plotHeight, anchor = device.kind.name)
        }
        if (hasZswap) item("zswap", contentType = if (cache?.poolBytes != null) "metric_chart" else "notice") {
            val title = stringResource(R.string.zswap_cache_title)
            val details = listOfNotNull(cache?.storedBytes?.let {
                GraphDetail(stringResource(R.string.zswap_stored), capacity(it))
            })
            if (cache?.poolBytes != null) {
                MetricChartCard(title, capacity(cache.poolBytes), listOf(line(title) { cache.history }),
                    ChartUnit.BYTES, window, details, floor = 1024.0 * 1024, plotHeight = plotHeight, anchor = "zswap")
            } else {
                MonitorPlotPanel("zswap") {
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

internal val Bus.ClockDomain.frequencyChartUnit: ChartUnit
    get() = if (this == Bus.ClockDomain.L3 || this == Bus.ClockDomain.L3_1) ChartUnit.KHZ_WHOLE_MHZ else ChartUnit.KHZ

internal fun formatInterconnectClock(khz: Long?, unit: ChartUnit): String =
    if (unit == ChartUnit.KHZ_WHOLE_MHZ) {
        ChartMath.format(unit, khz?.takeIf { it > 0 }?.toDouble() ?: Double.NaN)
    } else Format.mhzFromKhz(khz, exact = true)

@Composable
internal fun ufsClockLabel(device: String, multiple: Boolean): String =
    if (multiple) stringResource(R.string.ufs_clock_device, device) else stringResource(R.string.ufs_clock)

@Composable
private fun DramIoTab() {
    val monitor = graph.monitor
    val busReading by monitor.bus.collectReading()
    val storage by monitor.blockIo.collectMonitorSample()
    val ufsSample by monitor.ufs.collectMonitorSample()
    val ufs = ufsSample.orEmpty()
    val bus = busReading?.value
    val nodes = bus?.nodes
    val window = windowMs()
    val colors = MaterialTheme.colorScheme
    val frequency = stringResource(R.string.frequency)
    val read = stringResource(R.string.read_speed)
    val write = stringResource(R.string.write_speed)
    if (busReading == null && storage == null && ufs.isEmpty()) { Loading(); return }
    val hasBus = nodes?.hasPrimaryReading == true
    val domains = bus?.clockHistories?.keys.orEmpty()
    val hasStorage = storage?.readBps != null || storage?.writeBps != null
    val target = LocalSearchLanding.current?.anchor
    val searchPosition = if (target == null) -1 else buildList {
        if (hasBus) add("bus")
        domains.forEach { add(it.name) }
        ufs.forEach { add("ufs.${it.device}") }
        if (hasStorage) add("storage")
    }.indexOf(target)
    MonitorGrid(searchPosition = searchPosition) {
        if (bus != null) {
            if (hasBus) item("bus", contentType = "metric_chart") {
                val isTransferRate = nodes.dataRatePath != null
                val title = when {
                    isTransferRate -> stringResource(R.string.dram_transfer_rate)
                    bus.bandwidth -> stringResource(R.string.ddr_bandwidth_vote_title)
                    nodes.isMif -> stringResource(R.string.mif_clock_title)
                    nodes.isVote -> stringResource(R.string.ddr_clock_vote)
                    else -> stringResource(R.string.chart_bus_freq, bus.name)
                }
                val current = when {
                    isTransferRate -> bus.dataRate?.let { stringResource(R.string.megatransfers_per_second, it) } ?: "—"
                    bus.bandwidth -> bus.curKhz?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                    else -> Format.mhzFromKhz(bus.curKhz, exact = true)
                }
                val unit = when {
                    isTransferRate -> ChartUnit.MTS
                    bus.bandwidth -> ChartUnit.MBPS
                    else -> ChartUnit.KHZ
                }
                val details = when {
                    isTransferRate -> emptyList()
                    bus.bandwidth -> listOfNotNull(
                        bus.minKhz?.let { GraphDetail(stringResource(R.string.min_speed), stringResource(R.string.ddr_mbps, it)) },
                        bus.maxKhz?.let { GraphDetail(stringResource(R.string.max_speed), stringResource(R.string.ddr_mbps, it)) },
                    )
                    else -> clockLimits(bus.minKhz, bus.maxKhz, nodes.isMif)
                }
                MetricChartCard(title, current, listOf(line(title) { bus.history }), unit, window, details,
                    floor = 100.0, min = bus.minKhz.takeIf { unit == ChartUnit.KHZ },
                    max = bus.maxKhz.takeIf { unit == ChartUnit.KHZ }, anchor = "bus")
            }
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
                val unit = if (bandwidth) ChartUnit.MBPS else domain.frequencyChartUnit
                val reading = if (bandwidth) current?.let { stringResource(R.string.ddr_mbps, it) } ?: "—"
                    else formatInterconnectClock(current, unit)
                val details = if (bandwidth) emptyList() else clockLimits(min, max,
                    hardware = clock?.voters.isNullOrEmpty(), wholeMhz = unit == ChartUnit.KHZ_WHOLE_MHZ)
                MetricChartCard(stringResource(label), reading,
                    listOf(line(if (bandwidth) stringResource(R.string.ddr_bandwidth_vote) else frequency) {
                        bus.clockHistories[domain] ?: Series.EMPTY
                    }), unit, window, details, min = min.takeUnless { bandwidth }, max = max.takeUnless { bandwidth }, anchor = domain.name)
            }
        }
        items(ufs, key = { "ufs.${it.device}" }, contentType = { "metric_chart" }) { drive ->
            val title = ufsClockLabel(drive.device, ufs.size > 1)
            MetricChartCard(title, Format.mhzFromKhz(drive.clockKhz, exact = true), listOf(line(frequency) { drive.history }),
                ChartUnit.KHZ, window, emptyList(), anchor = "ufs.${drive.device}")
        }
        if (hasStorage) item("storage", contentType = "metric_chart") {
            val rate = (storage?.readBps ?: 0.0) + (storage?.writeBps ?: 0.0)
            MetricChartCard(stringResource(R.string.chart_io), ChartMath.format(ChartUnit.BYTES_PER_SEC, rate),
                listOf(ChartLine(read, colors.primary) { storage?.readHistory ?: Series.EMPTY },
                    ChartLine(write, AppTheme.ext.chartAlternate, dashed = LocalThemeAppearance.current == ThemeAppearance.Amoled) {
                        storage?.writeHistory ?: Series.EMPTY
                    }),
                ChartUnit.BYTES_PER_SEC, window,
                listOf(GraphDetail(stringResource(R.string.storage_busy), Format.percent(storage?.busy)),
                    GraphDetail(read, ChartMath.format(ChartUnit.BYTES_PER_SEC, storage?.readBps ?: Double.NaN)),
                    GraphDetail(write, ChartMath.format(ChartUnit.BYTES_PER_SEC, storage?.writeBps ?: Double.NaN))),
                floor = 64.0 * 1024, anchor = "storage")
        }
        if (busReading != null && !hasBus && domains.isEmpty() && !hasStorage && ufs.isEmpty()) item("empty", contentType = "notice") {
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
                    val activations = pluralStringResource(R.plurals.activations,
                        source.activeCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), source.activeCount)
                    if (grid) CompactMetricCard(source.name, duration, activations, uniform = true)
                    else WakelockRow(index, sources.size, source.name, "$duration · $activations")
                }
            }
        }
    }
}

@Composable
private fun WakelockRow(index: Int, count: Int, name: String, details: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter)
            .padding(bottom = if (index < count - 1) Space.segment else 0.dp),
        shape = ListItemDefaults.segmentedShapes(index, count).shape,
        color = searchCardColor(colors.surfaceContainer),
    ) {
        Column(Modifier.padding(horizontal = Space.gutter, vertical = 10.dp)
            .semantics(mergeDescendants = true) {}) {
            Text(name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
            Text(details, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 6, overflow = TextOverflow.Ellipsis)
        }
    }
}
