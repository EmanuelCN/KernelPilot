package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import io.github.kernelpilot.ui.components.LauncherIcon
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.monitor.recording.MILLI_NS
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingSummary
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.ScreenScaffold
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.nav.LocalSearchLanding
import io.github.kernelpilot.ui.search.SearchLazyColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.text.SimpleDateFormat
import android.util.LruCache
import java.util.Date
import java.util.Locale

@Composable
internal fun PerformanceRecordingScreen(
    onResult: (Long) -> Unit,
    onCompare: (Long, Long) -> Unit,
    onSetupOpened: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val sessions = recordingHistory()
    val pager = rememberPagerState(initialPage = if (onSetupOpened != null) 0 else LocalSearchLanding.current?.tab ?: 0) { 2 }
    LaunchedEffect(onSetupOpened != null) {
        if (onSetupOpened != null) {
            pager.scrollToPage(0)
            onSetupOpened()
        }
    }
    var deleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }

    fun enableOverlay() {
        try {
            PerfMonService.enableRecordingOverlay(context)
            error = null
        } catch (_: IllegalStateException) {
            error = "Android could not open the recording overlay."
        } catch (_: SecurityException) {
            error = "Android could not open the recording overlay."
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(context)) enableOverlay()
        else error = "Allow KernelPilot to display over other apps to use the recording controls."
    }
    fun openOverlay() {
        scope.launch {
            if (root != RootState.GRANTED && !graph.priv.request()) {
                error = "Grant KernelPilot root access in your root manager."
            } else if (Settings.canDrawOverlays(context)) {
                enableOverlay()
            } else {
                permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri()))
            }
        }
    }

    RecordingScaffold(
        title = stringResource(R.string.performance_recording),
        tabs = { ExpressiveTabs(pager, listOf(R.string.recording_setup_tab, R.string.recording_history_tab)) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            HorizontalPager(pager, Modifier.weight(1f)) { page ->
                if (page == 0) {
                    SearchLazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Space.gutter, end = Space.gutter, top = Space.s,
                            bottom = padding.calculateBottomPadding() + Space.s,
                        ),
                        verticalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        item("overlay") {
                            RecordingOverlayCard(root, error, onEnable = ::openOverlay,
                                onDismiss = { PerfMonService.dismissRecorder(context) })
                        }
                        item("appearance") { RecordingAppearanceCard() }
                    }
                } else {
                    RecordingHistoryList(sessions, onResult, onCompare) { deleteId = it }
                }
            }
        }
    }
    deleteId?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteId = null },
            title = { Text("Delete recording?") },
            text = { Text("The saved session and its measurements will be removed.") },
            confirmButton = {
                TextButton(onClick = {
                    deleteId = null
                    scope.launch { withContext(Dispatchers.IO) { graph.recorder.store.delete(id) } }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteId = null }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun RecordingScaffold(
    title: String,
    tabs: @Composable () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    ScreenScaffold(belowBar = {
        Column(Modifier.fillMaxWidth().padding(top = Space.s)) {
            SubmenuHeading(title)
            tabs()
        }
    }) { padding ->
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
            content(padding)
        }
    }
}

@Composable
internal fun RecordingSection(title: String, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Space.xs), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary)
        trailing()
    }
}

@Composable
internal fun RecordingSurface(
    modifier: Modifier = Modifier,
    tonal: Boolean = false,
    spacing: androidx.compose.ui.unit.Dp = Space.s,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxWidth(), shape = if (tonal) MaterialTheme.shapes.extraLarge else MaterialTheme.shapes.large,
        color = if (tonal) colors.primaryContainer else colors.surfaceContainer,
        contentColor = if (tonal) colors.onPrimaryContainer else colors.onSurface) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

@Composable
internal fun <T> RecordingChoices(
    values: List<T>, selected: T, label: (T) -> String, modifier: Modifier = Modifier,
    compact: Boolean = false, onPick: (T) -> Unit,
) {
    Row(modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        values.forEachIndexed { index, value ->
            val shapes = when (index) {
                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                values.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
            }
            ToggleButton(checked = value == selected, onCheckedChange = { if (value != selected) onPick(value) },
                modifier = Modifier.weight(1f), shapes = shapes,
                contentPadding = PaddingValues(horizontal = if (compact) Space.xxs else Space.xs, vertical = Space.xs)) {
                Text(label(value), style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

@Composable
private fun RecordingHistoryList(
    sessions: List<RecordingSummary>?, onResult: (Long) -> Unit, onCompare: (Long, Long) -> Unit, onDelete: (Long) -> Unit,
) {
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var order by rememberSaveable { mutableStateOf(RecordingOrder.NEWEST) }
    var baseline by rememberSaveable { mutableStateOf<Long?>(null) }
    val reference = sessions?.firstOrNull { it.id == baseline }
    if (sessions == null) {
        Loading()
        return
    }
    if (sessions.isEmpty()) {
        EmptyState(Icons.Rounded.History, "Saved recordings appear here.")
        return
    }
    val apps = remember(sessions) {
        sessions.distinctBy { it.target.packageName }.map { it.target }.sortedBy { it.label.lowercase() }
    }
    val currentFilter = filter?.takeIf { pkg -> apps.any { it.packageName == pkg } }
    val shown = remember(sessions, order, reference, currentFilter) {
        order.apply(sessions.filter {
            it.target.packageName == reference?.target?.packageName || reference == null &&
                (currentFilter == null || it.target.packageName == currentFilter)
        })
    }
    val counts = remember(sessions) { sessions.groupingBy { it.target.packageName }.eachCount() }
    val groups = remember(shown, order) {
        if (order == RecordingOrder.NEWEST) {
            val month = SimpleDateFormat("MMMM yyyy", Locale.getDefault())
            shown.groupBy { month.format(Date(it.createdAt)) }
        } else mapOf("Recordings" to shown)
    }
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(start = Space.gutter, end = Space.gutter,
            top = Space.m, bottom = LocalToolbarClearance.current + Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.xxs),
    ) {
        item("filters") {
            Row(
                Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (reference == null) {
                    Box(Modifier.weight(1f)) {
                        RecordingMenu(apps.firstOrNull { it.packageName == currentFilter }?.label ?: "All apps",
                            listOf("All apps" to "") + apps.map { it.label to it.packageName }) { filter = it.ifEmpty { null } }
                    }
                    RecordingMenu(order.label, RecordingOrder.entries.map { it.label to it }) { order = it }
                } else {
                    Text("Select another ${reference.target.label} recording", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { baseline = null }) { Text("Cancel") }
                }
            }
        }
        groups.forEach { (name, records) ->
            item("month_$name") {
                Box(Modifier.padding(vertical = Space.s)) {
                    RecordingSection(name) {
                        Text(if (records.size == 1) "1 recording" else "${records.size} recordings",
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            items(records.size, key = { records[it].id }) { index ->
                val session = records[index]
                RecordingHistoryCard(session, index, records.size, enabled = reference?.id != session.id,
                    onOpen = {
                        if (reference == null) onResult(session.id)
                        else if (reference.id != session.id) { baseline = null; onCompare(reference.id, session.id) }
                    }) {
                    if (reference == null) RecordingActions(
                        canCompare = (counts[session.target.packageName] ?: 0) > 1,
                        onCompare = { baseline = session.id },
                        onDelete = { onDelete(session.id) },
                    ) else if (reference.id != session.id) Icon(Icons.Rounded.ChevronRight, null)
                }
            }
        }
    }
}

@Composable
private fun RecordingHistoryCard(
    session: RecordingSummary, index: Int, count: Int, latest: Boolean = false, enabled: Boolean = true,
    onOpen: () -> Unit, trailing: @Composable () -> Unit,
) {
    val top = if (index == 0) 20.dp else 5.dp
    val bottom = if (index == count - 1) 20.dp else 5.dp
    val colors = MaterialTheme.colorScheme
    Surface(onClick = onOpen, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(top, top, bottom, bottom), color = colors.surfaceContainer) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                RecordingIcon(session.target.packageName, 40)
                Column(Modifier.weight(1f)) {
                    Text(session.target.label, style = MaterialTheme.typography.titleMedium)
                    Text("${recordingShortDate(session.createdAt)} · ${recordingElapsed(session.durationNs / MILLI_NS)}",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    session.end?.takeIf { it != RecordingEnd.SAVED }?.let {
                        Text(recordingEndLabel(it), style = MaterialTheme.typography.labelSmall, color = colors.error)
                    }
                }
                trailing()
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                RecordingMetric("Average FPS", recordingNumber(session.frames.averageFps), Modifier.weight(1f))
                if (!latest) RecordingMetric("1% low (P99)", recordingNumber(session.frames.low1), Modifier.weight(1f))
                RecordingMetric("Average power", recordingMeasure(session.power.averageWatts, "W", 2), Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun RecordingMetric(
    label: String, value: String, modifier: Modifier = Modifier,
    valueColor: androidx.compose.ui.graphics.Color = LocalContentColor.current,
    large: Boolean = false,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value, style = (if (large) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium)
            .copy(fontFeatureSettings = "tnum"), color = valueColor)
        Text(label, style = MaterialTheme.typography.labelMedium, color = LocalContentColor.current.copy(alpha = .8f))
    }
}

@Composable
private fun RecordingActions(canCompare: Boolean, onCompare: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Rounded.MoreVert, "Recording options") }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            if (canCompare) DropdownMenuItem(
                text = { Text("Compare") }, onClick = { expanded = false; onCompare() },
            )
            DropdownMenuItem(text = { Text("Delete") }, leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                onClick = { expanded = false; onDelete() })
        }
    }
}

private enum class RecordingOrder(val label: String) {
    NEWEST("Newest"), LONGEST("Longest"), FPS("Highest FPS"), LOWS("Best 1% low (P99)");

    fun apply(values: List<RecordingSummary>) = when (this) {
        NEWEST -> values.sortedByDescending { it.createdAt }
        LONGEST -> values.sortedByDescending { it.durationNs }
        FPS -> values.sortedByDescending { it.frames.averageFps }
        LOWS -> values.sortedByDescending { it.frames.low1 }
    }
}

private val recordingIcons = LruCache<String, ImageBitmap>(32)

@Composable
internal fun RecordingIcon(pkg: String?, size: Int) {
    val ctx = LocalContext.current
    if (pkg == ctx.packageName) {
        LauncherIcon(size.dp)
        return
    }
    val bitmap by produceState(pkg?.let(recordingIcons::get), pkg) {
        value = pkg?.let { name ->
            recordingIcons.get(name) ?: withContext(Dispatchers.IO) {
                runCatching { ctx.packageManager.getApplicationIcon(name).toBitmap(96, 96).asImageBitmap() }
                    .getOrNull()?.also { recordingIcons.put(name, it) }
            }
        }
    }
    val modifier = Modifier.size(size.dp)
    bitmap?.let { Image(it, null, modifier.clip(CircleShape)) } ?: Surface(modifier, MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.MonitorHeart, null, Modifier.size((size / 2).dp)) }
    }
}

@Composable
internal fun recordingHistory(): List<RecordingSummary>? {
    val store = graph.recorder.store
    val changes by store.changes.collectAsStateWithLifecycle()
    return produceState<List<RecordingSummary>?>(null, changes) {
        value = withContext(Dispatchers.IO) { store.history() }
    }.value
}

@Composable
internal fun <T> RecordingMenu(label: String, choices: List<Pair<String, T>>, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        FilledTonalButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = Space.m)) {
            Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded, { expanded = false }) {
            choices.forEach { (name, value) -> DropdownMenuItem(text = { Text(name) }, onClick = { expanded = false; onSelect(value) }) }
        }
    }
}

@Composable
internal fun RecordingNote(text: String) {
    Text(text, Modifier.padding(horizontal = Space.gutter, vertical = Space.xs),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun recordingEndLabel(end: RecordingEnd): String = when (end) {
    RecordingEnd.SAVED -> "Saved"
    RecordingEnd.APP_SWITCH -> "Interrupted · app switched"
    RecordingEnd.FOCUS_UNAVAILABLE -> "Interrupted · focus unavailable"
    RecordingEnd.SCREEN_OFF -> "Interrupted · screen off"
    RecordingEnd.DISMISSED -> "Interrupted · overlay closed"
    RecordingEnd.SERVICE_ENDED -> "Interrupted · overlay ended"
    RecordingEnd.PROCESS_ENDED -> "Interrupted · KernelPilot stopped"
    RecordingEnd.ERROR -> "Interrupted · recording error"
}

private fun recordingShortDate(millis: Long): String =
    SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(millis))

internal fun recordingDate(millis: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
internal fun recordingNumber(value: Double?, decimals: Int = 1) = value?.let { String.format(Locale.getDefault(), "%.${decimals}f", it) } ?: "—"
internal fun recordingMeasure(value: Double?, unit: String, decimals: Int = 1) = value?.let { "${recordingNumber(it, decimals)} $unit" } ?: "—"

internal fun recordingElapsed(ms: Long): String {
    val s = ms / 1000
    return if (s < 3600) String.format(Locale.getDefault(), "%d:%02d", s / 60, s % 60)
    else String.format(Locale.getDefault(), "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}
