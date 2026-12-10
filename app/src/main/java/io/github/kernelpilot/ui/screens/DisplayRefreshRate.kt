package io.github.kernelpilot.ui.screens

import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.DisplayPanelInfo
import io.github.kernelpilot.data.DisplayPanelMode
import io.github.kernelpilot.data.DisplayPanelModes
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.matchesDisplayRate
import io.github.kernelpilot.data.refreshRates
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.components.AppDialog
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.Notice
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.components.SwitchSegment
import io.github.kernelpilot.ui.components.section
import io.github.kernelpilot.ui.nav.LocalMenuSettled
import io.github.kernelpilot.ui.search.SearchCategory
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import java.io.IOException
import java.text.NumberFormat
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val previewFling = tween<Float>(
    durationMillis = 1_350,
    easing = CubicBezierEasing(0.18f, 0f, 0.30f, 1f),
)

private val previewMotionScale = object : MotionDurationScale {
    override val scaleFactor = 1f
}

@Composable
internal fun DisplayRefreshRateTab(pad: PaddingValues, previewActive: Boolean) {
    val app = graph
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val menuSettled = LocalMenuSettled.current
    val visible by menuSettled
    val snackbar = LocalSnackbar.current
    val scope = rememberCoroutineScope()
    val displayManager = remember(context) { context.getSystemService(DisplayManager::class.java) }
    var display by remember(displayManager) { mutableStateOf(displayManager?.refreshRates()) }
    DisposableEffect(displayManager) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = onDisplayChanged(displayId)
            override fun onDisplayRemoved(displayId: Int) = onDisplayChanged(displayId)
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) display = displayManager?.refreshRates()
            }
        }
        displayManager?.registerDisplayListener(listener, null)
        display = displayManager?.refreshRates()
        onDispose { displayManager?.unregisterDisplayListener(listener) }
    }

    val root by app.priv.state.collectAsStateWithLifecycle()
    val baseline by remember(app) { app.settings.flow(Settings.displayRateBaseline) }.collectAsStateWithLifecycle("")
    val current by app.displayRates.policy.collectAsStateWithLifecycle()
    var busy by remember { mutableStateOf(false) }
    var panelInfo by remember { mutableStateOf(DisplayPanelInfo()) }
    val systemModes = panelInfo.modes
    var picker by rememberSaveable { mutableStateOf(false) }
    var pendingMode by remember { mutableStateOf<DisplayPanelMode?>(null) }
    val active = display?.active
    val publicModes = display?.modes.orEmpty()
    val modes = remember(active, publicModes, systemModes) {
        if (active == null) emptyList() else DisplayPanelModes.choices(active, systemModes + publicModes)
    }
    val supportsPolicy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val hasRoot = root == RootState.GRANTED
    LaunchedEffect(lifecycle, hasRoot, supportsPolicy, visible) {
        if (supportsPolicy && visible) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            app.displayRates.refreshPolicy(hasRoot)
        }
    }
    LaunchedEffect(hasRoot, active?.width, active?.height, menuSettled) {
        panelInfo = if (hasRoot) {
            snapshotFlow { menuSettled.value }.first { it }
            app.displayRates.panelInfo()
        } else DisplayPanelInfo()
    }
    val highest = modes.lastOrNull()?.rate
    val configuredRate = highest?.let { current?.limitAt(it) }
    val selected = modes.firstOrNull { configuredRate.matchesDisplayRate(it.rate) }
        ?: modes.firstOrNull { active?.rate.matchesDisplayRate(it.rate) } ?: modes.lastOrNull()
    val force = highest?.let { current?.forcedAt(it) } == true
    val reportedRate = display?.reportedRate?.takeIf { it.isFinite() && it > 0f }
    val lowerFrameworkDefault = panelInfo.frameworkDefaultRate?.takeIf {
        !force && configuredRate != null && configuredRate.matchesDisplayRate(selected?.rate) &&
            configuredRate > it + 0.05f &&
            reportedRate != null && reportedRate <= it + 0.05f
    }
    val locales = LocalConfiguration.current.locales
    val number = remember(locales) {
        NumberFormat.getNumberInstance(locales[0]).apply {
            maximumFractionDigits = 2
            isGroupingUsed = false
        }
    }
    fun label(value: Float) = resources.getString(R.string.refresh_rate_hz, number.format(value))
    fun modeLabel(mode: DisplayPanelMode) =
        if (active != null && !mode.sameResolution(active)) {
            resources.getString(R.string.display_rate_mode, label(mode.rate), mode.width, mode.height)
        } else label(mode.rate)

    fun apply(target: Float?, fixed: Boolean) {
        if (busy) return
        if (!hasRoot || !supportsPolicy) {
            scope.launch {
                snackbar.showSnackbar(resources.getString(
                    if (supportsPolicy) R.string.root_required_message else R.string.display_rate_unavailable,
                ))
            }
            return
        }
        busy = true
        app.scope.launch(Dispatchers.Main.immediate) {
            val confirmed = try {
                app.displayRates.apply(target, fixed)
            } catch (_: IOException) {
                null
            }
            if (confirmed == null) app.displayRates.refreshPolicy(hasRoot = true)
            busy = false
            snackbar.showSnackbar(resources.getString(when {
                confirmed == null -> R.string.display_rate_failed
                target == null -> R.string.display_rate_restored
                else -> R.string.display_rate_applied
            }))
        }
    }
    var showMismatch by remember { mutableStateOf(false) }
    LaunchedEffect(configuredRate, reportedRate, force, busy) {
        showMismatch = false
        if (!busy && configuredRate != null && reportedRate != null &&
            (reportedRate > configuredRate + 0.05f || force && reportedRate < configuredRate - 0.05f)
        ) {
            delay(700)
            showMismatch = true
        }
    }
    val preferredCandidate = selected?.takeIf { option ->
        showMismatch && force && hasRoot && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            systemModes.any { it.sameResolution(option) && it.rate.matchesDisplayRate(option.rate) }
    }

    fun prefer(mode: DisplayPanelMode) {
        if (busy) return
        pendingMode = null
        busy = true
        app.scope.launch(Dispatchers.Main.immediate) {
            val saved = try {
                app.displayRates.preferMode(mode)
            } catch (_: IOException) {
                false
            }
            busy = false
            snackbar.showSnackbar(resources.getString(
                if (saved) R.string.display_rate_mode_preferred else R.string.display_rate_mode_failed,
            ))
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
        top = pad.calculateTopPadding() + Space.s,
        bottom = pad.calculateBottomPadding() + Space.l,
    )) {
        section(R.string.display_rate_section)
        if (selected != null && modes.size > 1) {
            item("rate") {
                SettingChoiceRow(0, 2, R.string.display_rate_limit, modeLabel(selected), animateValue = true) {
                    if (!busy) picker = true
                }
            }
            item("force") {
                val supporting = if (lowerFrameworkDefault != null) {
                    stringResource(R.string.display_rate_framework_default, label(lowerFrameworkDefault), label(selected.rate))
                } else {
                    stringResource(R.string.display_rate_force_summary)
                }
                SwitchSegment(1, 2, stringResource(R.string.display_rate_force), force,
                    { fixed -> apply(selected.rate, fixed) },
                    supporting = supporting, enabled = hasRoot && supportsPolicy)
            }
        }
        if (!supportsPolicy || modes.size < 2) item("unsupported") {
            Notice(Icons.Rounded.Info, stringResource(if (supportsPolicy) R.string.display_rate_single_mode else R.string.display_rate_unavailable))
        }
        if (supportsPolicy && !hasRoot && (modes.size > 1 || baseline.isNotEmpty())) item("root") {
            Segment(0, 1, stringResource(R.string.root_access), supporting = stringResource(root.label()),
                enabled = root != RootState.CHECKING && !busy,
                onClick = { app.scope.launch { app.priv.request() } })
        }
        if (showMismatch && configuredRate != null && reportedRate != null) item("mismatch") {
            Notice(Icons.Rounded.Info, stringResource(R.string.display_rate_mismatch, label(configuredRate), label(reportedRate)))
        }
        if (preferredCandidate != null) item("preferred_mode") {
            Segment(0, 1, stringResource(R.string.display_rate_prefer_mode), enabled = !busy,
                onClick = { pendingMode = preferredCandidate })
        }
        if (supportsPolicy && baseline.isNotEmpty()) item("restore") {
            Segment(0, 1, stringResource(R.string.display_rate_restore),
                modifier = Modifier.padding(top = Space.m), enabled = hasRoot,
                onClick = { apply(null, fixed = false) })
        }
        item("preview") {
            RefreshRatePreview(
                previewActive, reportedRate?.let(::label),
                Modifier.heightIn(min = 200.dp).fillParentMaxHeight(0.56f),
            )
        }
    }
    if (picker && selected != null) ChoiceSheet(stringResource(R.string.display_rate_limit), modes, selected, ::modeLabel,
        { mode -> picker = false; apply(mode.rate, force) }, { picker = false })
    pendingMode?.let { mode ->
        AppDialog(
            onDismissRequest = { pendingMode = null },
            title = { Text(stringResource(R.string.display_rate_prefer_mode)) },
            text = { Text(stringResource(R.string.display_rate_prefer_mode_summary,
                resources.getString(R.string.display_rate_mode, label(mode.rate), mode.width, mode.height))) },
            confirmButton = { TextButton(onClick = { prefer(mode) }) { Text(stringResource(R.string.apply)) } },
            dismissButton = { TextButton(onClick = { pendingMode = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun RefreshRatePreview(active: Boolean, rateLabel: String?, modifier: Modifier) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var playback by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val playing = playback ?: !LocalReducedMotion.current
    val running = active && playing
    // Explicit playback runs even when Android's animator duration scale is zero.
    val previewContext = if (playback == true) previewMotionScale else EmptyCoroutineContext
    val categories = SearchCategory.entries
    val state = rememberLazyListState()
    val travel = with(LocalDensity.current) { 900.dp.toPx() }
    LaunchedEffect(lifecycle, running, travel, previewContext) {
        if (running) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(previewContext) {
                while (true) {
                    state.scroll {
                        var previousOffset = 0f
                        animate(0f, travel, animationSpec = previewFling) { offset, _ ->
                            scrollBy(offset - previousOffset)
                            previousOffset = offset
                        }
                    }
                    delay(450)
                }
            }
        }
    }
    val colors = MaterialTheme.colorScheme
    val frameRate = if (running && state.isScrollInProgress) {
        Modifier.preferredFrameRate(FrameRateCategory.High)
    } else Modifier
    Surface(
        modifier.fillMaxWidth().padding(horizontal = Space.gutter).padding(top = Space.xl),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surfaceContainer,
        contentColor = colors.onSurface,
    ) {
        Column(Modifier.padding(Space.m), verticalArrangement = Arrangement.spacedBy(Space.s)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                    Text(
                        stringResource(R.string.display_rate_preview),
                        modifier = Modifier.weight(1f, fill = false).alignByBaseline().semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (rateLabel != null) {
                        Text(
                            rateLabel,
                            modifier = Modifier.alignByBaseline(),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                FilledIconButton(
                    onClick = { playback = !playing },
                    modifier = Modifier.size(width = 52.dp, height = 32.dp),
                    shapes = IconButtonDefaults.shapes(),
                ) {
                    Icon(
                        if (playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                        stringResource(if (playing) R.string.display_rate_preview_stop else R.string.display_rate_preview_play),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            LazyColumn(
                state = state,
                userScrollEnabled = false,
                modifier = Modifier.fillMaxWidth().weight(1f)
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.surfaceContainerHighest)
                    .then(frameRate)
                    .clearAndSetSemantics { },
            ) {
                items(Int.MAX_VALUE) { index ->
                    val category = categories[index % categories.size]
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Space.l, vertical = Space.s),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.m),
                    ) {
                        Box(Modifier.size(44.dp).background(colors.secondaryContainer, MaterialTheme.shapes.large),
                            contentAlignment = Alignment.Center) {
                            Icon(category.icon, null, tint = colors.onSecondaryContainer)
                        }
                        Column {
                            Text(stringResource(category.title), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(category.description), style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
