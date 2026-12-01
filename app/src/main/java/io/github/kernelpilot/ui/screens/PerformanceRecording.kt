package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.RecordingOverlayAppearance
import io.github.kernelpilot.data.Settings as AppSettings
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.monitor.recording.MILLI_NS
import io.github.kernelpilot.monitor.recording.RecorderStatus
import io.github.kernelpilot.monitor.recording.RecordingEnd
import io.github.kernelpilot.monitor.recording.RecordingPhase
import io.github.kernelpilot.monitor.recording.RecordingSummary
import io.github.kernelpilot.ui.components.AppSwitch
import io.github.kernelpilot.ui.components.EmptyState
import io.github.kernelpilot.ui.components.ExpressiveTabs
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.SubmenuHeading
import io.github.kernelpilot.ui.components.SubmenuScaffold
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.theme.Space
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun PerformanceRecordingScreen(onResult: (Long) -> Unit, onCompare: (Long, Long) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by graph.recorder.status.collectAsStateWithLifecycle()
    val root by graph.priv.state.collectAsStateWithLifecycle()
    val sessions = recordingHistory()
    val pager = rememberPagerState { 2 }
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
                permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")))
            }
        }
    }

    SubmenuScaffold { padding ->
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding() + Space.s)) {
            SubmenuHeading(stringResource(R.string.performance_recording))
            ExpressiveTabs(pager, listOf(R.string.recording_setup_tab, R.string.recording_history_tab))
            HorizontalPager(pager, Modifier.weight(1f)) { page ->
                if (page == 0) {
                    LazyColumn(
                        Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = Space.l, bottom = LocalToolbarClearance.current + Space.xl),
                        verticalArrangement = Arrangement.spacedBy(Space.l),
                    ) {
                        item("target") {
                            RecordingSetup(
                                state, root, error, onEnable = ::openOverlay,
                                onDismiss = { PerfMonService.dismissRecorder(context) },
                            )
                        }
                        sessions?.firstOrNull()?.let { latest ->
                            item("latest") {
                                Segment(
                                    0, 1, "Latest recording",
                                    supporting = "${latest.target.label} · ${recordingElapsed(latest.durationNs / MILLI_NS)} · ${recordingDate(latest.createdAt)}",
                                    trailing = { Icon(Icons.Rounded.ChevronRight, null) },
                                    onClick = { onResult(latest.id) },
                                )
                            }
                        }
                        item("appearance") { RecordingAppearanceSettings() }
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
private fun RecordingSetup(state: RecorderStatus, root: RootState, error: String?, onEnable: () -> Unit, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.primaryContainer,
    ) {
        Column(Modifier.padding(Space.l), verticalArrangement = Arrangement.spacedBy(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.m)) {
                RecordingIcon(state.target?.packageName.takeIf { state.enabled }, 44)
                Column(Modifier.weight(1f)) {
                    Text(
                        if (state.phase == RecordingPhase.RECORDING) state.target?.label ?: "Recording overlay"
                        else "Recording overlay",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(when (state.phase) {
                        RecordingPhase.STARTING -> "Finding the foreground app"
                        RecordingPhase.RECORDING -> "Recording · ${recordingElapsed(state.elapsedMs)}"
                        RecordingPhase.SAVING -> "Saving recording"
                        RecordingPhase.IDLE -> if (state.enabled) {
                            state.lastEnd?.let { "${recordingEndLabel(it)} · Overlay ready" } ?: "Overlay ready"
                        } else "Open an app or game, then tap Play to record it."
                    }, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Button(
                onClick = if (state.enabled) onDismiss else onEnable,
                enabled = state.phase != RecordingPhase.SAVING && (state.enabled || root != RootState.CHECKING),
            ) {
                Text(if (state.enabled) stringResource(R.string.recording_close_overlay) else "Enable overlay")
            }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable
private fun RecordingAppearanceSettings() {
    val prefs by graph.settingsSnapshot.collectAsStateWithLifecycle()
    val saved = RecordingOverlayAppearance.from(prefs)
    val dynamic = prefs?.get(AppSettings.dynamicColor.key) ?: AppSettings.dynamicColor.default
    val theme = prefs?.get(AppSettings.theme.key) ?: AppSettings.theme.default
    var width by remember(saved.widthDp) { mutableIntStateOf(saved.widthDp) }
    var height by remember(saved.heightDp) { mutableIntStateOf(saved.heightDp) }
    var opacity by remember(saved.opacity) { mutableFloatStateOf(saved.opacity) }
    fun <T> save(pref: Pref<T>, value: T) {
        graph.scope.launch(start = CoroutineStart.UNDISPATCHED) { graph.settings.set(pref, value) }
    }

    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = Space.gutter), verticalArrangement = Arrangement.spacedBy(Space.s)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recording overlay", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = {
                width = AppSettings.recordingWidthDp.default
                height = AppSettings.recordingHeightDp.default
                opacity = AppSettings.recordingOpacity.default
                graph.scope.launch { graph.settings.resetRecordingAppearance() }
            }) { Text("Reset") }
        }
        Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainer) {
            Column(Modifier.fillMaxWidth().padding(Space.m)) {
                Text("Preview", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                Spacer(Modifier.height(Space.s))
                Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerHigh) {
                    BoxWithConstraints(
                        Modifier.fillMaxWidth().height(112.dp).background(
                            Brush.horizontalGradient(listOf(colors.secondaryContainer, colors.tertiaryContainer)),
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        AndroidView(
                            modifier = Modifier.size(width.dp.coerceAtMost(maxWidth), height.dp),
                            factory = { ctx ->
                                PerfMonService.OverlayView(ctx).apply {
                                    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                    recording = RecorderStatus(phase = RecordingPhase.RECORDING, elapsedMs = 12_000, fps = 120f)
                                    contentDescription = null
                                }
                            },
                            update = { view ->
                                view.setPalette(dynamic, theme)
                                view.recordingBackgroundOpacity = opacity
                                view.fpsOnly = saved.fpsOnly
                            },
                        )
                    }
                }
                Spacer(Modifier.height(Space.m))
                Row(
                    Modifier.fillMaxWidth().toggleable(
                        value = saved.fpsOnly, role = Role.Switch, onValueChange = { save(AppSettings.recordingFpsOnly, it) },
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.m),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("FPS only", style = MaterialTheme.typography.titleMedium)
                        Text("Hide the timer and keep Play / Stop", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    AppSwitch(checked = saved.fpsOnly, onCheckedChange = null)
                }
                Spacer(Modifier.height(Space.m))
                val widths = RecordingOverlayAppearance.widthRange
                val heights = RecordingOverlayAppearance.heightRange
                SliderRow("Width", saved.widthDp.toFloat(), widths.first.toFloat()..widths.last.toFloat(),
                    { "${it.roundToInt()} dp" }, onChange = { width = it.roundToInt() }, horizontalPadding = 0.dp) {
                    save(AppSettings.recordingWidthDp, it.roundToInt())
                }
                SliderRow("Height", saved.heightDp.toFloat(), heights.first.toFloat()..heights.last.toFloat(),
                    { "${it.roundToInt()} dp" }, onChange = { height = it.roundToInt() }, horizontalPadding = 0.dp) {
                    save(AppSettings.recordingHeightDp, it.roundToInt())
                }
                SliderRow("Background opacity", saved.opacity, RecordingOverlayAppearance.opacityRange,
                    { "${(it * 100).roundToInt()}%" }, onChange = { opacity = it }, horizontalPadding = 0.dp) {
                    save(AppSettings.recordingOpacity, (it * 100).roundToInt() / 100f)
                }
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
    val apps = sessions.distinctBy { it.target.packageName }.map { it.target }.sortedBy { it.label.lowercase() }
    val currentFilter = filter?.takeIf { pkg -> apps.any { it.packageName == pkg } }
    val shown = order.apply(sessions.filter {
        it.target.packageName == reference?.target?.packageName || reference == null &&
            (currentFilter == null || it.target.packageName == currentFilter)
    })
    val counts = sessions.groupingBy { it.target.packageName }.eachCount()
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        item("filters") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
                horizontalArrangement = Arrangement.SpaceBetween,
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
        items(shown, key = { it.id }) { session ->
            Segment(0, 1, session.target.label,
                supporting = buildString {
                    append("${recordingDate(session.createdAt)} · ${recordingElapsed(session.durationNs / MILLI_NS)}")
                    append("\n${recordingNumber(session.frames.averageFps)} FPS · 1% low ${recordingNumber(session.frames.low1)}")
                    session.power.averageWatts?.let { append(" · ${recordingMeasure(it, "W", 2)}") }
                    if (session.end != RecordingEnd.SAVED) session.end?.let { append("\n${recordingEndLabel(it)}") }
                },
                leading = { RecordingIcon(session.target.packageName, 36) },
                enabled = reference?.id != session.id,
                trailing = {
                    if (reference == null) RecordingActions(
                        canCompare = (counts[session.target.packageName] ?: 0) > 1,
                        onCompare = { baseline = session.id },
                        onDelete = { onDelete(session.id) },
                    ) else if (reference.id != session.id) Icon(Icons.Rounded.ChevronRight, null)
                },
                onClick = {
                    if (reference == null) onResult(session.id)
                    else if (reference.id != session.id) { baseline = null; onCompare(reference.id, session.id) }
                },
            )
        }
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
    NEWEST("Newest"), LONGEST("Longest"), FPS("Highest FPS"), LOWS("Best 1% low");

    fun apply(values: List<RecordingSummary>) = when (this) {
        NEWEST -> values.sortedByDescending { it.createdAt }
        LONGEST -> values.sortedByDescending { it.durationNs }
        FPS -> values.sortedByDescending { it.frames.averageFps }
        LOWS -> values.sortedByDescending { it.frames.low1 }
    }
}

@Composable
internal fun RecordingIcon(pkg: String?, size: Int) {
    val ctx = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, pkg) {
        value = withContext(Dispatchers.IO) {
            pkg?.let { runCatching { ctx.packageManager.getApplicationIcon(it).toBitmap(96, 96).asImageBitmap() }.getOrNull() }
        }
    }
    val modifier = Modifier.size(size.dp)
    bitmap?.let { Image(it, null, modifier) } ?: Surface(modifier, MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Apps, null, Modifier.size((size / 2).dp)) }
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
private fun <T> RecordingMenu(label: String, choices: List<Pair<String, T>>, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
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

internal fun recordingDate(millis: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
internal fun recordingNumber(value: Double?, decimals: Int = 1) = value?.let { String.format(Locale.getDefault(), "%.${decimals}f", it) } ?: "—"
internal fun recordingMeasure(value: Double?, unit: String, decimals: Int = 1) = value?.let { "${recordingNumber(it, decimals)} $unit" } ?: "—"

internal fun recordingElapsed(ms: Long): String {
    val s = ms / 1000
    return if (s < 3600) String.format(Locale.getDefault(), "%d:%02d", s / 60, s % 60)
    else String.format(Locale.getDefault(), "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
}
