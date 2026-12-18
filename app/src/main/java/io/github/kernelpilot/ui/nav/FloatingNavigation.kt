package io.github.kernelpilot.ui.nav

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.ui.screens.LocalOpenAppUpdate
import io.github.kernelpilot.ui.theme.AppTheme
import io.github.kernelpilot.ui.theme.LocalPredictiveBack
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.motionFrameRate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class Destination(val route: Route, val label: Int, val icon: ImageVector)

// Three groups of four keep every row complete and every destination the same size.
private val destinationGroups = listOf(
    R.string.nav_group_overview to listOf(
        Destination(Dashboard, R.string.nav_dashboard, Icons.Rounded.Dashboard),
        Destination(LiveMonitor, R.string.live_monitor, Icons.Rounded.Monitor),
        Destination(BatteryMonitor, R.string.battery_monitor, Icons.Rounded.BatteryStd),
        Destination(KernelSettings, R.string.nav_kernel, Icons.Rounded.Memory),
    ),
    R.string.nav_group_kernel_tools to listOf(
        Destination(KernelModules, R.string.nav_kernel_modules, Icons.Rounded.Extension),
        Destination(Profiles, R.string.nav_profiles, Icons.AutoMirrored.Rounded.Label),
        Destination(Flasher, R.string.nav_flasher, Icons.Rounded.Bolt),
        Destination(Backups, R.string.nav_backups, Icons.Rounded.Backup),
    ),
    R.string.nav_group_utilities to listOf(
        Destination(ScriptsRoute, R.string.nav_scripts, Icons.Rounded.Terminal),
        Destination(PropsRoute, R.string.nav_props, Icons.Rounded.EditNote),
        Destination(SettingsRoute, R.string.nav_settings, Icons.Rounded.Settings),
        Destination(About, R.string.nav_about, Icons.Rounded.Info),
    ),
)

internal val destinations = destinationGroups.flatMap { it.second }
internal val menuLabels = destinations.associate { it.route to it.label }
internal val menuRoutes = menuLabels.keys
internal val floatingNavigationColor: Color
    @Composable get() = AppTheme.ext.floatingNavigationContainer
internal val toolbarHeight = 52.dp
internal val toolbarBottomMargin = Space.s
internal val toolbarClearance = toolbarHeight + toolbarBottomMargin + Space.xs
internal val updateButtonClearance = 56.dp + Space.s
private val NavigationElevation = 5.dp
private val LightNavigationElevation = 2.dp
private val LightNavigationAmbientShadow = Color.Black.copy(alpha = 0.32f)
private val LightNavigationSpotShadow = Color.Black.copy(alpha = 0.42f)
internal const val NavigationScrimAlpha = 0.36f

/** The floating surface's corner radius: the pill's when collapsed, slightly tighter as the menu. */
internal fun navigationCornerRadius(expansion: Float): Dp = toolbarHeight / 2 - 8.dp * expansion

internal enum class NavigationExpansion { Collapsed, Expanded }

/** Dock pill bounds queried on demand when a destination opens from or closes into the floating bar. */
internal class ToolbarAnchor {
    internal var node: Modifier.Node? = null

    fun bounds(): Rect? {
        val anchor = node?.takeIf { it.isAttached } ?: return null
        val coordinates = anchor.requireLayoutCoordinates()
        return if (coordinates.isAttached) coordinates.boundsInRoot().takeUnless { it.isEmpty } else null
    }
}

private data class ToolbarAnchorElement(val anchor: ToolbarAnchor) : ModifierNodeElement<ToolbarAnchorNode>() {
    override fun create() = ToolbarAnchorNode(anchor)

    override fun update(node: ToolbarAnchorNode) {
        node.anchor.node = null
        node.anchor = anchor
        if (node.isAttached) anchor.node = node
    }

    override fun InspectorInfo.inspectableProperties() { name = "toolbarAnchor" }
}

private class ToolbarAnchorNode(var anchor: ToolbarAnchor) : Modifier.Node() {
    override fun onAttach() { anchor.node = this }
    override fun onDetach() { anchor.node = null }
}

internal val AnchoredDraggableState<NavigationExpansion>.expansion: Float
    get() {
        val distance = -anchors.positionOf(NavigationExpansion.Expanded)
        val position = offset
        return if (distance > 0f && position.isFinite()) (-position / distance).coerceIn(0f, 1f) else 0f
    }

@Composable
internal fun FloatingNavigation(
    panel: AnchoredDraggableState<NavigationExpansion>,
    panelSpec: FiniteAnimationSpec<Float>,
    currentRoute: Route,
    activeDestination: Route?,
    modifier: Modifier = Modifier,
    maxMenuHeight: Dp,
    canGoBack: Boolean,
    canSearch: Boolean,
    updateAvailable: Boolean,
    onBack: () -> Unit,
    onDestination: (Route) -> Unit,
    toolbarAnchor: ToolbarAnchor,
) {
    val current = destinations.firstOrNull { it.route == currentRoute } ?: destinations.first()
    val settings = graph.settings
    val shortcutId by remember(settings) { settings.flow(Settings.floatingShortcut) }
        .collectAsStateWithLifecycle(graph.settingsSnapshot.value?.get(Settings.floatingShortcut.key) ?: Settings.floatingShortcut.default)
    val shortcut = remember(shortcutId) { floatingShortcut(shortcutId) }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val appearance = LocalThemeAppearance.current
    val reduced = LocalReducedMotion.current
    val predictiveBack = LocalPredictiveBack.current
    val visible = remember(panel) { computedStateOf { panel.expansion > 0f } }.value
    val moving by remember(panel) {
        computedStateOf { panel.isAnimationRunning || panel.expansion.let { it > 0f && it < 1f } }
    }
    val expanded = panel.targetValue == NavigationExpansion.Expanded
    // Expose destinations to accessibility once their touch targets are nearly in place.
    val menuReady = remember(panel) { computedStateOf { panel.expansion >= 0.92f } }.value
    val menuLabel = stringResource(R.string.open_navigation)
    val closeLabel = stringResource(R.string.close_navigation)
    val close: () -> Unit = { scope.launch { panel.animateTo(NavigationExpansion.Collapsed, panelSpec) } }
    val toggle: () -> Unit = {
        val next = if (panel.targetValue == NavigationExpansion.Expanded) NavigationExpansion.Collapsed else NavigationExpansion.Expanded
        scope.launch { panel.animateTo(next, panelSpec) }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(panel.settledValue) {
        if (panel.settledValue == NavigationExpansion.Collapsed) scroll.scrollTo(0)
    }
    val minimumFling = with(LocalDensity.current) { 125.dp.toPx() }
    val menuScroll = remember(panel, panelSpec, minimumFling) {
        object : NestedScrollConnection {
            private var dragging = false

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!dragging || source != NestedScrollSource.UserInput) return Offset.Zero
                return Offset(0f, panel.dispatchRawDelta(available.y))
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                val moved = panel.dispatchRawDelta(available.y)
                dragging = dragging || moved > 0f
                return Offset(0f, moved)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!dragging) return Velocity.Zero
                dragging = false
                val dismiss = available.y > minimumFling || (available.y >= -minimumFling && panel.expansion < 0.65f)
                panel.animateTo(if (dismiss) NavigationExpansion.Collapsed else NavigationExpansion.Expanded, panelSpec)
                return Velocity(0f, available.y)
            }
        }
    }
    val drag = Modifier.anchoredDraggable(
        panel, Orientation.Vertical,
        flingBehavior = AnchoredDraggableDefaults.flingBehavior(panel, animationSpec = panelSpec),
    )
    val focus = remember { FocusRequester() }
    LaunchedEffect(visible) { if (visible) focus.requestFocus() }
    val shape = remember(panel) {
        object : Shape {
            override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
                val radius = with(density) { navigationCornerRadius(panel.expansion).toPx() }
                    .coerceAtMost(minOf(size.width, size.height) / 2f)
                return Outline.Rounded(RoundRect(Rect(Offset.Zero, size), CornerRadius(radius)))
            }
        }
    }

    // safeDrawing also includes the IME, which would lift the dock above the keyboard.
    val dockInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        if (updateAvailable && !visible) {
            val openUpdate = LocalOpenAppUpdate.current
            Box(Modifier.windowInsetsPadding(dockInsets)
                .padding(start = Space.gutter, end = Space.gutter, bottom = toolbarHeight + toolbarBottomMargin + Space.s)
                .widthIn(max = 440.dp).fillMaxWidth()) {
                ExtendedFloatingActionButton(
                    onClick = { openUpdate(false) },
                    icon = { Icon(Icons.Rounded.SystemUpdate, null) },
                    text = { Text(stringResource(R.string.app_update_action)) },
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }
        if (visible) {
            val scrim = if (appearance == ThemeAppearance.Light) {
                val navigationBars = WindowInsets.navigationBars
                Modifier.drawWithCache {
                    val navTop = (size.height - navigationBars.getBottom(this)).coerceAtLeast(1f)
                    val fadeStart = (navTop - (toolbarBottomMargin + Space.m).toPx()).coerceAtLeast(0f)
                    // Blend content into the window before it is clipped at the system bar.
                    // This keeps the square ends of cards from showing around the menu corners.
                    val brush = Brush.verticalGradient(listOf(colors.surface.copy(alpha = 0f), colors.surface),
                        startY = fadeStart, endY = navTop)
                    onDrawBehind {
                        val expansion = panel.expansion
                        drawRect(brush, topLeft = Offset(0f, fadeStart), size = Size(size.width, size.height - fadeStart),
                            alpha = expansion)
                        drawRect(colors.scrim, alpha = expansion * NavigationScrimAlpha)
                    }
                }
            } else {
                Modifier.drawBehind { drawRect(colors.scrim, alpha = panel.expansion * NavigationScrimAlpha) }
            }
            Box(Modifier.matchParentSize().then(scrim)
                .clickable(indication = null, interactionSource = null, onClickLabel = closeLabel, onClick = close)
                .semantics { hideFromAccessibility() })
        }
        Box(Modifier.windowInsetsPadding(dockInsets)
            .padding(start = Space.gutter, end = Space.gutter, bottom = toolbarBottomMargin)) {
            Surface(
                modifier = Modifier.widthIn(max = 440.dp).fillMaxWidth()
                    .then(if (appearance == ThemeAppearance.Light) {
                        Modifier.shadow(LightNavigationElevation, shape, clip = false,
                            ambientColor = LightNavigationAmbientShadow, spotColor = LightNavigationSpotShadow)
                    } else Modifier)
                    .motionFrameRate(moving)
                    .then(if (visible) Modifier.focusProperties { onExit = { cancelFocusChange() } } else Modifier)
                    .focusGroup()
                    .semantics {
                        if (visible) paneTitle = menuLabel
                        isTraversalGroup = true
                    },
                shape = shape,
                color = floatingNavigationColor,
                contentColor = colors.onSurface,
                shadowElevation = if (appearance == ThemeAppearance.Dark) NavigationElevation else 0.dp,
            ) {
                Column {
                    // In reduced motion the dock uncovers rows at their final screen positions.
                    Layout(
                        content = {
                            Column(
                                Modifier.fillMaxWidth().heightIn(max = maxMenuHeight)
                                    .graphicsLayer {
                                        alpha = if (reduced) 1f else ((panel.expansion - 0.08f) / 0.62f).coerceIn(0f, 1f)
                                    }
                                    .then(if (menuReady) Modifier else Modifier.semantics { hideFromAccessibility() })
                            ) {
                                Box(Modifier.fillMaxWidth().height(Space.l).then(drag), contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(width = 28.dp, height = 3.dp)
                                        .background(colors.outline, RoundedCornerShape(50)))
                                }
                                DestinationGrid(
                                    currentRoute, menuReady, canSearch, onDestination,
                                    Modifier.fillMaxWidth().nestedScroll(menuScroll).verticalScroll(scroll)
                                        .selectableGroup().padding(start = Space.s, end = Space.s, bottom = Space.xs),
                                )
                            }
                        },
                        modifier = Modifier.clipToBounds(),
                    ) { measurables, constraints ->
                        val menu = measurables.single().measure(constraints.copy(minHeight = 0))
                        val distance = menu.height.toFloat()
                        if (distance > 0f && panel.anchors.positionOf(NavigationExpansion.Expanded) != -distance) {
                            panel.updateAnchors(DraggableAnchors {
                                NavigationExpansion.Collapsed at 0f
                                NavigationExpansion.Expanded at -distance
                            })
                        }
                        val revealed = (distance * panel.expansion).roundToInt()
                        layout(menu.width, revealed) {
                            if (revealed > 0) menu.placeRelative(0, if (reduced) revealed - menu.height else 0)
                        }
                    }
                    val actionWidth = 56.dp
                    Row(
                        Modifier.fillMaxWidth().height(toolbarHeight).then(drag)
                            .then(ToolbarAnchorElement(toolbarAnchor)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val backAvailable = visible || canGoBack
                        val backProgress = animateFloatAsState(
                            targetValue = if (backAvailable) 1f else 0f,
                            animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                            label = "Dock back availability",
                        )
                        DockButton(if (visible) close else onBack, Modifier.width(actionWidth).height(48.dp),
                            PaddingValues(0.dp), enabled = backAvailable) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                stringResource(if (visible) R.string.close_navigation else R.string.back),
                                Modifier.size(21.dp).graphicsLayer {
                                    val progress = backProgress.value.coerceIn(0f, 1f)
                                    alpha = lerp(0.38f, 1f, progress)
                                    val scale = if (reduced) 1f else lerp(0.90f, 1f, progress)
                                    scaleX = scale
                                    scaleY = scale
                                },
                                tint = colors.onSurface,
                            )
                        }
                        DockButton(toggle, Modifier.weight(1f).height(48.dp).focusRequester(focus),
                            PaddingValues(horizontal = Space.xs)) {
                            Icon(current.icon, null, Modifier.size(19.dp))
                            Text(stringResource(current.label), Modifier.weight(1f, fill = false).padding(horizontal = Space.s),
                                style = MaterialTheme.typography.labelLargeEmphasized, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Rounded.KeyboardArrowUp, if (expanded) closeLabel else menuLabel,
                                Modifier.size(20.dp).graphicsLayer {
                                    if (reduced) scaleY = 1f - 2f * panel.expansion
                                    else rotationZ = panel.expansion * 180f
                                })
                        }
                        val label = stringResource(R.string.open_shortcut, shortcut.label(LocalResources.current))
                        DockButton({ onDestination(shortcut.route) }, Modifier.width(actionWidth).height(48.dp),
                            PaddingValues(0.dp), enabled = shortcut.route != activeDestination) {
                            Icon(shortcut.icon, label, Modifier.size(21.dp))
                        }
                    }
                }
            }
        }
    }

    BackHandler(enabled = !predictiveBack && visible, onBack = close)
    var predicting by remember { mutableStateOf(false) }
    PredictiveBackHandler(enabled = predictiveBack && (visible || predicting)) { events ->
        predicting = true
        val restore = panel.targetValue
        try {
            val origin = panel.offset
            try {
                panel.anchoredDrag(dragPriority = MutatePriority.PreventUserInput) {
                    events.collect { event -> dragTo(origin * (1f - event.progress)) }
                }
            } catch (cancelled: CancellationException) {
                scope.launch { panel.animateTo(restore, panelSpec) }
                throw cancelled
            }
            // A new interaction can interrupt the settle after Back has already committed.
            panel.animateTo(NavigationExpansion.Collapsed, panelSpec)
        } finally {
            predicting = false
        }
    }
}

private object DestinationRow

@Composable
private fun DestinationGrid(
    currentRoute: Route,
    enabled: Boolean,
    canSearch: Boolean,
    onDestination: (Route) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tileColor = lerp(floatingNavigationColor, colors.onSurface, 0.06f)
    val searchContainer = if (canSearch) tileColor else colors.secondaryContainer
    val searchContent = if (canSearch) colors.onSurface else colors.onSecondaryContainer
    Layout(
        modifier = modifier,
        content = {
            destinationGroups.forEachIndexed { index, (label, group) ->
                Text(
                    stringResource(label),
                    Modifier.padding(start = Space.s, top = if (index == 0) 0.dp else Space.xs)
                        .semantics { heading() },
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                group.chunked(2).forEach { row ->
                    Row(Modifier.layoutId(DestinationRow), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        row.forEach { destination ->
                            DestinationItem(
                                destination, currentRoute == destination.route, enabled, tileColor,
                                onClick = { onDestination(destination.route) },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            FilledTonalButton(
                onClick = { onDestination(TweakSearch) },
                enabled = enabled && canSearch,
                modifier = Modifier.fillMaxWidth().padding(top = Space.s).heightIn(min = 52.dp),
                shape = MaterialTheme.shapes.large,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = searchContainer,
                    contentColor = searchContent,
                    disabledContainerColor = searchContainer,
                    disabledContentColor = searchContent,
                ),
            ) {
                Icon(Icons.Rounded.Search, null, Modifier.size(22.dp))
                Spacer(Modifier.width(Space.s))
                Text(stringResource(R.string.search_title), style = MaterialTheme.typography.titleSmall)
            }
        },
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        // Use the tallest wrapped label at the actual column width to size every row.
        val rowHeight = measurables.filter { it.layoutId == DestinationRow }.maxOf { it.minIntrinsicHeight(width) }
        val rowConstraints = constraints.copy(minHeight = rowHeight, maxHeight = rowHeight)
        val items = measurables.map { it.measure(if (it.layoutId == DestinationRow) rowConstraints else constraints) }
        val gap = Space.xs.roundToPx()
        layout(width, items.sumOf { it.height } + gap * (items.size - 1)) {
            var y = 0
            items.forEach { item ->
                item.placeRelative(0, y)
                y += item.height + gap
            }
        }
    }
}

@Composable
private fun DestinationItem(
    destination: Destination,
    selected: Boolean,
    enabled: Boolean,
    tileColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shapes = MaterialTheme.shapes
    val motion = MaterialTheme.motionScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press = animateFloatAsState(
        if (pressed) 1f else 0f, motion.fastSpatialSpec(), label = "Tile press",
    )
    val contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface
    val containerColor = if (selected) colors.secondaryContainer else tileColor
    val shape = remember(shapes, selected) {
        RoundedCornerShape(object : CornerSize {
            override fun toPx(shapeSize: Size, density: Density): Float {
                val resting = (if (selected) shapes.extraLarge else shapes.large).topStart.toPx(shapeSize, density)
                val pressedRadius = shapes.medium.topStart.toPx(shapeSize, density)
                return lerp(resting, pressedRadius, press.value.coerceIn(0f, 1f))
            }
        })
    }
    Row(
        modifier.heightIn(min = 48.dp).clip(shape)
            .drawBehind { drawRect(lerp(containerColor, contentColor, 0.04f * press.value.coerceIn(0f, 1f))) }
            .selectable(selected, enabled = enabled, role = Role.Tab, interactionSource = interaction, onClick = onClick)
            .padding(start = Space.m, end = Space.xs, top = Space.xxs, bottom = Space.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s),
    ) {
        Icon(destination.icon, null, Modifier.size(20.dp), tint = contentColor)
        Text(
            stringResource(destination.label), Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.labelLarge, color = contentColor,
        )
    }
}

@Composable
private fun DockButton(
    onClick: () -> Unit,
    modifier: Modifier,
    contentPadding: PaddingValues,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val reduced = LocalReducedMotion.current
    val scheme = MaterialTheme.motionScheme
    val press = animateFloatAsState(
        if (pressed) 1f else 0f,
        animationSpec = if (pressed) scheme.fastEffectsSpec() else scheme.defaultEffectsSpec(),
        label = "Dock press",
    )
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        FilledTonalButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            shapes = ButtonDefaults.shapes(shape = RectangleShape, pressedShape = RectangleShape),
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = Color.Transparent,
                contentColor = colors.onSurface,
                disabledContainerColor = Color.Transparent,
            ),
            interactionSource = interaction,
            contentPadding = contentPadding,
        ) {
            Row(
                Modifier.graphicsLayer {
                    val scale = if (reduced) 1f else 1f - 0.05f * press.value
                    scaleX = scale
                    scaleY = scale
                    alpha = 1f - 0.22f * press.value
                }.drawBehind {
                    if (focused) {
                        val half = 7.dp.toPx()
                        drawLine(colors.primary, Offset(center.x - half, size.height + 2.dp.toPx()),
                            Offset(center.x + half, size.height + 2.dp.toPx()), strokeWidth = 1.dp.toPx())
                    }
                },
                verticalAlignment = Alignment.CenterVertically,
                content = content,
            )
        }
    }
}
