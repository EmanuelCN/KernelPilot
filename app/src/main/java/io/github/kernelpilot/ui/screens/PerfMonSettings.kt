package io.github.kernelpilot.ui.screens

import android.content.Intent
import android.provider.Settings as AndroidSettings
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateValueAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.ElectricBolt
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.VideogameAsset
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.OverlayPalette
import io.github.kernelpilot.graph
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.ui.components.AppSwitch
import io.github.kernelpilot.ui.components.Loading
import io.github.kernelpilot.ui.components.OverlaySettingButton
import io.github.kernelpilot.ui.components.OverlaySettingRow
import io.github.kernelpilot.ui.components.OverlayTileRow
import io.github.kernelpilot.ui.components.overlaySettingActionWidth
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.search.SearchLazyColumn
import io.github.kernelpilot.ui.search.searchDetail
import io.github.kernelpilot.ui.search.searchCardColor
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private data class OverlayCapabilities(
    val topology: CpuTopology?, val gpu: GpuNodes?, val bus: Bus.Nodes?, val ufsHosts: List<Ufs.Host>, val cpuTemperature: Boolean,
)

private data class OverlayComponent(
    val pref: Pref<Boolean>, val label: Int, val icon: ImageVector, val available: Boolean = true,
)

private data class OverlayComponentGroup(val title: String, val rows: List<List<OverlayComponent>>)

private val refreshIntervals = listOf(500L, 1000L, 2000L, 3000L, 5000L)

private fun <T> Preferences.value(pref: Pref<T>): T = this[pref.key] ?: pref.default

@Composable
internal fun PerfMonTab(onRecording: () -> Unit) {
    val app = graph
    val preferences by app.settingsSnapshot.collectAsStateWithLifecycle()
    val saved = preferences ?: return Loading(Modifier.fillMaxSize())

    val context = LocalContext.current
    val enabled by PerfMonService.running.collectAsStateWithLifecycle()
    val root by app.priv.state.collectAsStateWithLifecycle()
    val capabilities by produceState<OverlayCapabilities?>(null, root) {
        value = withContext(Dispatchers.IO) {
            OverlayCapabilities(
                app.cachedTopology() ?: app.topology(),
                app.monitor.cachedGpuNodes() ?: app.monitor.gpuNodes(),
                app.monitor.cachedBusNodes() ?: app.monitor.busNodes(),
                app.monitor.cachedUfsHosts() ?: app.monitor.ufsHosts(),
                Thermal.cpuZones(app.monitor.thermalZones()).isNotEmpty(),
            )
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (AndroidSettings.canDrawOverlays(context)) PerfMonService.start(context)
    }
    var intervalSheet by rememberSaveable { mutableStateOf(false) }
    var componentsExpanded by rememberSaveable { mutableStateOf(true) }
    val refresh = saved.value(Settings.refreshMs)
    val opacity = rememberPerfMonSlider(saved.value(Settings.perfmonOpacity), 0f..1f)
    val width = rememberPerfMonSlider(saved.overlaySize(Settings.perfmonWidthDp), 80f..360f)
    val height = rememberPerfMonSlider(saved.overlaySize(Settings.perfmonHeightDp), 120f..600f)
    DisposableEffect(Unit) {
        onDispose {
            PerfMonService.endOpacityPreview()
            PerfMonService.endSizePreview(true)
            PerfMonService.endSizePreview(false)
        }
    }

    SearchLazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Space.m, end = Space.m, top = Space.m,
            bottom = LocalToolbarClearance.current + Space.l),
        verticalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        item("performance_recording") { PerfMonRecordingEntry(onRecording) }
        item("overlay") {
            val hardware = capabilities
            val rows = remember(context, saved, hardware, root) {
                PerfMonService.exampleRows(context, saved, hardware?.topology, hardware?.gpu,
                    hardware?.bus, hardware?.cpuTemperature == true, root == RootState.GRANTED,
                    hardware?.ufsHosts.orEmpty())
            }
            PerfMonCard {
                Column(Modifier.padding(start = Space.m, end = Space.m, bottom = Space.s),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(enabled, role = Role.Switch) { on ->
                            if (on && !AndroidSettings.canDrawOverlays(context)) {
                                permission.launch(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    "package:${context.packageName}".toUri()))
                            } else if (on) {
                                PerfMonService.start(context)
                            } else {
                                PerfMonService.stop(context)
                            }
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                    ) {
                        PerfMonTitle(R.string.perfmon_overlay_title, Modifier.weight(1f))
                        AppSwitch(checked = enabled, onCheckedChange = null)
                    }
                    val (dynamic, theme) = OverlayPalette.from(saved)
                    OverlayPreview(rows, width, height, opacity, dynamic, theme)
                    Text(stringResource(R.string.perfmon_overlay_preview), Modifier.padding(top = Space.xs),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val intervalLabel = stringResource(R.string.perfmon_interval_ms, refresh)
                    val actionWidth = overlaySettingActionWidth(intervalLabel)
                    RefreshInterval(intervalLabel, actionWidth, onClick = { intervalSheet = true })
                    OverlayTileRow(OverlayTile.PERF_MON, actionWidth)
                }
            }
        }
        item("components") {
            OverlayComponents(saved, capabilities, root == RootState.GRANTED, componentsExpanded,
                onExpand = { componentsExpanded = !componentsExpanded },
                onToggle = { pref ->
                    app.scope.launch(start = CoroutineStart.UNDISPATCHED) { app.settings.toggle(pref) }
                })
        }
        item("appearance") { OverlayAppearance(opacity, width, height) }
    }
    if (intervalSheet) {
        val resources = LocalResources.current
        ChoiceSheet(stringResource(R.string.refresh_interval), refreshIntervals, refresh,
            { resources.getString(R.string.perfmon_interval_ms, it) },
            { next ->
                app.scope.launch(start = CoroutineStart.UNDISPATCHED) { app.settings.set(Settings.refreshMs, next) }
                intervalSheet = false
            },
            { intervalSheet = false })
    }
}

@Composable
private fun PerfMonRecordingEntry(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
    ) {
        Row(Modifier.heightIn(min = 64.dp).padding(horizontal = Space.m, vertical = Space.s),
            horizontalArrangement = Arrangement.spacedBy(Space.m), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.MonitorHeart, null, Modifier.size(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                Text(stringResource(R.string.performance_recording), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.performance_recording_summary), style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(18.dp))
        }
    }
}

@Composable
private fun PerfMonCard(content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = searchCardColor(colors.surfaceContainer), contentColor = colors.onSurface, content = content)
}

@Composable
private fun PerfMonTitle(label: Int, modifier: Modifier = Modifier) {
    Text(stringResource(label), modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun OverlayPreview(
    rows: List<Pair<String, String>>, width: SliderState, height: SliderState, opacity: SliderState,
    dynamic: Boolean, theme: String,
) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(192.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.medium),
        contentAlignment = Alignment.Center,
    ) {
        val w = width.value.roundToInt()
        val h = height.value.roundToInt()
        val widthLimit = (maxWidth - Space.l).value.coerceAtLeast(1f)
        val heightLimit = (maxHeight - Space.s).value.coerceAtLeast(1f)
        val fill = maxOf(w / widthLimit, h / heightLimit)
        // Ease into the size limit so the preview keeps growing while preserving its aspect ratio.
        val headroom = .2f
        val overflow = (fill - (1f - headroom)).coerceAtLeast(0f)
        val fittedFill = 1f - headroom * headroom / (headroom + overflow)
        val scale = minOf(1f, fittedFill / fill)
        val target = Size(w * scale, h * scale)
        val dragging = width.isDragging || height.isDragging
        val size = animateValueAsState(target, Size.VectorConverter,
            if (dragging) snap() else MaterialTheme.motionScheme.fastSpatialSpec(), label = "Overlay size")
        key(dynamic, theme) {
            AndroidView(
                factory = { ctx ->
                    PerfMonService.OverlayView(ctx).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        setPalette(dynamic, theme)
                    }
                },
                modifier = Modifier.layout { measurable, constraints ->
                    val frame = if (dragging) target else size.value
                    val placeable = measurable.measure(Constraints.fixed(
                        constraints.constrainWidth(frame.width.dp.roundToPx()),
                        constraints.constrainHeight(frame.height.dp.roundToPx()),
                    ))
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                },
                update = {
                    it.perfMonBackgroundOpacity = PerfMonService.windowOpacity(opacity.value)
                    it.lines = rows
                },
            )
        }
    }
}

@Composable
private fun RefreshInterval(value: String, actionWidth: Dp, onClick: () -> Unit) {
    OverlaySettingRow(
        Icons.Rounded.Refresh,
        stringResource(R.string.refresh_interval),
        stringResource(R.string.perfmon_shared_interval),
        actionWidth,
        modifier = Modifier.searchDetail(R.string.refresh_interval),
    ) {
        OverlaySettingButton(actionWidth, onClick) {
            Text(value, softWrap = false)
            Spacer(Modifier.width(Space.xs))
            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(14.dp))
        }
    }
}

@Composable
private fun OverlayComponents(
    saved: Preferences, capabilities: OverlayCapabilities?, hasRoot: Boolean, expanded: Boolean,
    onExpand: () -> Unit, onToggle: (Pref<Boolean>) -> Unit,
) {
    val cpu = saved.value(Settings.perfmonCpus)
    val perCore = saved.value(Settings.perfmonFreq) || saved.value(Settings.perfmonLoad)
    val bus = capabilities?.bus
    val ufsAvailable = capabilities?.ufsHosts?.any { it.liveClockPaths.isNotEmpty() } == true
    val memoryHwComponents = buildList {
        if (capabilities == null) {
            add(OverlayComponent(Settings.perfmonBus, R.string.tab_ddr, Icons.Rounded.Layers))
        } else {
            if (bus?.hasPrimaryReading == true) {
                val label = if (bus.isVote) R.string.tab_ddr else bus.memoryTabLabel()
                add(OverlayComponent(Settings.perfmonBus, label, Icons.Rounded.Layers))
            }
            bus?.clocks.orEmpty().forEach { clock ->
                val (pref, label) = when (clock.domain) {
                    Bus.ClockDomain.LLCC -> Settings.perfmonLlcc to R.string.dashboard_llcc
                    Bus.ClockDomain.L3 -> Settings.perfmonL3 to R.string.dashboard_l3
                    Bus.ClockDomain.L3_1 -> Settings.perfmonL3Secondary to R.string.dashboard_l3_secondary
                    Bus.ClockDomain.INT -> Settings.perfmonIntBus to R.string.internal_bus_clock
                    Bus.ClockDomain.CCI -> Settings.perfmonCci to R.string.cci_clock
                }
                add(OverlayComponent(pref, label, Icons.Rounded.Layers))
            }
            if (ufsAvailable) {
                add(OverlayComponent(Settings.perfmonUfs, R.string.dashboard_ufs, Icons.Rounded.Storage))
            }
        }
    }
    val groups = buildList {
        add(OverlayComponentGroup(stringResource(R.string.cpu), listOf(
            listOf(
                OverlayComponent(Settings.perfmonCpus, R.string.comp_cpus, Icons.Rounded.Memory),
                OverlayComponent(Settings.perfmonClusters, R.string.perfmon_group_by_cluster, Icons.Rounded.Dashboard,
                    cpu && perCore && (capabilities?.topology?.clusters?.isNotEmpty() != false)),
            ),
            listOf(
                OverlayComponent(Settings.perfmonFreq, R.string.perfmon_frequency, Icons.Rounded.Timeline, cpu),
                OverlayComponent(Settings.perfmonLoad, R.string.perfmon_core_load, Icons.Rounded.GraphicEq, cpu),
                OverlayComponent(Settings.perfmonTemp, R.string.perfmon_cpu_temp, Icons.Rounded.Thermostat,
                    capabilities?.cpuTemperature != false),
            ),
        )))
        add(OverlayComponentGroup(stringResource(R.string.perfmon_graphics_memory), listOf(listOf(
            OverlayComponent(Settings.perfmonGpu, R.string.comp_gpu, Icons.Rounded.VideogameAsset,
                capabilities == null || capabilities.gpu != null),
            OverlayComponent(Settings.perfmonRam, R.string.comp_ram, Icons.Rounded.Memory),
        ))))
        if (memoryHwComponents.isNotEmpty()) {
            add(OverlayComponentGroup(stringResource(R.string.perfmon_memory_hw), memoryHwComponents.chunked(3)))
        }
        add(OverlayComponentGroup(stringResource(R.string.perfmon_battery_performance), listOf(listOf(
            OverlayComponent(Settings.perfmonBatteryTemp, R.string.perfmon_battery_temp, Icons.Rounded.Thermostat),
            OverlayComponent(Settings.perfmonPower, R.string.perfmon_power, Icons.Rounded.ElectricBolt),
            OverlayComponent(Settings.perfmonFps, R.string.comp_fps, Icons.Rounded.Speed, hasRoot),
        ))))
    }
    val count = groups.sumOf { group -> group.rows.sumOf { row -> row.count { it.available && saved.value(it.pref) } } }
    val expansion = stringResource(if (expanded) R.string.appearance_expanded else R.string.appearance_collapsed)
    val panelMotion = motion
    val rotation = animateFloatAsState(if (expanded) 180f else 0f,
        MaterialTheme.motionScheme.fastSpatialSpec(), label = "Components indicator")
    PerfMonCard {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .semantics { stateDescription = expansion }.clickable(role = Role.Button, onClick = onExpand)
                    .padding(horizontal = Space.m, vertical = Space.xs),
                horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically,
            ) {
                PerfMonTitle(R.string.perfmon_components, Modifier.weight(1f))
                Text(stringResource(R.string.perfmon_enabled_count, count), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp).graphicsLayer { rotationZ = rotation.value })
            }
            CapturedAnimatedVisibility(expanded, enter = panelMotion.enterExpand(Alignment.Top), exit = panelMotion.exitCollapse(Alignment.Top)) {
                Column(Modifier.padding(start = Space.m, end = Space.m, bottom = Space.m),
                    verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    groups.forEach { group ->
                        Column(verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                            Text(group.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            group.rows.forEach { row -> OverlayComponentRow(row, saved, onToggle) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayComponentRow(
    components: List<OverlayComponent>, saved: Preferences, onToggle: (Pref<Boolean>) -> Unit,
) {
    val style = MaterialTheme.typography.labelMedium
    val resources = LocalResources.current
    val measure = rememberTextMeasurer()
    val density = LocalDensity.current
    val spacing = ButtonGroupDefaults.ConnectedSpaceBetween
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val rows = remember(components, maxWidth, density, measure, style, spacing, resources) {
            // Reserve room for both icons so checking a button cannot change its text wrapping.
            val minWidths = components.map { component ->
                with(density) {
                    resources.getString(component.label).split(' ').maxOf { measure.measure(it, style, softWrap = false).size.width }.toDp() + 46.dp
                }
            }
            val result = mutableListOf<List<OverlayComponent>>()
            var start = 0
            while (start < components.size) {
                var end = components.size
                while (end > start + 1 &&
                    minWidths.subList(start, end).max() * (end - start) + spacing * (end - start - 1) > maxWidth
                ) {
                    end--
                }
                result.add(components.subList(start, end))
                start = end
            }
            result
        }
        Column(verticalArrangement = Arrangement.spacedBy(spacing)) {
            rows.forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    row.forEachIndexed { index, component ->
                        val shapes = when {
                            row.size == 1 -> ToggleButtonDefaults.shapesFor(ToggleButtonDefaults.MinHeight)
                            index == 0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            index == row.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        }
                        OverlayComponentButton(component, saved.value(component.pref),
                            shapes.copy(checkedShape = RoundedCornerShape(14.dp)),
                            Modifier.weight(1f).fillMaxHeight(), onToggle)
                    }
                }
            }
        }
    }
}

@Composable
private fun OverlayComponentButton(
    component: OverlayComponent, selected: Boolean, shapes: ToggleButtonShapes,
    modifier: Modifier, onToggle: (Pref<Boolean>) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val checked = component.available && selected
    val checkAlpha = animateFloatAsState(if (checked) 1f else 0f,
        MaterialTheme.motionScheme.fastEffectsSpec(), label = "Component check")
    ToggleButton(checked = checked, onCheckedChange = { onToggle(component.pref) }, modifier = modifier.searchDetail(component.label),
        enabled = component.available, shapes = shapes,
        colors = ToggleButtonDefaults.colors(
            containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant,
            checkedContainerColor = colors.secondaryContainer, checkedContentColor = colors.onSecondaryContainer,
        ),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = Space.xs)) {
        Icon(component.icon, null, Modifier.size(14.dp))
        Spacer(Modifier.width(Space.xs))
        Text(stringResource(component.label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.width(Space.xs))
        Icon(Icons.Rounded.Check, null, Modifier.size(12.dp).graphicsLayer { alpha = checkAlpha.value })
    }
}

private fun Preferences.overlaySize(pref: Pref<Int>): Float = (value(pref).takeIf { it > 0 } ?: pref.default).toFloat()

@Composable
private fun rememberPerfMonSlider(current: Float, range: ClosedFloatingPointRange<Float>): SliderState {
    val state = remember(range) { SliderState(current, trackRange = range) }
    SideEffect(state, current) {
        if (!state.isDragging) state.value = current
    }
    return state
}

@Composable
private fun OverlayAppearance(opacity: SliderState, width: SliderState, height: SliderState) {
    val app = graph
    val widthLabel = stringResource(R.string.width)
    val heightLabel = stringResource(R.string.height)
    val dpValue = stringResource(R.string.perfmon_dimension_dp, 600)
    val measure = rememberTextMeasurer()
    val style = MaterialTheme.typography.bodySmall
    val minDimensionWidth = with(LocalDensity.current) {
        (maxOf(measure.measure(widthLabel, style, softWrap = false).size.width,
            measure.measure(heightLabel, style, softWrap = false).size.width) +
            measure.measure(dpValue, style, softWrap = false).size.width).toDp() + Space.s
    }
    PerfMonCard {
        Column(Modifier.padding(start = Space.m, end = Space.m, bottom = Space.xs)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically) {
                PerfMonTitle(R.string.appearance, Modifier.weight(1f))
                TextButton(onClick = { app.scope.launch { app.settings.resetPerfMonAppearance() } },
                    contentPadding = PaddingValues(horizontal = Space.xs)) {
                    Text(stringResource(R.string.reset), style = MaterialTheme.typography.labelMedium)
                }
            }
            PerfMonSlider(stringResource(R.string.perfmon_opacity), opacity, Modifier.searchDetail(R.string.perfmon_opacity),
                format = { "${(it * 100).roundToInt()}%" }, onChange = PerfMonService::previewOpacity) { value ->
                app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        app.settings.set(Settings.perfmonOpacity, PerfMonService.windowOpacity(value))
                    } finally {
                        PerfMonService.endOpacityPreview(value)
                    }
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.l),
                    maxItemsInEachRow = if (maxWidth >= minDimensionWidth * 2 + Space.l) 2 else 1) {
                    OverlayDimension(widthLabel, width, horizontal = true, modifier = Modifier.weight(1f))
                    OverlayDimension(heightLabel, height, horizontal = false, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun OverlayDimension(label: String, state: SliderState, horizontal: Boolean, modifier: Modifier) {
    val app = graph
    val resources = LocalResources.current
    val pref = if (horizontal) Settings.perfmonWidthDp else Settings.perfmonHeightDp
    PerfMonSlider(label, state, modifier.searchDetail(if (horizontal) R.string.width else R.string.height),
        format = { resources.getString(R.string.perfmon_dimension_dp, it.roundToInt()) },
        onChange = { PerfMonService.previewSize(horizontal, it.roundToInt()) }) { value ->
        val dp = value.roundToInt()
        app.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                app.settings.set(pref, dp)
            } finally {
                PerfMonService.endSizePreview(horizontal, dp)
            }
        }
    }
}

@Composable
private fun PerfMonSlider(
    label: String, state: SliderState, modifier: Modifier = Modifier, format: (Float) -> String,
    onChange: (Float) -> Unit, onDone: (Float) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sliderColors = SliderDefaults.colors(thumbColor = colors.primary, activeTrackColor = colors.primary,
        inactiveTrackColor = colors.surfaceContainerHighest)
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            PerfMonSliderValue(state, format)
        }
        Slider(
            state = state,
            modifier = Modifier.fillMaxWidth().motionFrameRate(state.isDragging).semantics { contentDescription = label },
            colors = sliderColors,
            onValueChange = { state.value = it; onChange(it) },
            onValueChangeFinished = { onDone(state.value) },
            track = { SliderDefaults.Track(sliderState = it, colors = sliderColors, modifier = Modifier.height(12.dp),
                drawStopIndicator = null, thumbTrackGapSize = 0.dp) },
        )
    }
}

@Composable
private fun PerfMonSliderValue(state: SliderState, format: (Float) -> String) {
    val formatter by rememberUpdatedState(format)
    val value by remember(state, LocalConfiguration.current) {
        derivedStateOf(structuralEqualityPolicy()) { formatter(state.value) }
    }
    Text(value, softWrap = false, style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
