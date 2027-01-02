package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryReader
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import android.content.pm.ApplicationInfo
import android.os.Process
import android.text.format.DateFormat
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.monitor.AndroidBatteryHistory
import io.github.kernelpilot.monitor.MonitorAccess
import io.github.kernelpilot.monitor.MonitorSetup
import io.github.kernelpilot.ui.nav.BatteryApps
import io.github.kernelpilot.ui.nav.BatteryDetails
import io.github.kernelpilot.ui.nav.BatteryPower
import io.github.kernelpilot.ui.nav.BatterySessions
import io.github.kernelpilot.ui.nav.BatterySettings
import io.github.kernelpilot.ui.nav.ChargingSettings
import io.github.kernelpilot.ui.nav.Route
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import io.github.kernelpilot.ui.components.LauncherIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.Attribution
import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatteryHistorySession
import io.github.kernelpilot.monitor.BatteryHistoryStore
import io.github.kernelpilot.monitor.BatterySample
import io.github.kernelpilot.monitor.BatteryStatsAccess
import io.github.kernelpilot.monitor.BatteryStatsParser
import io.github.kernelpilot.monitor.BatteryUsage
import io.github.kernelpilot.monitor.ChargingHistory
import io.github.kernelpilot.monitor.HistorySegment
import io.github.kernelpilot.monitor.IntervalStats
import io.github.kernelpilot.monitor.StatsSnapshot
import io.github.kernelpilot.monitor.StatsSnapshotStore
import io.github.kernelpilot.monitor.UidStat
import io.github.kernelpilot.monitor.chargingHistory
import io.github.kernelpilot.monitor.charging
import io.github.kernelpilot.ui.components.submenuInsets
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.AppSheet
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.ResolvedText
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.revealInitialValue
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchDetail
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Everything the Battery monitor shows, shared by its overview and detail screens. Android's own
 * report and history are read on demand through the app's root shell (or the ADB grant), so none
 * of this depends on KernelPilot's background monitor; its recorded points only add current and
 * temperature readings and extend history further back than Android keeps it.
 */
@Immutable
internal data class UsageData(
    /** Android's history merged with the monitor's own, without overlap. */
    val history: List<BatterySample>,
    /** The monitor's own points, for current and power readings. */
    val own: List<BatterySample>,
    val snapshots: List<StatsSnapshot>,
    /** Null while the privileged report is still loading. */
    val live: BatteryUsage.Load?,
    val android: BatteryUsage.History?,
    val monitoring: Boolean,
    val now: Long,
    val battery: BatteryNow?,
)

/** Wake the history reader on a real charge transition, without polling it at the live meter rate. */
private fun chargingState(ctx: Context): Flow<Boolean> = batteryStates(ctx).map { it?.charging == true }.distinctUntilChanged()

internal fun batteryStates(ctx: Context): Flow<BatteryNow?> = callbackFlow {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            BatteryReader.state(intent)?.let { trySend(it) }
        }
    }
    val sticky = ContextCompat.registerReceiver(ctx, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED)
    trySend(sticky?.let(BatteryReader::state))
    awaitClose { ctx.unregisterReceiver(receiver) }
}.distinctUntilChanged()

private fun usageData(ctx: Context, previousChart: UsageData?): Flow<UsageData> = flow {
    val dir = ctx.filesDir
    var android = graph.batteryUsage.cachedHistory()
    var previous = previousChart
    var firstRead = true
    while (true) {
        coroutineScope {
            val battery = BatteryReader.batteryIntent(ctx)?.let(BatteryReader::state)
            val chargingChanged = previous?.let { it.battery?.charging != battery?.charging } == true
            val history = async {
                when {
                    chargingChanged -> graph.batteryUsage.history(maxAgeMs = 0)
                    firstRead -> graph.batteryUsage.history(maxAgeMs = 15_000)
                    else -> graph.batteryUsage.history()
                }
            }
            val monitoring = graph.settingsSnapshot.value?.let {
                it[Settings.batteryService.key] ?: Settings.batteryService.default
            } ?: graph.settings.get(Settings.batteryService)
            val cached = previous
            // A return visit can paint the same recorded samples while we check the service file.
            // Recompute the window for this visit and never reuse an old attribution report.
            val preview = cached?.takeIf {
                firstRead && !chargingChanged && it.android === android && it.monitoring == monitoring &&
                    it.history.isNotEmpty() && it.battery?.level == battery?.level
            }?.copy(now = System.currentTimeMillis(), battery = battery, snapshots = emptyList(), live = null)
            if (preview != null) emit(preview)
            val own = BatteryHistoryStore.read(File(dir, BatteryHistoryStore.FILE)).let { samples ->
                cached?.own?.takeIf { it == samples } ?: samples
            }
            fun data(source: BatteryUsage.History?, cached: UsageData?): UsageData {
                val androidSamples = (source as? BatteryUsage.History.Ok)?.history?.samples.orEmpty()
                val merged = if (cached != null && cached.android === source && cached.own === own) cached.history
                    else AndroidBatteryHistory.merge(androidSamples, own)
                return UsageData(merged, own, cached?.snapshots.orEmpty(), cached?.live, source, monitoring,
                    System.currentTimeMillis(), battery)
            }
            // The on-device history and current level can render before the privileged dump.
            val initial = when {
                !firstRead -> previous
                preview != null && preview.own === own -> preview
                else -> data(android, preview).also { emit(it) }
            }
            android = history.await()
            val chart = if (firstRead && initial != null && android === initial.android) initial
                else data(android, initial).also { emit(it) }
            // Attribution I/O competes with the history dump and is unnecessary for the graph.
            val snapshots = async { StatsSnapshotStore.read(File(dir, StatsSnapshotStore.FILE)) }
            val live = graph.batteryUsage.get()
            emit(chart.copy(live = live, snapshots = snapshots.await()).also { previous = it })
        }
        firstRead = false
        delay(60_000)
    }
}.flowOn(Dispatchers.IO)

internal enum class Range(val label: Int) {
    SESSION(R.string.range_since_charge), DAY(R.string.range_24h), WEEK(R.string.range_7d);

    companion object {
        fun fromPreference(value: String) = entries.firstOrNull { it.name == value } ?: SESSION
    }
}

internal enum class FullChargeRange { MATCHED, FALLBACK }

internal data class Window(val from: Long, val to: Long, val fullCharge: FullChargeRange? = null)

internal data class BatteryVisit(
    val id: Long = 0,
    val session: BatteryHistorySession? = null,
    val period: Pair<Long, Long>? = null,
) {
    val chargingSession get() = session?.takeIf { it.powered }?.start
}

/** The preference survives app launches. Historical and custom selections belong to one visit. */
internal object BatterySelection {
    private val selection = MutableStateFlow(BatteryVisit())
    val visit: StateFlow<BatteryVisit> = selection.asStateFlow()
    private var shared: StateFlow<BatteryView?>? = null

    fun enter() = selection.update { BatteryVisit(id = it.id + 1) }
    fun selectSession(session: BatteryHistorySession) =
        selection.update { it.copy(session = session, period = null) }
    fun selectRange() = selection.update { it.copy(session = null, period = null) }
    fun selectPeriod(period: Pair<Long, Long>?) = selection.update { it.copy(period = period) }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun view(ctx: Context): StateFlow<BatteryView?> = synchronized(this) {
        shared ?: run {
            var lastChart: UsageData? = null
            var prepared: BatteryView? = null
            combine(
                graph.priv.state.map { it == RootState.GRANTED }.distinctUntilChanged(),
                visit.map { it.id }.distinctUntilChanged(),
                chargingState(ctx),
            ) { _, id, _ -> id }.flatMapLatest { id ->
                usageData(ctx, lastChart).map { data ->
                    lastChart = data
                    id to data
                }
            }.combine(
                combine(graph.settings.flow(Settings.batteryPeriod), graph.settings.flow(Settings.batterySinceFullCharge),
                    visit, ::Triple),
            ) { (id, data), (preference, sinceFullCharge, current) ->
                if (id == current.id) {
                    derive(data, Range.fromPreference(preference), sinceFullCharge, current, prepared).also { prepared = it }
                } else null
            }.flowOn(Dispatchers.Default)
                .stateIn(graph.scope, SharingStarted.WhileSubscribed(5_000), null)
                .also { shared = it }
        }
    }

    internal fun derive(d: UsageData, range: Range, sinceFullCharge: Boolean, visit: BatteryVisit,
        previous: BatteryView?): BatteryView {
        val sameHistory = previous != null && previous.data.history === d.history
        val segments = if (sameHistory) previous.segments else BatteryHistoryAnalysis.segments(d.history)
        val sessions = if (sameHistory && previous.data.now == d.now) previous.sessions
            else BatteryHistoryAnalysis.sessionsFromSegments(segments, d.now).sortedByDescending { it.start }
        val window = window(d, range, visit.session?.start, sessions, sinceFullCharge)
        val interval = visit.period ?: window?.let { it.from to it.to }
        val sameInterval = previous != null && previous.interval == interval
        val stats = if (sameHistory && sameInterval) previous.stats
            else interval?.let { BatteryHistoryAnalysis.statsFromSegments(segments, it.first, it.second) }
        val apps = if (sameInterval && previous.data.snapshots === d.snapshots && previous.data.live === d.live)
            previous.attribution else interval?.let { attribution(d, it) } ?: sinceReset(d)
        val power = if (sameInterval && previous.data.own === d.own) previous.sampledPower else sampledPower(d.own, interval)
        val charging = if (sameHistory && previous.sessions == sessions && previous.data.own === d.own &&
            previous.data.battery?.charging == d.battery?.charging && previous.chargingSession == visit.chargingSession) {
            previous.charging
        } else chargingHistory(segments, sessions, d.own, d.battery?.charging == true, visit.chargingSession)
        return BatteryView(visit.id, d, window, interval, stats, apps, sessions, power, segments, charging, visit.chargingSession)
    }
}

/** Derived state of the current selection, computed once per data or selection change. */
@Immutable
internal data class BatteryView(
    val visitId: Long,
    val data: UsageData,
    val window: Window?,
    val interval: Pair<Long, Long>?,
    val stats: IntervalStats?,
    val attribution: Attribution?,
    val sessions: List<BatteryHistorySession>,
    val sampledPower: SampledPower,
    val segments: List<HistorySegment>,
    val charging: ChargingHistory?,
    val chargingSession: Long?,
)

@Composable
internal fun rememberBatteryView(): BatteryView? {
    val ctx = LocalContext.current
    val view by remember { BatterySelection.view(ctx.applicationContext) }.collectAsStateWithLifecycle()
    val visit by BatterySelection.visit.collectAsStateWithLifecycle()
    return view?.takeIf { it.visitId == visit.id }
}

@Composable
internal fun BatteryOverview(onOpen: (Route) -> Unit, modifier: Modifier = Modifier) {
    val view = rememberBatteryView()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    if (root == RootState.GRANTED) LaunchedEffect(Unit) {
        val active = graph.settingsSnapshot.value?.charging()?.takeIf { it.needsService }
        graph.chargingDiscovery.refresh(active?.path, prefetch = true)
    }
    val monitorSetup by MonitorAccess.setup.status.collectAsStateWithLifecycle()
    val preference by graph.settings.flow(Settings.batteryPeriod)
        .collectAsStateWithLifecycle(Settings.batteryPeriod.default)
    val range = Range.fromPreference(preference)
    val visit by BatterySelection.visit.collectAsStateWithLifecycle()
    var point by rememberSaveable(visit.id, visit.session?.start, view?.window?.fullCharge) { mutableStateOf<Long?>(null) }
    val charging = view?.data?.battery?.charging == true
    val liveCharge = visit.session == null && range == Range.SESSION && charging
    val showCharge = visit.chargingSession != null || liveCharge
    val chargeView = view?.takeIf { it.chargingSession == visit.chargingSession }
    val charge = chargeView?.charging?.takeIf { !liveCharge || it.charging }
    val fahrenheit by graph.settings.flow(Settings.batteryFahrenheit)
        .collectAsStateWithLifecycle(Settings.batteryFahrenheit.default)
    val scope = rememberCoroutineScope()
    SearchLazyColumn(
        modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).submenuInsets(),
        contentPadding = batteryListPadding(),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        item("heading") { SubmenuHeading(stringResource(R.string.battery_monitor)) }
        if (monitorSetup == MonitorSetup.LATER) item("monitor-setup") { MonitorSetupNotice() }
        item("graph") {
            val colors = MaterialTheme.colorScheme
            Surface(
                Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                shape = MaterialTheme.shapes.extraLarge,
                color = searchCardColor(colors.surfaceContainer),
            ) {
                Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.m)) {
                    ExpressiveTabs(
                        labels = Range.entries.map { if (it == Range.SESSION && charging) R.string.charging else it.label },
                        selectedIndex = range.ordinal.takeIf { visit.session == null },
                        containerColor = colors.surfaceContainerHigh,
                    ) { index ->
                        BatterySelection.selectRange()
                        point = null
                        scope.launch { graph.settings.set(Settings.batteryPeriod, Range.entries[index].name) }
                    }
                    if (showCharge) {
                        ChargingGraph(chargeView, charge, visit.chargingSession, fahrenheit)
                        if (liveCharge || charge?.charging == true) LiveChargingSummary(fahrenheit)
                    } else {
                        GraphCard(view, visit, point, fahrenheit,
                            onPoint = { point = it; if (it != null && visit.period != null) BatterySelection.selectPeriod(null) },
                            onSelect = { BatterySelection.selectPeriod(it); point = null })
                        ScreenTimeSummary(view)
                    }
                }
            }
        }
        item("metrics", contentType = "metrics") {
            if (!showCharge) OverviewMetrics(view)
            else if (charge != null) ChargingMetrics(charge, chargeView.data.monitoring, fahrenheit)
        }
        item("destinations") {
            Column {
                val rows = listOf(
                    Triple(Icons.Rounded.BarChart, R.string.app_usage, BatteryApps),
                    Triple(Icons.AutoMirrored.Rounded.List, R.string.detailed_stats, BatteryDetails),
                    Triple(Icons.Rounded.Bolt, R.string.power_estimates, BatteryPower),
                    Triple(Icons.Rounded.BatteryChargingFull, R.string.charging_settings, ChargingSettings),
                    Triple(Icons.Rounded.History, R.string.charging_history, BatterySessions),
                )
                rows.forEachIndexed { index, (icon, label, route) ->
                    BatteryDestinationRow(index, rows.size, icon, label) { onOpen(route) }
                }
            }
        }
        item("settings") {
            BatteryDestinationRow(0, 1, Icons.Rounded.Settings, R.string.settings) { onOpen(BatterySettings) }
        }
    }
}

@Composable
private fun BatteryDestinationRow(index: Int, count: Int, icon: ImageVector, label: Int, onClick: () -> Unit) {
    Segment(index, count, stringResource(label),
        leading = { Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary) },
        trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        onClick = onClick)
}

@Composable
private fun ScreenTimeSummary(view: BatteryView?) {
    val ctx = LocalContext.current
    val interval = view?.interval
    val stats = view?.stats?.takeIf { it.observedMs > 0 }
    val fallback by produceState<Pair<Long, Long>?>(null, interval, stats != null) {
        value = if (interval != null && stats == null) withContext(Dispatchers.IO) {
            if (BatteryStatsAccess.usageEventsAllowed(ctx)) screenTimeFromEvents(ctx, interval.first, interval.second) else null
        } else null
    }
    MetricPair {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Icon(Icons.Rounded.WbSunny, null, Modifier.size(22.dp), tint = AppTheme.ext.batteryScreenOn)
            Metric(R.string.screen_on, Format.duration(stats?.screenOnTotalMs ?: fallback?.first), Modifier.weight(1f),
                waiting = stats == null && fallback == null && view?.data?.android == null)
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Icon(Icons.Rounded.Bedtime, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Metric(R.string.screen_off, Format.duration(stats?.screenOffTotalMs ?: fallback?.second), Modifier.weight(1f),
                waiting = stats == null && fallback == null && view?.data?.android == null)
        }
    }
}

@Composable
private fun MetricPair(content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.m), content = content)
}

@Composable
private fun Metric(label: Int, value: String, modifier: Modifier = Modifier, waiting: Boolean = false) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ResolvedText(value, waiting, style = MaterialTheme.typography.titleMediumEmphasized.copy(fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun OverviewMetrics(view: BatteryView?) {
    val stats = view?.stats?.takeIf { it.observedMs > 0 }
    val average = (stats?.averageMw?.div(1000) ?: view?.sampledPower?.discharge?.takeIf { it.isNotEmpty() }?.average())
        ?.let { "~%.2f W".format(it) }
    val waiting = stats == null && view?.data?.android == null
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricPair {
                Metric(R.string.battery_consumed, stats?.let { Format.percent(it.drained, 1) } ?: "—", Modifier.weight(1f).searchDetail(R.string.battery_consumed), waiting)
                Metric(R.string.battery_average_power, average ?: "—", Modifier.weight(1f).searchDetail(R.string.battery_average_power), waiting && average == null)
            }
            MetricPair {
                Metric(R.string.active_drain, drainRate(stats?.screenOnRate?.toDouble()), Modifier.weight(1f).searchDetail(R.string.active_drain), waiting)
                Metric(R.string.idle_drain, drainRate(stats?.screenOffRate?.toDouble()), Modifier.weight(1f).searchDetail(R.string.idle_drain), waiting)
            }
        }
    }
}

@Composable
private fun drainRate(rate: Double?, signed: Boolean = false): String =
    rate?.let { stringResource(R.string.battery_graph_discharge_rate, (if (signed && it != 0.0) "%+.2f" else "%.2f").format(it)) } ?: "—"

@Composable
private fun historyStatus(view: BatteryView?): String? {
    val data = view?.data
    return when (val history = data?.android) {
        is BatteryUsage.History.Ok -> null
        BatteryUsage.History.Empty -> if (data.history.isNotEmpty()) null else
            stringResource(if (data.monitoring) R.string.battery_history_collecting else R.string.battery_history_no_records)
        is BatteryUsage.History.Failed -> if (data.history.isEmpty())
            stringResource(R.string.battery_history_failed, history.reason)
            else stringResource(R.string.source_own_history_android_failed, history.reason)
        BatteryUsage.History.NoAccess -> if (data.history.isNotEmpty()) null else
            stringResource(if (data.monitoring) R.string.battery_history_collecting else R.string.battery_history_unavailable_basic)
        null -> if (data?.history.isNullOrEmpty()) stringResource(R.string.metric_waiting) else null
    }
}

/** Screen-interactive events from usage access (API 28+): the fallback without readable history. */
private fun screenTimeFromEvents(ctx: Context, from: Long, to: Long): Pair<Long, Long>? {
    if (android.os.Build.VERSION.SDK_INT < 28) return null
    val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return null
    val events = runCatching { usm.queryEvents(from, to) }.getOrNull() ?: return null
    val e = UsageEvents.Event()
    var on = 0L; var off = 0L; var since = from; var state: Boolean? = null
    while (events.hasNextEvent()) {
        events.getNextEvent(e)
        val interactive = when (e.eventType) { UsageEvents.Event.SCREEN_INTERACTIVE -> true; UsageEvents.Event.SCREEN_NON_INTERACTIVE -> false; else -> continue }
        // Time before the first event has an unknown state and is not counted.
        when (state) { true -> on += e.timeStamp - since; false -> off += e.timeStamp - since; null -> Unit }
        state = interactive; since = e.timeStamp
    }
    when (state) { true -> on += to - since; false -> off += to - since; null -> return null }
    return on to off
}

@Composable
internal fun periodLabel(view: BatteryView?): String? {
    val ctx = LocalContext.current
    return (view?.interval ?: return null).let { (from, to) ->
        if (to > from) timeRange(ctx, from, to) else batteryDateTime(ctx, from)
    }
}

@Composable
internal fun BatteryAppsScreen() {
    val ctx = LocalContext.current
    val view = rememberBatteryView()
    val attribution = view?.attribution
    var detail by remember { mutableStateOf<UidStat?>(null) }
    var allApps by remember { mutableStateOf<AppSort?>(null) }
    var showCoverage by rememberSaveable { mutableStateOf(false) }
    val configuration = LocalConfiguration.current
    val names = remember(ctx, configuration) { AppNames(ctx) }
    val pager = rememberPagerState(initialPage = LocalSearchLanding.current?.tab ?: 0) { AppSort.entries.size }
    val rankings = remember {
        List(AppSort.entries.size) { mutableStateOf<AppRanking?>(null) }
    }
    LaunchedEffect(attribution) {
        if (attribution == null) return@LaunchedEffect
        val first = pager.settledPage
        for (page in AppSort.entries.indices.sortedBy { kotlin.math.abs(it - first) }) {
            val sort = AppSort.entries[page]
            rankings[page].value = withContext(Dispatchers.Default) {
                AppRanking(sort.rows(attribution), sort.total(attribution))
            }
        }
    }
    val coverage = attribution?.let { a ->
        when {
            a.from >= a.to -> stringResource(R.string.battery_attribution_unknown_start, batteryDateTime(ctx, a.to))
            a.afterReset -> stringResource(R.string.attribution_after_reset, batteryDateTime(ctx, a.from))
            a.sinceReset -> stringResource(R.string.attribution_since_reset, batteryDateTime(ctx, a.from))
            view.interval != (a.from to a.to) ->
                stringResource(R.string.attribution_partial, batteryDateTime(ctx, a.from), batteryDateTime(ctx, a.to))
            else -> null
        }
    }
    val period = attribution?.takeIf { it.to > it.from }?.let { timeRange(ctx, it.from, it.to) }
        ?: if (attribution == null) periodLabel(view) else null

    Column(Modifier.fillMaxSize().submenuInsets().padding(top = Space.s)) {
        SubmenuHeading(
            stringResource(R.string.app_usage), period, expandContext = true,
            detailsLabel = stringResource(R.string.battery_attribution_period),
            onDetails = coverage?.let { { showCoverage = true } },
        )
        ExpressiveTabs(pager, AppSort.entries.map { it.label }, containerColor = MaterialTheme.colorScheme.surface)
        HorizontalPager(pager, modifier = Modifier.weight(1f), verticalAlignment = Alignment.Top,
            key = { AppSort.entries[it].name }) { page ->
            val sort = AppSort.entries[page]
            val ranking = rankings[page].value
            LazyColumn(Modifier.fillMaxSize(), contentPadding = batteryListPadding()) {
                if (attribution == null) {
                    if (view != null) appUnavailable(view, sort, names)
                    else item("waiting") { BatteryListMessage(stringResource(R.string.metric_waiting)) }
                } else if (ranking == null) {
                    item("waiting") { BatteryListMessage(stringResource(R.string.metric_waiting)) }
                } else if (ranking.apps.isEmpty()) {
                    val missing = attribution.uids.isNotEmpty() && ranking.total == null
                    item("empty") { BatteryListMessage(stringResource(
                        if (missing) R.string.battery_metric_unavailable else R.string.app_usage_empty_period)) }
                } else {
                    val top = ranking.top
                    val overflow = ranking.apps.size > top.size
                    itemsIndexed(top, key = { _, app -> app.uid }, contentType = { _, _ -> "app" }) { index, app ->
                        AppRow(index, top.size + if (overflow) 1 else 0, app, names, sort, ranking.total) { detail = it }
                    }
                    if (overflow) item("all", contentType = "all") {
                        Segment(top.size, top.size + 1, stringResource(R.string.show_all_apps, ranking.apps.size),
                            onClick = { allApps = sort })
                    }
                }
            }
        }
    }
    if (showCoverage && coverage != null) AppSheet(onDismiss = { showCoverage = false }) {
        Column(Modifier.padding(horizontal = Space.xl).padding(bottom = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(stringResource(R.string.battery_attribution_period), style = MaterialTheme.typography.titleLargeEmphasized)
            Text(coverage, style = MaterialTheme.typography.bodyMedium)
        }
    }
    detail?.let { AppDetailSheet(it, attribution, names, onDismiss = { detail = null }) }
    allApps?.takeIf { attribution != null }?.let { sort ->
        rankings[sort.ordinal].value?.let { ranking ->
            AllAppsSheet(ranking, names, sort, onApp = { detail = it }, onDismiss = { allApps = null })
        }
    }
}

private fun LazyListScope.appUnavailable(view: BatteryView, sort: AppSort, names: AppNames) {
    val live = view.data.live
    item("apps-unavailable") {
        when (live) {
            null -> BatteryListMessage(stringResource(R.string.metric_waiting))
            is BatteryUsage.Load.Failed -> Notice(Icons.Rounded.Info, stringResource(R.string.app_usage_failed, live.reason))
            is BatteryUsage.Load.Ok -> Notice(Icons.Rounded.Info, stringResource(
                if (live.unsupported) R.string.app_usage_unsupported else R.string.app_usage_empty_period))
            BatteryUsage.Load.NoAccess -> Notice(Icons.Rounded.Lock, stringResource(R.string.app_usage_needs_access))
        }
    }
    val interval = view.interval
    if (interval != null && live != null && sort == AppSort.FOREGROUND) {
        item("activity") { AppActivity(interval, names) }
    }
}

@Composable
private fun BatteryListMessage(message: String) {
    Text(message, Modifier.padding(horizontal = Space.gutter, vertical = Space.s),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun BatteryPowerScreen() {
    val view = rememberBatteryView()
    LazyColumn(Modifier.fillMaxSize().submenuInsets(), contentPadding = batteryListPadding()) {
        item("heading") { SubmenuHeading(stringResource(R.string.power_estimates), periodLabel(view), bottomPadding = Space.l) }
        if (view != null) {
            item("projections") { PowerProjectionCards(view) }
            powerSection(view)
            componentSection(view.attribution)
        }
    }
}

@Composable
private fun PowerProjectionCards(view: BatteryView) {
    val stats = view.stats?.takeIf { it.observedMs > 0 } ?: return
    val onRate = stats.screenOnRate?.takeIf { it > 0.05f }
    val offRate = stats.screenOffRate?.takeIf { it > 0.05f }
    if (onRate == null && offRate == null) return
    val colors = MaterialTheme.colorScheme
    val level = view.data.battery?.level ?: view.data.history.lastOrNull()?.level
    fun hoursMs(percent: Float, ratePerHour: Float): Long = ((percent / ratePerHour) * 3_600_000f).toLong().coerceAtLeast(0L)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(bottom = Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Surface(
                Modifier.weight(1f),
                shape = MaterialTheme.shapes.extraLarge,
                color = colors.surfaceContainer,
            ) {
                Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(stringResource(R.string.power_full_screen_on), style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant)
                    Text(
                        onRate?.let { Format.duration(hoursMs(100f, it), compact = true) } ?: "—",
                        style = MaterialTheme.typography.titleLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                        color = colors.primary,
                    )
                    if (onRate != null) {
                        Text(
                            stringResource(R.string.power_at_rate, drainRate(onRate.toDouble())),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            Surface(
                Modifier.weight(1f),
                shape = MaterialTheme.shapes.extraLarge,
                color = colors.surfaceContainer,
            ) {
                Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(stringResource(R.string.power_full_standby), style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant)
                    Text(
                        offRate?.let { Format.duration(hoursMs(100f, it), compact = true) } ?: "—",
                        style = MaterialTheme.typography.titleLargeEmphasized.copy(fontFeatureSettings = "tnum"),
                        color = AppTheme.ext.chartAlternate,
                    )
                    if (offRate != null) {
                        Text(
                            stringResource(R.string.power_at_rate, drainRate(offRate.toDouble())),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (level != null && level > 0f && (onRate != null || offRate != null)) {
            Surface(
                Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = colors.surfaceContainer,
            ) {
                Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    Text(
                        stringResource(R.string.power_remaining_at, Format.percent(level)),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            R.string.power_remaining_summary,
                            onRate?.let { Format.duration(hoursMs(level, it), compact = true) } ?: "—",
                            offRate?.let { Format.duration(hoursMs(level, it), compact = true) } ?: "—",
                        ),
                        style = MaterialTheme.typography.titleMediumEmphasized.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
internal fun BatterySessionsScreen(onSelected: () -> Unit) {
    val ctx = LocalContext.current
    val view = rememberBatteryView()
    val visit by BatterySelection.visit.collectAsStateWithLifecycle()
    val sessions = view?.sessions.orEmpty()
    var hideShort by rememberSaveable { mutableStateOf(true) }
    val shortCount = remember(sessions, visit.session?.start) {
        sessions.count { s ->
            !s.ongoing && s.start != visit.session?.start &&
                (s.end - s.start) < 60_000L && kotlin.math.abs(s.endLevel - s.startLevel) < 1f
        }
    }
    val canHideShort = shortCount > 0 && shortCount < sessions.size
    val shown = remember(sessions, hideShort, canHideShort, visit.session?.start) {
        if (!hideShort || !canHideShort) sessions
        else sessions.filter { s ->
            s.ongoing || s.start == visit.session?.start ||
                (s.end - s.start) >= 60_000L || kotlin.math.abs(s.endLevel - s.startLevel) >= 1f
        }
    }
    val dates = remember(shown) {
        val format = localizedDate("yMMMd")
        shown.groupBy { format.format(Date(it.start)) }
    }
    LazyColumn(Modifier.fillMaxSize().submenuInsets(), contentPadding = batteryListPadding()) {
        item("heading") {
            SubmenuHeading(
                stringResource(R.string.charging_history),
                bottomPadding = if (canHideShort) Space.s else Space.xl,
            )
        }
        if (canHideShort) item("short-filter") {
            Row(Modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(bottom = Space.m)) {
                FilterChip(
                    selected = hideShort,
                    onClick = { hideShort = !hideShort },
                    label = {
                        Text(
                            stringResource(
                                if (hideShort) R.string.battery_hide_short_sessions else R.string.battery_show_all_sessions,
                                shortCount,
                            ),
                        )
                    },
                )
            }
        }
        if (shown.isEmpty()) item("empty") {
            BatteryListMessage(historyStatus(view) ?: stringResource(R.string.battery_sessions_empty))
        }
        dates.entries.forEachIndexed { index, (date, group) ->
            section(date, topPadding = if (index == 0) 0.dp else Space.m)
            itemsIndexed(group, key = { _, session -> session.start }) { i, session ->
                val colors = MaterialTheme.colorScheme
                val active = visit.session?.start == session.start
                val highlighted = active && LocalThemeAppearance.current == ThemeAppearance.Amoled
                val secondary = if (highlighted) colors.onSecondaryContainer else colors.onSurfaceVariant
                val tone = if (session.powered && !highlighted) colors.tertiary else secondary
                val elapsed = session.end - session.start
                val rate = if (elapsed >= 60_000L && !session.hasGaps)
                    (session.endLevel - session.startLevel) * 3_600_000.0 / elapsed else null
                Segment(i, group.size, sessionTitle(ctx, session),
                    supportingContent = {
                        Text(sessionDetail(ctx, session), style = MaterialTheme.typography.bodyMedium,
                            color = secondary, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    },
                    headlineColor = if (highlighted) colors.onSecondaryContainer else Color.Unspecified,
                    modifier = Modifier.semantics { selected = active },
                    leading = {
                        Box(Modifier.size(34.dp).background(tone.copy(alpha = 0.12f), MaterialTheme.shapes.medium),
                            contentAlignment = Alignment.Center) {
                            Icon(if (session.powered) Icons.Rounded.BatteryChargingFull else Icons.Rounded.BatteryStd,
                                null, Modifier.size(20.dp), tint = tone)
                        }
                    },
                    trailing = if (session.measuredMah != null || rate != null) ({
                        Column(Modifier.widthIn(max = 100.dp), horizontalAlignment = Alignment.End) {
                            session.measuredMah?.let {
                                Text((if (it == 0.0) "%.0f mAh" else "%+.0f mAh").format(it),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                    color = tone, textAlign = TextAlign.End)
                            }
                            if (rate != null) Text(drainRate(rate, signed = true),
                                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                color = secondary, textAlign = TextAlign.End)
                        }
                    }) else null,
                    containerColor = when {
                        active -> colors.secondaryContainer
                        session.powered -> colors.tertiary.copy(alpha = 0.09f).compositeOver(colors.surfaceContainer)
                        else -> colors.surfaceContainer
                    },
                    onClick = {
                        BatterySelection.selectSession(session)
                        onSelected()
                    })
            }
        }
    }
}

@Immutable
internal data class SampledPower(val discharge: List<Double>, val charge: List<Double>)

private fun sampledPower(samples: List<BatterySample>, interval: Pair<Long, Long>?): SampledPower {
    val discharge = mutableListOf<Double>()
    val charge = mutableListOf<Double>()
    if (interval != null) for (sample in samples) {
        if (sample.wall !in interval.first..interval.second) continue
        val current = sample.currentMa ?: continue
        val voltage = sample.voltageMv ?: continue
        val watts = current * (voltage / 1_000_000.0)
        if (!sample.powered && watts <= 0) discharge += -watts + 0.0
        if (sample.powered && sample.charging && watts >= 0) charge += watts
    }
    return SampledPower(discharge, charge)
}

/**
 * The gauge provides charge and, with measured voltage, an energy estimate. Power samples
 * recorded by the monitor provide the sampled average and peak for the same period.
 */
private fun LazyListScope.powerSection(view: BatteryView) {
    val stats = view.stats
    val (discharge, charge) = view.sampledPower
    section(R.string.measured_power, topPadding = 0.dp)
    item("power-rows") {
        Column(Modifier.padding(horizontal = Space.gutter)) {
            val rows = buildList {
                stats?.measuredMah?.let { add(R.string.battery_discharged to String.format(Locale.US, "%.0f mAh", it)) }
                stats?.averageMa?.let { add(R.string.average_discharge_current to String.format(Locale.US, "%.0f mA", it)) }
                stats?.estimatedMwh?.let { add(R.string.energy_used to String.format(Locale.US, "~%.2f Wh", it / 1000)) }
                stats?.averageMw?.let { add(R.string.average_discharge_power to String.format(Locale.US, "~%.0f mW", it)) }
                if (discharge.isNotEmpty()) add(R.string.sampled_discharge_power to
                    String.format(Locale.US, "%.2f W avg · %.2f W peak", discharge.average(), discharge.max()))
                if (charge.isNotEmpty()) add(R.string.sampled_charge_power to
                    String.format(Locale.US, "%.2f W avg · %.2f W peak", charge.average(), charge.max()))
            }
            if (rows.isEmpty()) Text(stringResource(R.string.measured_power_unavailable), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            rows.forEachIndexed { i, (label, value) -> Segment(i, rows.size, stringResource(label), supporting = value, horizontalPadding = 0.dp) }
            if (discharge.isEmpty() && charge.isEmpty() && !view.data.monitoring) Text(stringResource(R.string.sampled_power_needs_monitor),
                Modifier.padding(horizontal = Space.xs, vertical = Space.s), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Android's since-reset report on its own, when no recorded period can be bracketed. */
private fun sinceReset(d: UsageData): Attribution? {
    val live = (d.live as? BatteryUsage.Load.Ok)?.takeUnless { it.unsupported } ?: return null
    return Attribution.between(null, StatsSnapshot.of(live.result, live.at, 0, -1, limit = false))
}

private fun window(d: UsageData, range: Range, session: Long?, sessions: List<BatteryHistorySession>,
    sinceFullCharge: Boolean): Window? {
    val end = maxOf(d.history.lastOrNull()?.wall ?: d.now, d.now)
    sessions.firstOrNull { it.start == session }?.let { return Window(it.start, if (it.ongoing) end else it.end) }
    return when (range) {
        Range.SESSION -> {
            // While plugged in, preserve the discharge leading up to this charge.
            if (sinceFullCharge) {
                sessions.firstOrNull { it.afterFullCharge }?.let { return Window(it.start, end, FullChargeRange.MATCHED) }
            }
            sessions.firstOrNull { !it.powered }?.let {
                return Window(it.start, end, if (sinceFullCharge) FullChargeRange.FALLBACK else null)
            }
            val start = sessions.firstOrNull()?.start
                ?: (d.live as? BatteryUsage.Load.Ok)?.result?.statsStart?.takeIf { it < end }
            start?.let { Window(it, end) }
        }
        Range.DAY -> Window(end - 24 * 3_600_000L, end)
        Range.WEEK -> Window(end - 7 * 24 * 3_600_000L, end)
    }
}

/**
 * Android's counters for the selected interval, from the snapshots around it. The current period
 * ends at a live report. Without a snapshot before the interval, the result is "since Android's
 * reset" and says so; it is never presented as the selected interval.
 */
private fun attribution(d: UsageData, interval: Pair<Long, Long>): Attribution? {
    val live = (d.live as? BatteryUsage.Load.Ok)?.let { StatsSnapshot.of(it.result, it.at, 0, -1, limit = false) }
    val snapshots = d.snapshots.filter { it.wall < (live?.wall ?: Long.MAX_VALUE) } + listOfNotNull(live)
    val (start, end) = StatsSnapshotStore.bracket(snapshots, interval.first, interval.second) ?: return null
    // A live report taken in another process has no boot count; compare by Android's reset time only.
    return Attribution.between(start?.takeIf { it.wall < end.wall }?.let { if (end.boot == -1) it.copy(boot = -1) else it }, end)
}

private fun localizedDate(skeleton: String): SimpleDateFormat {
    val locale = Locale.getDefault()
    return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
}

private fun sameDate(a: Long, b: Long): Boolean {
    val calendar = java.util.Calendar.getInstance()
    calendar.timeInMillis = a
    val year = calendar.get(java.util.Calendar.YEAR)
    val day = calendar.get(java.util.Calendar.DAY_OF_YEAR)
    calendar.timeInMillis = b
    return year == calendar.get(java.util.Calendar.YEAR) && day == calendar.get(java.util.Calendar.DAY_OF_YEAR)
}

internal fun batteryDateTime(ctx: Context, wall: Long): String {
    val clock = DateFormat.getTimeFormat(ctx).format(Date(wall))
    return if (android.text.format.DateUtils.isToday(wall)) clock
    else localizedDate("yMMMd").format(Date(wall)) + ", " + clock
}

internal fun timeRange(ctx: Context, from: Long, to: Long): String {
    val clock = DateFormat.getTimeFormat(ctx)
    val end = if (sameDate(from, to)) clock.format(Date(to)) else batteryDateTime(ctx, to)
    return batteryDateTime(ctx, from) + " – " + end
}

private fun sessionTitle(ctx: Context, s: BatteryHistorySession): String = ctx.getString(
    if (s.powered) R.string.session_charge else R.string.session_discharge,
    Format.percent(s.startLevel) + " → " + Format.percent(s.endLevel))

private fun sessionDetail(ctx: Context, s: BatteryHistorySession): String = buildString {
    val clock = DateFormat.getTimeFormat(ctx)
    val crossesMidnight = !sameDate(s.start, s.end)
    val date = if (crossesMidnight) localizedDate("MMMd") else null
    if (date != null) append(date.format(Date(s.start))).append(", ")
    append(clock.format(Date(s.start))).append(" – ")
    if (date != null) append(date.format(Date(s.end))).append(", ")
    append(if (s.ongoing) ctx.getString(R.string.now) else clock.format(Date(s.end)))
    val duration = (s.end - s.start).coerceAtLeast(0)
    append(if (crossesMidnight) "\n" else " · ")
    append(Format.duration(if (duration >= 60_000L) duration / 60_000L * 60_000L else duration))
    if (s.hasGaps) append(" · ").append(ctx.getString(R.string.session_has_gaps))
}

// ---------------------------------------------------------------- graph

@Composable
private fun GraphCard(
    view: BatteryView?, visit: BatteryVisit, point: Long?, fahrenheit: Boolean,
    onPoint: (Long?) -> Unit, onSelect: (Pair<Long, Long>?) -> Unit,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val data = view?.data
    val window = view?.window
    val samples = data?.history.orEmpty()
    val session = view?.sessions?.firstOrNull { it.start == visit.session?.start }
    val current = view?.sessions?.firstOrNull()?.takeIf { it.ongoing }
    val battery = data?.battery
    val last = samples.lastOrNull()
    val status = when {
        session != null && !session.ongoing -> if (session.powered) R.string.battery_plugged_in else R.string.battery_unplugged
        battery?.full == true -> R.string.battery_fully_charged
        battery?.charging == true -> R.string.charging
        battery?.powered == true -> R.string.battery_plugged_in
        battery?.plugged == 0 -> R.string.battery_unplugged
        last?.charging == true -> R.string.charging
        last?.powered == true -> R.string.battery_plugged_in
        last != null -> R.string.battery_unplugged
        else -> null
    }
    val since = session?.start ?: window?.takeIf { it.fullCharge != null }?.from ?: current?.start?.takeIf {
        view.sessions.size > 1 && (battery == null || battery.powered == current.powered)
    }
    val level = if (session != null && !session.ongoing) session.endLevel else battery?.level ?: last?.level
    val showGraph = window != null && samples.isNotEmpty()
    val waiting = !showGraph && data?.android == null
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.battery_level), style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            ResolvedText(Format.percent(level), waiting && level == null,
                style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
                color = colors.primary)
        }
        if (status != null) Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text(stringResource(status), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
            since?.let {
                val label = if (window?.fullCharge == FullChargeRange.MATCHED) R.string.range_since_full_charge
                    else R.string.range_since
                Text(stringResource(label, batteryDateTime(ctx, it)), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, textAlign = TextAlign.End)
            }
        }
    }
    val visibleSamples = remember(samples, window, point != null) {
        if (point == null) emptyList() else window?.let { samples.filter { sample -> sample.wall in it.from..it.to } }.orEmpty()
    }
    val selected = remember(point, visibleSamples) {
        point?.let { BatteryHistoryAnalysis.nearest(visibleSamples, it) }
    }
    if (showGraph || waiting) {
        BatteryHistoryChart(view?.segments.orEmpty(), samples, window?.takeIf { showGraph }, visit.period, selected?.wall,
            onPoint, onSelect)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            ActivityLegend(R.string.screen_on, AppTheme.ext.batteryScreenOn)
            ActivityLegend(R.string.battery_plugged_in, AppTheme.ext.batteryPluggedIn)
        }
    }
    if (showGraph) {
        selected?.let {
            Text(batteryDateTime(ctx, it.wall) + " · " + Format.percent(it.level), style = MaterialTheme.typography.titleSmallEmphasized)
            Text(listOfNotNull(
                stringResource(when {
                    it.charging -> R.string.charging
                    it.powered -> R.string.battery_plugged_in
                    else -> R.string.battery_unplugged
                }),
                stringResource(if (it.screenOn) R.string.screen_on else R.string.screen_off),
                it.currentMa?.let { ma -> "$ma mA" },
                it.tempC?.let { temp -> Format.temperature(temp, fahrenheit) },
            ).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        visit.period?.let { (from, to) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(timeRange(ctx, from, to), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                TextButton(onClick = { onSelect(null) }) { Text(stringResource(R.string.clear_selection)) }
            }
        }
    }
    if (window?.fullCharge == FullChargeRange.FALLBACK && data?.android != null) {
        Text(stringResource(R.string.battery_full_charge_missing), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
    }
    if (!waiting) historyStatus(view)?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun ActivityLegend(label: Int, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
        Box(Modifier.size(12.dp, 4.dp).background(color, CircleShape))
        Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ChargingGraph(view: BatteryView?, charge: ChargingHistory?, selectedSession: Long?, fahrenheit: Boolean) {
    val colors = MaterialTheme.colorScheme
    if (charge == null) {
        val data = view?.data
        val message = when {
            data?.android == null -> R.string.charging_history_loading
            selectedSession != null -> R.string.charging_session_unavailable
            data.battery?.charging == true && (data.monitoring || data.android is BatteryUsage.History.Ok) ->
                R.string.charging_history_collecting
            !data.monitoring && data.history.isEmpty() -> R.string.battery_history_unavailable_basic
            else -> R.string.charging_history_empty
        }
        if (selectedSession == null && data?.battery?.charging == true) {
            Text(Format.percent(data.battery.level), style = MaterialTheme.typography.displaySmall, color = colors.primary)
        }
        Text(stringResource(message), Modifier.padding(vertical = Space.s), color = colors.onSurfaceVariant)
        return
    }
    val ctx = LocalContext.current
    val start = charge.samples.first()
    val end = charge.samples.last()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(when {
                charge.charging -> R.string.charging_now
                selectedSession != null -> R.string.selected_charging_session
                else -> R.string.charging_last
            }),
                style = MaterialTheme.typography.bodyMedium)
            Text(if (charge.charging) stringResource(R.string.range_since, batteryDateTime(ctx, start.wall))
                else timeRange(ctx, start.wall, end.wall),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Text(stringResource(R.string.battery_charge_level_range, Format.percent(start.level), Format.percent(end.level)),
            style = MaterialTheme.typography.titleLargeEmphasized, color = colors.primary)
    }
    var point by rememberSaveable(start.wall) { mutableStateOf<Long?>(null) }
    val selected = remember(point, charge.samples) {
        point?.let { BatteryHistoryAnalysis.nearest(charge.samples, it) }
    }
    BatteryHistoryChart(charge.segments, charge.samples, Window(start.wall, end.wall), null, selected?.wall,
        onPoint = { point = it })
    selected?.let { sample ->
        Text(listOfNotNull(batteryDateTime(ctx, sample.wall), Format.percent(sample.level),
            sample.currentMa?.let { "$it mA" },
            sample.tempC?.let { Format.temperature(it, fahrenheit) }).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
    if (charge.hasGaps) {
        Text(stringResource(R.string.charging_history_gaps), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun LiveChargingSummary(fahrenheit: Boolean) {
    val context = LocalContext.current.applicationContext
    val readings = remember(context) {
        flow {
            while (true) {
                emit(BatteryReader.read(context))
                delay(1_000)
            }
        }.flowOn(Dispatchers.IO)
    }
    val battery by readings.collectAsStateWithLifecycle(null)
    val reading = battery?.takeIf { it.charging }
    MetricPair {
        Metric(R.string.charging_power_now, reading?.notificationWatts?.let { "%.2f W".format(it) } ?: "—",
            Modifier.weight(1f), waiting = battery == null)
        Metric(R.string.charging_current_now, reading?.currentMa?.let { "$it mA" } ?: "—",
            Modifier.weight(1f), waiting = battery == null)
    }
    MetricPair {
        Metric(R.string.battery_temperature, Format.temperature(reading?.tempC, fahrenheit),
            Modifier.weight(1f), waiting = battery == null)
        Metric(R.string.charging_voltage_now, reading?.voltageMv?.let { "%.3f V".format(it / 1000.0) } ?: "—",
            Modifier.weight(1f), waiting = battery == null)
    }
}

@Composable
private fun ChargingMetrics(charge: ChargingHistory, monitoring: Boolean, fahrenheit: Boolean) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            MetricPair {
                Metric(R.string.charging_active_duration, Format.duration(charge.activeMs), Modifier.weight(1f))
                Metric(R.string.charging_rate, drainRate(charge.levelPerHour?.toDouble()), Modifier.weight(1f))
            }
            MetricPair {
                Metric(R.string.battery_average_power, charge.averageWatts?.let { "%.1f W".format(it) } ?: "—", Modifier.weight(1f))
                Metric(R.string.charging_peak_power, charge.peakWatts?.let { "%.1f W".format(it) } ?: "—", Modifier.weight(1f))
            }
            MetricPair {
                Metric(R.string.charging_average_current, charge.averageMa?.let { "%.0f mA".format(it) } ?: "—", Modifier.weight(1f))
                Metric(R.string.charging_peak_temperature, Format.temperature(charge.peakTempC, fahrenheit), Modifier.weight(1f))
            }
            if (charge.averageMa == null) {
                Text(stringResource(if (monitoring) R.string.charging_power_unavailable else R.string.sampled_power_needs_monitor),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Level and any activity tracks share one wall-time scale, including gaps and empty edges. */
@Composable
private fun BatteryHistoryChart(
    segments: List<HistorySegment>, samples: List<BatterySample>,
    window: Window?, selection: Pair<Long, Long>?, point: Long?,
    onPoint: (Long?) -> Unit, onSelect: ((Pair<Long, Long>?) -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val activityColors = AppTheme.ext
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant, fontFeatureSettings = "tnum")
    val percentages = remember(measurer, labelStyle) { listOf(0, 50, 100).map { measurer.measure("$it%", labelStyle) } }
    val axisWidth = with(density) { percentages.maxOf { it.size.width }.toDp() + Space.s }
    val labelHeight = with(density) { percentages.maxOf { it.size.height }.toDp() }
    val frame = Modifier.fillMaxWidth().height(142.dp + labelHeight).revealInitialValue(window == null)
    if (window == null) {
        Spacer(frame)
        return
    }
    val (from, to) = window
    val latest = remember(samples, from, to) { samples.lastOrNull { it.wall in from..to } }
    val span = (to - from).coerceAtLeast(1L)
    val ticks = remember(ctx, from, to, measurer, labelStyle) {
        val clock = DateFormat.getTimeFormat(ctx)
        val date = localizedDate("MMMd")
        timeTicks(from, to).map { t ->
            val label = if (span >= 2 * 24 * 3_600_000L) date.format(Date(t)) else clock.format(Date(t))
            t to measurer.measure(label, labelStyle)
        }
    }
    val showActivity = onSelect != null
    val description = stringResource(R.string.battery_graph_description) + ". " +
        stringResource(if (showActivity) R.string.battery_graph_hint else R.string.charging_graph_hint)
    val tap by rememberUpdatedState(onPoint)
    val select by rememberUpdatedState(onSelect)
    val selectedRange = rememberUpdatedState(selection)
    val selectedPoint = rememberUpdatedState(remember(samples, point) {
        point?.let { t -> samples.lastOrNull { it.wall == t } }
    })
    var dragStart by remember { mutableStateOf<Long?>(null) }
    Spacer(frame.semantics { contentDescription = description }
        .pointerInput(from, to, axisWidth) {
            fun timeAt(x: Float) = chartTimeAt(x, size.width - axisWidth.toPx(), from, span)
            detectTapGestures(onTap = { tap(timeAt(it.x)) }, onDoubleTap = { tap(null); select?.invoke(null) })
        }
        .pointerInput(from, to, axisWidth) {
            fun timeAt(x: Float) = chartTimeAt(x, size.width - axisWidth.toPx(), from, span)
            detectHorizontalDragGestures(
                onDragStart = { tap(timeAt(it.x)) },
                onHorizontalDrag = { change, _ -> tap(timeAt(change.position.x)) },
            )
        }
        .then(if (!showActivity) Modifier else Modifier.pointerInput(from, to, axisWidth) {
            fun timeAt(x: Float) = chartTimeAt(x, size.width - axisWidth.toPx(), from, span)
            detectDragGesturesAfterLongPress(
                onDragStart = { offset ->
                    val start = timeAt(offset.x)
                    dragStart = start
                    select?.invoke(start to start)
                },
                onDrag = { change, _ ->
                    val a = dragStart ?: return@detectDragGesturesAfterLongPress
                    val b = timeAt(change.position.x)
                    select?.invoke(minOf(a, b) to maxOf(a, b))
                },
                onDragEnd = { dragStart = null },
                onDragCancel = { dragStart = null },
            )
        }).drawWithCache {
        val stripHeight = 5.dp.toPx()
        val stripGap = 4.dp.toPx()
        val plotW = size.width - axisWidth.toPx()
        if (plotW <= 0f) return@drawWithCache onDrawBehind {}
        val pad = 3.dp.toPx()
        val trackSpace = if (showActivity) 2 * (stripHeight + stripGap) else 0f
        val plotBottom = size.height - trackSpace - labelHeight.toPx() - pad
        val stripTop = plotBottom + labelHeight.toPx() + 2 * pad
        // Unclamped coordinates let the drawing clip a segment at the window boundary.
        fun x(t: Long) = ((t - from).toDouble() / span * plotW).toFloat()
        fun y(level: Float) = plotBottom - level.coerceIn(0f, 100f) / 100f * (plotBottom - pad)
        val stroke = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
        val gridColor = activityColors.chartGrid.copy(alpha = activityColors.chartGrid.alpha * 0.45f)
        val fillBrush = Brush.verticalGradient(
            listOf(colors.primary.copy(alpha = 0.22f), colors.primary.copy(alpha = 0.02f)),
            startY = pad,
            endY = plotBottom,
        )
        val screenTrack = Path()
        val pluggedTrack = Path()
        val plots = segments.asSequence().filter { it.end >= from && it.start <= to }
            .map { segment ->
                val pts = segment.samples
                val line = Path().apply { moveTo(x(segment.start), y(pts.first().level)) }
                val area = Path().apply {
                    moveTo(x(segment.start), plotBottom)
                    lineTo(x(segment.start), y(pts.first().level))
                }
                // Draw uninterrupted activity as a single shape, so adjacent samples have no seams.
                fun track(path: Path, top: Float, active: (BatterySample) -> Boolean) {
                    var start: Long? = null
                    fun add(left: Long, right: Long) {
                        val begin = x(left)
                        val end = x(right)
                        if (end > begin) path.addRect(Rect(begin, top, end, top + stripHeight))
                    }
                    for (i in 0 until pts.lastIndex) {
                        if (active(pts[i])) {
                            if (start == null) start = pts[i].wall
                        } else {
                            start?.let { add(it, pts[i].wall) }
                            start = null
                        }
                    }
                    start?.let { add(it, segment.end) }
                }
                if (showActivity) {
                    track(screenTrack, stripTop) { it.screenOn }
                    track(pluggedTrack, stripTop + stripHeight + stripGap) { it.powered }
                }
                // Keep the full sample list for activity, selection and
                // statistics. A flat run needs only its final coordinate.
                var level = pts.first().level
                for (i in 1 until pts.size) {
                    val sample = pts[i]
                    if (level == sample.level && i != pts.lastIndex) continue
                    val right = x(sample.wall)
                    line.lineTo(right, y(level))
                    area.lineTo(right, y(level))
                    if (level != sample.level) {
                        level = sample.level
                        line.lineTo(right, y(level))
                        area.lineTo(right, y(level))
                    }
                }
                area.lineTo(x(segment.end), plotBottom)
                area.close()
                HistoryPlot(line, area, pts.singleOrNull()?.let { Offset(x(it.wall), y(it.level)) })
            }.toList()
        onDrawBehind {
            for (p in 0..100 step 50) {
                val gy = y(p.toFloat())
                drawLine(
                    gridColor,
                    Offset(0f, gy),
                    Offset(plotW, gy),
                    1.dp.toPx(),
                    pathEffect = if (p == 0) null else dash,
                )
                val text = percentages[p / 50]
                drawText(text, topLeft = Offset(plotW + Space.xs.toPx(), (gy - text.size.height / 2f).coerceAtLeast(0f)))
            }
            if (showActivity) {
                drawStrip(stripTop, stripHeight, plotW, colors.surfaceContainerHighest)
                drawStrip(stripTop + stripHeight + stripGap, stripHeight, plotW, colors.surfaceContainerHighest)
            }
            clipRect(0f, 0f, plotW, size.height) {
                drawPath(screenTrack, activityColors.batteryScreenOn)
                drawPath(pluggedTrack, activityColors.batteryPluggedIn)
                for (plot in plots) {
                    drawPath(plot.area, fillBrush)
                    drawPath(plot.line, colors.primary, style = stroke)
                    plot.point?.let { drawCircle(colors.primary, 2.5.dp.toPx(), it) }
                }
                selectedRange.value?.let { (a, b) ->
                    val left = x(a)
                    val right = x(b)
                    drawRect(colors.secondary.copy(alpha = 0.18f), Offset(left, pad),
                        Size((right - left).coerceAtLeast(2.dp.toPx()), plotBottom - pad))
                    drawLine(colors.secondary, Offset(left, pad), Offset(left, plotBottom), 1.dp.toPx())
                    drawLine(colors.secondary, Offset(right, pad), Offset(right, plotBottom), 1.dp.toPx())
                }
            }
            latest?.let { drawCircle(colors.primary, 2.5.dp.toPx(), Offset(x(it.wall), y(it.level))) }
            selectedPoint.value?.let {
                val at = x(it.wall)
                drawLine(colors.onSurface.copy(alpha = 0.6f), Offset(at, pad), Offset(at, plotBottom), 1.dp.toPx())
                drawCircle(colors.primary, 4.dp.toPx(), Offset(at, y(it.level)))
            }
            var previousRight = -Space.s.toPx()
            val lastLeft = plotW - (ticks.lastOrNull()?.second?.size?.width ?: 0)
            ticks.forEachIndexed { index, (t, text) ->
                val maxLeft = plotW - text.size.width
                if (maxLeft < 0f) return@forEachIndexed
                val left = (x(t) - text.size.width / 2f).coerceIn(0f, maxLeft)
                if (left >= previousRight + Space.s.toPx() &&
                    (index == 0 || index == ticks.lastIndex || left + text.size.width + Space.s.toPx() <= lastLeft)) {
                    drawText(text, topLeft = Offset(left, plotBottom + pad))
                    previousRight = left + text.size.width
                }
            }
        }
    })
}

private fun chartTimeAt(x: Float, plotWidth: Float, from: Long, span: Long): Long =
    from + (x / plotWidth.coerceAtLeast(1f)).coerceIn(0f, 1f).times(span).toLong()

private class HistoryPlot(val line: Path, val area: Path, val point: Offset?)

private fun DrawScope.drawStrip(top: Float, height: Float, width: Float, color: Color) =
    drawRoundRect(color, Offset(0f, top), Size(width, height), androidx.compose.ui.geometry.CornerRadius(height / 2))

/** Readable intervals on short sessions as well as multi-day ranges. */
internal fun timeTicks(from: Long, to: Long): List<Long> {
    if (to <= from) return listOf(from)
    val span = to - from
    val steps = listOf(1, 2, 5, 10, 15, 30, 60, 120, 180, 360, 720, 1440, 2880).map { it * 60_000L }
    val step = steps.firstOrNull { span / it <= 4 } ?: steps.last()
    val offset = java.util.TimeZone.getDefault().getOffset(from).toLong()
    var t = ((from + offset) / step + 1) * step - offset
    return buildList {
        add(from)
        while (t < to && size < 5) {
            if (t - from >= step / 2 && to - t >= step / 2) add(t)
            t += step
        }
        if (span >= 60_000L) add(to)
    }
}

// ---------------------------------------------------------------- apps

internal enum class AppSort(val label: Int) {
    USAGE(R.string.sort_usage), FOREGROUND(R.string.sort_foreground), AWAKE(R.string.sort_wake_locks), CPU(R.string.sort_cpu);

    fun metric(u: UidStat): Double? = when (this) {
        USAGE -> u.mah.takeIf { u.mahKnown ?: (it > 0.0) }
        FOREGROUND -> u.fgMs?.toDouble()
        AWAKE -> u.wakeMs?.toDouble()
        CPU -> u.cpuMs?.toDouble()
    }

    fun total(attribution: Attribution?): Double? =
        attribution?.uids?.mapNotNull(::metric)?.takeIf { it.isNotEmpty() }?.sum()

    fun rows(attribution: Attribution?): List<UidStat> =
        attribution?.uids.orEmpty().mapNotNull { app -> metric(app)?.let { app to it } }
            .sortedByDescending { it.second }.map { it.first }
}

private class AppRanking(val apps: List<UidStat>, val total: Double?) {
    val top = apps.take(8)
}

@Composable
private fun AppRow(index: Int, count: Int, u: UidStat, names: AppNames, sort: AppSort, total: Double?, onApp: (UidStat) -> Unit) {
    var visible by remember(u.uid) { mutableStateOf(false) }
    // Lazy layout can compose rows ahead of the viewport. Only visible rows ask PackageManager.
    val name = rememberAppName(names, u.uid, visible)
    val metric = sort.metric(u)
    val share = total?.takeIf { it > 0 }?.let { metric?.div(it) }
    val primary = remember(metric, sort, names) {
        when {
            metric == null -> "—"
            sort != AppSort.USAGE -> Format.duration(metric.toLong())
            metric > 0.0 && metric < 0.05 -> "<0.1 mAh"
            metric < 10 -> "%.1f mAh".format(metric)
            else -> "%.0f mAh".format(metric)
        }
    }
    val colors = MaterialTheme.colorScheme
    SegmentedListItem(
        onClick = { onApp(u) },
        shapes = ListItemDefaults.segmentedShapes(index, count),
        modifier = Modifier.padding(horizontal = Space.gutter).padding(bottom = if (index < count - 1) Space.segment else 0.dp)
            .onVisibilityChanged(minFractionVisible = 0.001f) { visible = it },
        leadingContent = { AppIcon(name?.app, names, visible, waiting = name == null) },
        colors = ListItemDefaults.segmentedColors(containerColor = colors.surfaceContainer),
        verticalAlignment = Alignment.Top,
        supportingContent = {
            Column(Modifier.fillMaxWidth().padding(top = Space.xxs),
                verticalArrangement = Arrangement.spacedBy(Space.s)) {
                if (share != null) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Box(Modifier.weight(1f).height(4.dp).clip(CircleShape).background(colors.surfaceContainerHighest)) {
                        Box(Modifier.fillMaxWidth(share.toFloat().coerceIn(0f, 1f)).height(4.dp)
                            .background(colors.primary, CircleShape))
                    }
                    Text(remember(share, names) { "%.1f%%".format(share * 100) }, style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = colors.onSurfaceVariant, textAlign = TextAlign.End)
                }
                MetricPair {
                    AppDuration(R.string.detail_foreground, u.fgMs, Modifier.weight(1f))
                    AppDuration(R.string.detail_background,
                        u.bgMs?.let { it + (u.fgsMs ?: 0L) } ?: u.fgsMs, Modifier.weight(1f))
                }
            }
        },
    ) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
            Text(name?.label.orEmpty(), Modifier.weight(1f).alignByBaseline().padding(end = Space.s),
                style = MaterialTheme.typography.titleSmallEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(primary, Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                textAlign = TextAlign.End)
        }
    }
}

@Composable
private fun AppDuration(label: Int, ms: Long?, modifier: Modifier) {
    Column(modifier) {
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(Format.duration(ms), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
    }
}

@Composable
private fun AllAppsSheet(ranking: AppRanking, names: AppNames, sort: AppSort, onApp: (UidStat) -> Unit, onDismiss: () -> Unit) {
    AppSheet(onDismiss) { close ->
        Text(stringResource(R.string.app_battery_usage), Modifier.padding(horizontal = Space.xl).padding(bottom = Space.s),
            style = MaterialTheme.typography.titleLargeEmphasized)
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = Space.xl)) {
            itemsIndexed(ranking.apps, key = { _, u -> u.uid }, contentType = { _, _ -> "app" }) { i, u ->
                AppRow(i, ranking.apps.size, u, names, sort, ranking.total) { close { onApp(it) } }
            }
        }
    }
}

@Composable
private fun AppDetailSheet(u: UidStat, attribution: Attribution?, names: AppNames, onDismiss: () -> Unit) {
    val name = rememberAppName(names, u.uid)
    AppSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = Space.xl).padding(bottom = Space.xl),
            verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                AppIcon(name?.app, names, waiting = name == null)
                Column(Modifier.weight(1f)) {
                    Text(name?.label.orEmpty(), style = MaterialTheme.typography.titleLargeEmphasized)
                    name?.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
            val total = attribution?.totalMah?.takeIf { it > 0 }
            DetailGroup(stringResource(R.string.detail_battery)) {
                DetailRow(stringResource(R.string.detail_estimated_use), AppSort.USAGE.metric(u)?.let { "%.2f mAh".format(it) } ?: "—")
                total?.takeIf { AppSort.USAGE.metric(u) != null }?.let { DetailRow(stringResource(R.string.detail_share_of_apps), String.format(Locale.US, "%.1f%%", u.mah * 100 / it)) }
            }
            val activity = listOfNotNull(
                u.fgMs?.let { R.string.detail_foreground to it }, u.fgsMs?.let { R.string.detail_foreground_service to it },
                u.bgMs?.let { R.string.detail_background to it }, u.cachedMs?.let { R.string.detail_cached to it },
            )
            if (activity.isNotEmpty()) DetailGroup(stringResource(R.string.detail_activity)) {
                activity.forEach { (label, ms) -> DetailRow(stringResource(label), Format.duration(ms / 1000 * 1000)) }
            }
            val cpuMah = u.components["CPU"]
            if (u.cpuMs != null || cpuMah != null) DetailGroup(stringResource(R.string.detail_cpu)) {
                u.cpuMs?.let { DetailRow(stringResource(R.string.detail_cpu_time), Format.duration(it / 1000 * 1000)) }
                cpuMah?.let { DetailRow(stringResource(R.string.detail_cpu_energy), String.format(Locale.US, "%.2f mAh", it)) }
            }
            val locks = attribution?.wakeLocks?.filter { it.uid == u.uid }.orEmpty()
            if ((u.wakeMs ?: 0) > 0 || locks.isNotEmpty()) DetailGroup(stringResource(R.string.detail_wake_locks)) {
                u.wakeMs?.let { DetailRow(stringResource(R.string.detail_wake_total), Format.duration(it / 1000 * 1000) +
                    (u.wakeCount?.let { c -> " · ${stringResource(R.string.times_count, c)}" } ?: "")) }
                u.components["Wake locks"]?.let { DetailRow(stringResource(R.string.detail_wake_energy), String.format(Locale.US, "%.2f mAh", it)) }
                locks.take(8).forEach { w -> DetailRow(w.name, "${Format.duration(w.ms / 1000 * 1000)} · ${stringResource(R.string.times_count, w.count)}", mono = true) }
                Text(stringResource(R.string.wake_lock_overlap_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val radios = listOf("Mobile radio", "Wi-Fi", "Bluetooth").mapNotNull { k -> u.components[k]?.let { k to it } }
            if (radios.isNotEmpty()) DetailGroup(stringResource(R.string.detail_network)) {
                radios.forEach { (k, v) -> DetailRow(k, String.format(Locale.US, "%.2f mAh", v)) }
            }
            val sensors = listOf("Sensors", "GNSS").mapNotNull { k -> u.components[k]?.let { k to it } }
            if (sensors.isNotEmpty()) DetailGroup(stringResource(R.string.detail_sensors)) {
                sensors.forEach { (k, v) -> DetailRow(k, String.format(Locale.US, "%.2f mAh", v)) }
            }
            val shown = setOf("CPU", "Wake locks", "Mobile radio", "Wi-Fi", "Bluetooth", "Sensors", "GNSS")
            val other = u.components.filterKeys { it !in shown }.filterValues { it > 0 }
            if (other.isNotEmpty()) DetailGroup(stringResource(R.string.detail_other)) {
                other.entries.sortedByDescending { it.value }.forEach { (k, v) -> DetailRow(k, String.format(Locale.US, "%.2f mAh", v)) }
            }
            Text(stringResource(R.string.app_usage_estimate_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DetailGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(title, style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
        Text(label, Modifier.weight(1f), style = if (mono) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
    }
}

/**
 * Without privileged statistics, usage access still gives real per-app foreground time for the
 * interval. It is shown as activity, never as battery attribution.
 */
@Composable
private fun AppActivity(interval: Pair<Long, Long>, names: AppNames) {
    val ctx = LocalContext.current
    val rows by produceState<List<Pair<AppName, Long>>?>(null, interval, names) {
        value = withContext(Dispatchers.IO) {
            if (BatteryStatsAccess.usageEventsAllowed(ctx)) {
                foregroundTime(ctx, interval.first, interval.second).take(8).map { (pkg, ms) ->
                    names.packageName(pkg) to ms
                }
            } else null
        }
    }
    val list = rows ?: return
    Column(Modifier.padding(horizontal = Space.gutter), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        Text(stringResource(R.string.app_activity_note), Modifier.padding(horizontal = Space.xs, vertical = Space.s),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        list.forEachIndexed { i, (name, ms) ->
            Segment(i, list.size, name.label,
                supporting = stringResource(R.string.metric_foreground, Format.duration(ms / 1000 * 1000)),
                leading = { AppIcon(name.app, names) }, horizontalPadding = 0.dp)
        }
    }
}

private fun foregroundTime(ctx: Context, from: Long, to: Long): List<Pair<String, Long>> {
    val usm = ctx.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
    val events = runCatching { usm.queryEvents(from, to) }.getOrNull() ?: return emptyList()
    val resumed = HashMap<String, Long>()
    val total = HashMap<String, Long>()
    val e = UsageEvents.Event()
    while (events.hasNextEvent()) {
        events.getNextEvent(e)
        when (e.eventType) {
            UsageEvents.Event.ACTIVITY_RESUMED -> resumed.putIfAbsent(e.packageName, e.timeStamp)
            UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> resumed.remove(e.packageName)?.let { start ->
                total[e.packageName] = (total[e.packageName] ?: 0L) + (e.timeStamp - start)
            }
        }
    }
    resumed.forEach { (pkg, start) -> total[pkg] = (total[pkg] ?: 0L) + (to - start).coerceAtLeast(0) }
    return total.entries.filter { it.value >= 1000 }.sortedByDescending { it.value }.map { it.key to it.value }
}

// ---------------------------------------------------------------- components and wake locks

private fun LazyListScope.componentSection(attribution: Attribution?) {
    val components = attribution?.components?.filterValues { it > 0.005 }.orEmpty()
    if (components.isEmpty()) return
    section(R.string.components_power)
    item("components-note") {
        Text(stringResource(R.string.components_note), Modifier.padding(horizontal = Space.gutter + Space.xs).padding(bottom = Space.s),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val list = components.entries.sortedByDescending { it.value }
    val max = list.first().value
    itemsIndexed(list, key = { _, e -> "c_${e.key}" }) { i, e ->
        val apps = attribution?.appComponents?.get(e.key)
        Segment(i, list.size, e.key,
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    if (apps != null) Text(stringResource(R.string.component_apps_share, String.format(Locale.US, "%.1f", apps),
                        String.format(Locale.US, "%.1f", (e.value - apps).coerceAtLeast(0.0))), style = MaterialTheme.typography.bodySmall)
                    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
                        Box(Modifier.fillMaxWidth((e.value / max).toFloat().coerceIn(0.01f, 1f)).height(4.dp).clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary))
                    }
                }
            },
            trailing = { Text(String.format(Locale.US, "%.1f mAh", e.value), style = MaterialTheme.typography.titleSmall) })
    }
}

// ---------------------------------------------------------------- app identity

/** How a batterystats uid reads in the UI. */
internal data class AppName(val label: String, val detail: String?, val app: ApplicationInfo?)

private val packageLabels = Dispatchers.IO.limitedParallelism(1)
private val packageIcons = Dispatchers.IO.limitedParallelism(1)

/** Shared across tabs and sheets for the current visit and resource configuration. */
private class AppNames(private val ctx: Context) {
    private val uids = LruCache<Int, AppName>(256)
    private val packages = LruCache<String, AppName>(256)
    private val icons = LruCache<ApplicationInfo, ImageBitmap>(96)
    fun cached(uid: Int): AppName? = uids[uid]
    fun cachedIcon(app: ApplicationInfo): ImageBitmap? = icons[app]

    suspend fun uid(uid: Int): AppName = withContext(packageLabels) {
        uids[uid] ?: resolve(uid).also { uids.put(uid, it) }
    }

    suspend fun packageName(pkg: String): AppName = withContext(packageLabels) { resolvePackage(pkg) }

    suspend fun icon(app: ApplicationInfo): ImageBitmap? = withContext(packageIcons) {
        icons[app] ?: runCatching { app.loadIcon(ctx.packageManager).toBitmap(96, 96).asImageBitmap() }
            .getOrNull()?.also { icons.put(app, it) }
    }

    private fun resolvePackage(pkg: String): AppName = packages[pkg] ?: run {
        val pm = ctx.packageManager
        val app = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
        AppName(app?.loadLabel(pm)?.toString() ?: pkg, null, app).also { packages.put(pkg, it) }
    }

    private fun resolve(uid: Int): AppName {
        val pm = ctx.packageManager
        if (uid == BatteryStatsParser.ISOLATED) return AppName(ctx.getString(R.string.usage_isolated), null, null)
        val user = uid / 100_000
        val myUser = Process.myUid() / 100_000
        // Another user's uid (work profile, secondary user) resolves through the same app id here.
        val local = if (user != myUser) myUser * 100_000 + uid % 100_000 else uid
        val infos = pm.getPackagesForUid(local).orEmpty().map(::resolvePackage).filter { it.app != null }
        val app = infos.firstOrNull()?.app
        val appLabel = infos.firstOrNull()?.label
        val shared = if (infos.size != 1) pm.getNameForUid(local)?.substringBefore(':') else null
        val userNote = if (user != myUser) ctx.getString(R.string.usage_other_user, user) else null
        val label = when {
            uid % 100_000 == 0 -> ctx.getString(R.string.usage_root)
            uid % 100_000 == 1000 -> ctx.getString(R.string.usage_system)
            infos.size == 1 -> appLabel ?: "UID $uid"
            infos.size > 1 -> shared ?: appLabel ?: "UID $uid"
            uid % 100_000 >= 10_000 -> ctx.getString(R.string.usage_removed_app)
            else -> shared ?: "UID $uid"
        }
        val detail = listOfNotNull(
            when {
                infos.size > 1 -> ctx.getString(R.string.usage_shared_uid, infos.size)
                app != null && appLabel != app.packageName -> app.packageName
                else -> "UID $uid"
            },
            userNote,
        ).joinToString(" · ")
        return AppName(label, detail, app)
    }
}

@Composable
private fun rememberAppName(names: AppNames, uid: Int, visible: Boolean = true): AppName? {
    var name by remember(names, uid) { mutableStateOf(names.cached(uid)) }
    LaunchedEffect(names, uid, visible) {
        if (visible && name == null) name = names.uid(uid)
    }
    return name
}

@Composable
private fun AppIcon(app: ApplicationInfo?, names: AppNames, visible: Boolean = true, waiting: Boolean = false) {
    if (app?.packageName == LocalContext.current.packageName) {
        LauncherIcon(36.dp)
        return
    }
    val size = Modifier.size(36.dp)
    if (app == null) {
        if (waiting) Spacer(size)
        else Box(size.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest))
        return
    }
    var icon by remember(names, app) { mutableStateOf(names.cachedIcon(app)) }
    LaunchedEffect(names, app, visible) {
        if (visible && icon == null) icon = names.icon(app)
    }
    icon?.let { Image(it, null, size) } ?: Spacer(size)
}
