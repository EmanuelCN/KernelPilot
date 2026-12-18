package io.github.kernelpilot.ui.screens

import android.os.SystemClock
import android.view.View
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.RecordingOverlayAppearance
import io.github.kernelpilot.data.OverlayPalette
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.ui.components.OverlayTileRow
import io.github.kernelpilot.monitor.recording.RecorderStatus
import io.github.kernelpilot.monitor.recording.RecordingPhase
import io.github.kernelpilot.ui.components.AppSwitch
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.search.searchDetail
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun RecordingOverlayCard(root: RootState, error: String?, onEnable: () -> Unit, onDismiss: () -> Unit) {
    val state by graph.recorder.status.collectAsStateWithLifecycle()
    val colors = MaterialTheme.colorScheme
    val title = stringResource(R.string.recording_overlay_label)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = searchCardColor(colors.surfaceContainer)) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Column(Modifier.weight(1f)) {
                    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    val description = when (state.phase) {
                        RecordingPhase.STARTING -> "Finding the foreground app"
                        RecordingPhase.RECORDING -> listOfNotNull(state.target?.label, recordingElapsed(state.elapsedMs)).joinToString(" · ")
                        RecordingPhase.SAVING -> "Saving recording"
                        RecordingPhase.IDLE -> if (state.enabled) {
                            state.lastEnd?.let { "${recordingEndLabel(it)} · Enabled" } ?: stringResource(R.string.enabled)
                        } else stringResource(R.string.disabled)
                    }
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
                AppSwitch(
                    checked = state.enabled,
                    onCheckedChange = { if (it) onEnable() else onDismiss() },
                    modifier = Modifier.semantics { contentDescription = title },
                    enabled = state.phase != RecordingPhase.SAVING && (state.enabled || root != RootState.CHECKING),
                )
            }
            Text("Open an app or game and tap Play to record.", style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            OverlayTileRow(OverlayTile.RECORDING)
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.error) }
        }
    }
}

@Composable
internal fun RecordingAppearanceCard() {
    val prefs by graph.settingsSnapshot.collectAsStateWithLifecycle()
    val saved = RecordingOverlayAppearance.from(prefs)
    val (dynamic, theme) = OverlayPalette.from(prefs)
    var width by remember(saved.widthDp) { mutableFloatStateOf(saved.widthDp.toFloat()) }
    var height by remember(saved.heightDp) { mutableFloatStateOf(saved.heightDp.toFloat()) }
    var opacity by remember(saved.opacity) { mutableFloatStateOf(saved.opacity) }
    var fpsOnly by remember(saved.fpsOnly) { mutableStateOf(saved.fpsOnly) }
    val appearance = saved.copy(widthDp = width.roundToInt(), heightDp = height.roundToInt(), opacity = opacity)

    SideEffect { PerfMonService.previewRecordingAppearance(appearance.takeUnless { it == saved }) }
    DisposableEffect(Unit) {
        onDispose { PerfMonService.previewRecordingAppearance(null) }
    }

    fun <T> save(pref: Pref<T>, value: T) {
        graph.scope.launch(start = CoroutineStart.UNDISPATCHED) { graph.settings.set(pref, value) }
    }

    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = searchCardColor(MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(start = Space.m, end = Space.m, bottom = Space.xs)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Text("Overlay appearance", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = {
                    width = Settings.recordingWidthDp.default.toFloat()
                    height = Settings.recordingHeightDp.default.toFloat()
                    opacity = Settings.recordingOpacity.default
                    fpsOnly = Settings.recordingFpsOnly.default
                    graph.scope.launch(start = CoroutineStart.UNDISPATCHED) { graph.settings.resetRecordingAppearance() }
                }, contentPadding = ButtonDefaults.TextButtonWithIconContentPadding) {
                    Icon(Icons.Rounded.RestartAlt, null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text("Reset")
                }
            }
            RecordingOverlayPreview(appearance.widthDp, appearance.heightDp, appearance.opacity, fpsOnly, dynamic, theme)
            Row(
                Modifier.fillMaxWidth().padding(top = Space.xs).searchDetail(R.string.recording_display_mode),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Text(stringResource(R.string.recording_display_mode), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                    RecordingModeButton("FPS only", fpsOnly, ButtonGroupDefaults.connectedLeadingButtonShapes()) {
                        fpsOnly = true
                        save(Settings.recordingFpsOnly, true)
                    }
                    RecordingModeButton("Full", !fpsOnly, ButtonGroupDefaults.connectedTrailingButtonShapes()) {
                        fpsOnly = false
                        save(Settings.recordingFpsOnly, false)
                    }
                }
            }
            val widths = RecordingOverlayAppearance.widthRange
            val heights = RecordingOverlayAppearance.heightRange
            SliderRow(stringResource(R.string.width), width, widths.first.toFloat()..widths.last.toFloat(), { "${it.roundToInt()} dp" },
                onChange = { width = it }, horizontalPadding = 0.dp, modifier = Modifier.searchDetail(R.string.width), verticalPadding = Space.xs) {
                val value = it.roundToInt()
                width = value.toFloat()
                save(Settings.recordingWidthDp, value)
            }
            SliderRow(stringResource(R.string.height), height, heights.first.toFloat()..heights.last.toFloat(), { "${it.roundToInt()} dp" },
                onChange = { height = it }, horizontalPadding = 0.dp, modifier = Modifier.searchDetail(R.string.height), verticalPadding = Space.xs) {
                val value = it.roundToInt()
                height = value.toFloat()
                save(Settings.recordingHeightDp, value)
            }
            SliderRow(stringResource(R.string.recording_background_opacity), opacity, RecordingOverlayAppearance.opacityRange, { "${(it * 100).roundToInt()}%" },
                onChange = { opacity = it }, horizontalPadding = 0.dp, modifier = Modifier.searchDetail(R.string.recording_background_opacity), verticalPadding = Space.xs) {
                val value = (it * 100).roundToInt() / 100f
                opacity = value
                save(Settings.recordingOpacity, value)
            }
        }
    }
}

@Composable
private fun RecordingModeButton(label: String, selected: Boolean, shapes: ToggleButtonShapes, onSelect: () -> Unit) {
    val checkAlpha = animateFloatAsState(
        if (selected) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "Display mode check",
    )
    ToggleButton(
        checked = selected,
        onCheckedChange = { if (it) onSelect() },
        shapes = shapes,
        contentPadding = PaddingValues(horizontal = Space.m),
    ) {
        Icon(Icons.Rounded.Check, null, Modifier.size(14.dp).graphicsLayer { alpha = checkAlpha.value })
        Spacer(Modifier.width(Space.xs))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

@Composable
private fun RecordingOverlayPreview(width: Int, height: Int, opacity: Float, fpsOnly: Boolean, dynamic: Boolean, theme: String) {
    var startedAt by rememberSaveable { mutableStateOf<Long?>(null) }
    val recording = startedAt != null
    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(startedAt, fpsOnly) {
        val start = startedAt ?: return@LaunchedEffect
        if (fpsOnly) return@LaunchedEffect
        while (true) {
            val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)
            elapsedMs = elapsed
            delay(1000L - elapsed % 1000L)
        }
    }

    val motion = MaterialTheme.motionScheme
    val mode = updateTransition(fpsOnly, label = "Preview display mode")
    val progress by mode.animateFloat(transitionSpec = { motion.fastSpatialSpec() }, label = "FPS only") { if (it) 1f else 0f }
    // Animate the preview's presentation only. The saved dimensions apply in both modes.
    Surface(
        Modifier.fillMaxWidth()
            .layout { measurable, constraints ->
                val heightPx = lerp(140.dp, 124.dp, progress.coerceIn(0f, 1f)).roundToPx()
                val target = constraints.constrainHeight(heightPx)
                val child = measurable.measure(constraints.copy(minHeight = target, maxHeight = target))
                layout(child.width, child.height) { child.place(0, 0) }
            }
            .motionFrameRate(mode.isRunning || mode.currentState != mode.targetState),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Column(Modifier.padding(Space.s)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val style = MaterialTheme.typography.labelSmall
                val color = MaterialTheme.colorScheme.onSurfaceVariant
                Text("Live preview", style = style, color = color)
                Text("$width × $height dp", style = style.copy(fontFeatureSettings = "tnum"), color = color)
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val status = remember(recording, elapsedMs) {
                    val phase = if (recording) RecordingPhase.RECORDING else RecordingPhase.IDLE
                    RecorderStatus(phase = phase, elapsedMs = elapsedMs, fps = 120f)
                }
                val action = if (recording) "Stop preview recording" else "Start preview recording"
                Box(
                    Modifier.semantics { contentDescription = action }
                        .clickable(role = Role.Button, onClickLabel = action, indication = null, interactionSource = null) {
                            elapsedMs = 0L
                            startedAt = if (recording) null else SystemClock.elapsedRealtime()
                        }
                        .minimumInteractiveComponentSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    key(dynamic, theme) {
                        AndroidView(
                            modifier = Modifier.layout { measurable, constraints ->
                                val scale = minOf(
                                    1f,
                                    constraints.maxWidth.toDp().value / width,
                                    constraints.maxHeight.toDp().value / height,
                                )
                                val child = measurable.measure(Constraints.fixed(
                                    constraints.constrainWidth((width * scale).dp.roundToPx()),
                                    constraints.constrainHeight((height * scale).dp.roundToPx()),
                                ))
                                layout(child.width, child.height) { child.place(0, 0) }
                            },
                            factory = { context ->
                                PerfMonService.OverlayView(context).apply {
                                    setPalette(dynamic, theme)
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                }
                            },
                            update = { view ->
                                view.fpsOnly = fpsOnly
                                view.recordingBackgroundOpacity = opacity
                                view.previewFpsOnlyFraction = progress.coerceIn(0f, 1f)
                                view.recording = status
                            },
                        )
                    }
                }
            }
        }
    }
}
