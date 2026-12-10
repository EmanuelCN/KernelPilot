package io.github.kernelpilot.ui.nav

import kotlin.math.roundToInt
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.navigationevent.NavigationEventTransitionState
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.compose.runtime.key
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.Path
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.snapTo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import io.github.kernelpilot.graph
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.ui.components.LocalNav
import io.github.kernelpilot.ui.components.LocalSnackbar
import io.github.kernelpilot.ui.components.NavActions
import io.github.kernelpilot.ui.screens.AboutScreen
import io.github.kernelpilot.ui.screens.BackupsScreen
import io.github.kernelpilot.ui.screens.CreateBackupScreen
import io.github.kernelpilot.ui.screens.BatteryAppsScreen
import io.github.kernelpilot.ui.screens.BatteryDetailsDestination
import io.github.kernelpilot.ui.screens.BatteryMonitorScreen
import io.github.kernelpilot.ui.screens.BatteryPowerScreen
import io.github.kernelpilot.ui.screens.BatterySelection
import io.github.kernelpilot.ui.screens.BatterySessionsScreen
import io.github.kernelpilot.ui.screens.BatterySettingsDestination
import io.github.kernelpilot.ui.screens.BusControlScreen
import io.github.kernelpilot.ui.screens.CgroupsScreen
import io.github.kernelpilot.ui.screens.CoreControlScreen
import io.github.kernelpilot.ui.screens.DashboardScreen
import io.github.kernelpilot.ui.screens.EemTunablesScreen
import io.github.kernelpilot.ui.screens.FlasherScreen
import io.github.kernelpilot.ui.screens.FlashStorageScreen
import io.github.kernelpilot.ui.screens.GovernorParamsScreen
import io.github.kernelpilot.ui.screens.GovernorProfilesScreen
import io.github.kernelpilot.ui.screens.IoTunablesScreen
import io.github.kernelpilot.ui.screens.KernelConfigDocsScreen
import io.github.kernelpilot.ui.screens.KernelModulesScreen
import io.github.kernelpilot.ui.screens.KernelSettingsScreen
import io.github.kernelpilot.ui.screens.LiveMonitorScreen
import io.github.kernelpilot.ui.screens.ManualFlasherScreen
import io.github.kernelpilot.ui.screens.PerformanceComparisonScreen
import io.github.kernelpilot.ui.screens.PerformanceRecordingScreen
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.ui.screens.PerformanceResultScreen
import io.github.kernelpilot.ui.screens.PpmTunablesScreen
import io.github.kernelpilot.ui.screens.ProfileEditorScreen
import io.github.kernelpilot.ui.screens.ProfilesScreen
import io.github.kernelpilot.ui.screens.PropsScreen
import io.github.kernelpilot.ui.screens.SchedulerTunablesScreen
import io.github.kernelpilot.ui.screens.SchemaGeneratorScreen
import io.github.kernelpilot.ui.screens.ScriptEditorScreen
import io.github.kernelpilot.ui.screens.ScriptsScreen
import io.github.kernelpilot.ui.screens.SettingsScreen
import io.github.kernelpilot.ui.screens.TweakSearchScreen
import io.github.kernelpilot.ui.screens.TweakTargetScreen
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalSystemRemovesAnimations
import io.github.kernelpilot.ui.theme.Motion
import io.github.kernelpilot.ui.theme.motion
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.theme.navigationEasing
import io.github.kernelpilot.ui.theme.navigationPanelSpec
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Uses the shared app back stack for menu and screen shortcuts. */
val LocalNavigate = staticCompositionLocalOf<(Route) -> Unit> { {} }

private val topLevel = menuRoutes - LiveMonitor

/** True for primary destinations listed in the destination panel. */
fun isTopLevel(r: Route) = r in topLevel

internal val LocalSearchLanding = staticCompositionLocalOf<SearchLanding?> { null }

private fun NavKey.destination(): Route = when (this) {
    is ToolbarRoute -> route
    is SearchLanding -> route
    else -> this as Route
}

private fun Route?.isBatteryDestination() = when (this) {
    BatteryMonitor, BatteryApps, BatteryDetails, BatteryPower, BatterySessions, BatterySettings -> true
    else -> false
}

@Composable
internal fun AppShell(
    start: Route,
    overlayMenu: OverlayTile?,
    onOverlayMenuOpened: () -> Unit,
    homeMenu: ShortcutDestination?,
    onHomeMenuOpened: () -> Unit,
) {
    val initialStack = remember {
        when (overlayMenu) {
            OverlayTile.PERF_MON -> arrayOf<NavKey>(Dashboard, LiveMonitor)
            OverlayTile.RECORDING -> arrayOf<NavKey>(Dashboard, LiveMonitor, PerformanceRecording)
            null -> if (homeMenu != null) {
                listOfNotNull<NavKey>(Dashboard, homeMenu.parent, homeMenu.route.takeUnless { it == Dashboard }).toTypedArray()
            } else if (start == Dashboard) arrayOf<NavKey>(Dashboard) else arrayOf(Dashboard, start)
        }
    }
    val backStack = rememberNavBackStack(*initialStack)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val panel = remember { AnchoredDraggableState(NavigationExpansion.Collapsed) }
    val panelVisible by remember(panel) { derivedStateOf { panel.expansion > 0f } }
    val reduced = LocalReducedMotion.current
    val m = motion
    val panelSpec = navigationPanelSpec(LocalSystemRemovesAnimations.current)
    val closePanel: () -> Unit = { scope.launch { panel.animateTo(NavigationExpansion.Collapsed, panelSpec) } }
    val toolbarAnchor = remember { ToolbarAnchor() }
    val centerAnchor = remember { ToolbarAnchor() }
    val centerLayer = rememberGraphicsLayer()
    val openingLayer = rememberGraphicsLayer()
    val sourceLayer = rememberGraphicsLayer()
    val interrupted = remember { mutableStateOf<InterruptedFold?>(null) }
    val handoff = remember { mutableStateOf<ToolbarHandoff?>(null) }
    val dockBack = remember { mutableStateOf<NavKey?>(null) }
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density) > 0
    val navigationBlockers = remember { mutableIntStateOf(0) }
    val toolbarHiddenByModal = navigationBlockers.intValue > 0
    val hideFloatingNavigation = keyboard || toolbarHiddenByModal
    val appRelease by graph.appUpdates.release.collectAsStateWithLifecycle()
    val showUpdateButton by remember { graph.settings.flow(Settings.showAppUpdateButton) }
        .collectAsStateWithLifecycle(graph.settingsSnapshot.value?.get(Settings.showAppUpdateButton.key)
            ?: Settings.showAppUpdateButton.default)
    val updateAvailable = showUpdateButton && appRelease != null
    val systemNavBottom = WindowInsets.navigationBars.getBottom(density)
    // Keep the content behind a modal in place while the keyboard changes the activity insets.
    val clearance = if (keyboard && !toolbarHiddenByModal) 0.dp else toolbarClearance + with(density) { systemNavBottom.toDp() }
    LaunchedEffect(hideFloatingNavigation) {
        if (hideFloatingNavigation) panel.snapTo(NavigationExpansion.Collapsed)
    }

    val openingFromBar = remember { mutableStateOf<ToolbarRoute?>(null) }
    var returningFromCard by remember { mutableStateOf<NavKey?>(null) }
    val dashboardContainer = remember(backStack) {
        derivedStateOf {
            when (backStack.size) {
                1 -> returningFromCard
                2 -> backStack.last().takeUnless { it is ToolbarRoute || it == dockBack.value }
                else -> null
            }
        }
    }
    val dispatcher = LocalNavigationEventDispatcherOwner.current?.navigationEventDispatcher
    if (dispatcher != null && !hideFloatingNavigation && !panelVisible &&
        (handoff.value != null || interrupted.value?.previewing == true)) {
        LaunchedEffect(dispatcher) {
            dispatcher.transitionState.collect { event ->
                val preview = interrupted.value
                if (event is NavigationEventTransitionState.InProgress &&
                    event.direction == NavigationEventTransitionState.TRANSITIONING_BACK) {
                    val opening = handoff.value
                    var fold = preview
                    if (fold == null && opening != null && opening.key == backStack.lastOrNull() &&
                        opening.recorded && opening.lastBounds != null) {
                        val dock = toolbarAnchor.bounds() ?: return@collect
                        fold = InterruptedFold(opening, dock, previewing = true)
                        interrupted.value = fold
                        handoff.value = null
                    }
                    if (fold?.previewing == true) fold.gestureProgress = event.latestEvent.progress
                } else if (preview?.previewing == true) {
                    preview.previewing = false
                }
            }
        }
    }
    fun pop(fromDock: Boolean) {
        if (backStack.size > 1) {
            graph.prefetch.navigationChanged()
            val leaving = backStack.last()
            dockBack.value = leaving.takeIf { fromDock }
            interrupted.value = interrupted.value?.takeIf { it.opening.key == leaving } ?: handoff.value?.takeIf { it.key == leaving }?.let { opening ->
                toolbarAnchor.bounds()?.let { InterruptedFold(opening, it) }
            }
            handoff.value = null
            openingFromBar.value = null
            if (backStack.size == 2) returningFromCard = leaving.takeUnless { fromDock || it is ToolbarRoute }
            backStack.removeAt(backStack.lastIndex)
            if (!leaving.destination().isBatteryDestination() && backStack.last().destination().isBatteryDestination()) {
                BatterySelection.enter()
            }
        }
    }
    val goBack = { pop(fromDock = false) }
    fun open(route: Route, fromToolbar: Boolean) {
        interrupted.value = null
        dockBack.value = null
        val existing = backStack.indexOfFirst { it !is SearchLanding && it.destination() == route }
        val previous = backStack.lastOrNull()
        val keepThrough = when {
            existing >= 0 -> existing
            route in menuRoutes -> 0
            else -> backStack.lastIndex
        }
        if (existing != backStack.lastIndex) {
            graph.prefetch.navigationChanged()
            handoff.value = null
            openingFromBar.value = null
            if (fromToolbar && existing >= 0) dockBack.value = previous
            if (route == Dashboard) returningFromCard = previous?.takeUnless { fromToolbar || it is ToolbarRoute }
            while (backStack.lastIndex > keepThrough) backStack.removeAt(backStack.lastIndex)
            if (existing < 0) {
                val key = if (fromToolbar) ToolbarRoute(route) else route
                if (key is ToolbarRoute && !reduced && previous != null) {
                    centerAnchor.bounds()?.let { handoff.value = ToolbarHandoff(key, previous, it) }
                }
                openingFromBar.value = key as? ToolbarRoute
                backStack.add(key)
            }
        }
        if (!previous?.destination().isBatteryDestination() && route.isBatteryDestination()) BatterySelection.enter()
        if (panelVisible || panel.targetValue == NavigationExpansion.Expanded) {
            if (reduced || previous?.destination() == route) closePanel()
            // The handoff has captured the dock bounds. Close on selection so the incoming
            // transition cannot override a later request to reopen the panel.
            else scope.launch(start = CoroutineStart.UNDISPATCHED) { panel.snapTo(NavigationExpansion.Collapsed) }
        }
    }
    val navigate: (Route) -> Unit = { open(it, fromToolbar = false) }
    val openFromToolbar: (Route) -> Unit = { route -> open(route, fromToolbar = true) }
    LaunchedEffect(homeMenu) {
        if (homeMenu != null) {
            homeMenu.parent?.let { parent ->
                if (homeMenu.route != backStack.lastOrNull()?.destination() ||
                    parent != backStack.getOrNull(backStack.lastIndex - 1)?.destination()) navigate(parent)
            }
            navigate(homeMenu.route)
            onHomeMenuOpened()
        }
    }
    LaunchedEffect(overlayMenu) {
        when (overlayMenu) {
            OverlayTile.PERF_MON -> navigate(LiveMonitor)
            OverlayTile.RECORDING -> if (backStack.lastOrNull() != PerformanceRecording) {
                navigate(LiveMonitor)
                navigate(PerformanceRecording)
            }
            null -> Unit
        }
    }
    val showPerfMon = overlayMenu == OverlayTile.PERF_MON && backStack.lastOrNull()?.destination() == LiveMonitor
    val showRecordingSetup = overlayMenu == OverlayTile.RECORDING && backStack.lastOrNull() == PerformanceRecording
    val currentRoute = backStack.asReversed().firstNotNullOfOrNull {
        when (val route = it.destination()) {
            is KernelSection, CpuGpu, GpuControl, DisplayRefreshRate -> KernelSettings
            is LiveMonitorTab -> LiveMonitor
            in menuRoutes -> route
            else -> floatingShortcuts.firstOrNull { it.route == route }?.parent
        }
    } ?: Dashboard
    val nav = NavActions(goBack)
    val entries = entryProvider<NavKey> {
        entry<Dashboard>(metadata = mapOf(Motion.KIND to Motion.DASHBOARD)) { DashboardScreen() }
        entry<TweakSearch> {
            TweakSearchScreen { target ->
                if (backStack.lastOrNull()?.destination() == TweakSearch) {
                    graph.prefetch.navigationChanged()
                    openingFromBar.value = null
                    if (target.route.isBatteryDestination()) BatterySelection.enter()
                    backStack.add(target)
                }
            }
        }
        entry<TweakTarget> { TweakTargetScreen(it) }
        entry<Flasher> { FlasherScreen() }
        entry<Backups> { BackupsScreen() }
        entry<CreateBackup> { CreateBackupScreen() }
        entry<CpuGpu> { KernelSettingsScreen(initialTab = KernelPage.CPU) }
        entry<KernelSettings> { KernelSettingsScreen() }
        entry<KernelModules> { KernelModulesScreen() }
        entry<KernelSection>(metadata = containerTransition) {
            KernelSettingsScreen(Modifier.sharedContainer(it), initialTab = it.tab)
        }
        entry<EemTunables> { EemTunablesScreen() }
        entry<PpmTunables> { PpmTunablesScreen() }
        entry<SchedulerTunables> { SchedulerTunablesScreen(it.group) }
        entry<BusControl>(metadata = containerTransition) { BusControlScreen(Modifier.sharedContainer(it)) }
        entry<Profiles> { ProfilesScreen() }
        entry<ScriptsRoute> { ScriptsScreen() }
        entry<PropsRoute> { PropsScreen() }
        entry<SettingsRoute> { SettingsScreen() }
        entry<DisplayRefreshRate> { KernelSettingsScreen(initialTab = KernelPage.DISPLAY) }
        entry<About> { AboutScreen() }
        entry<LiveMonitor> {
            LiveMonitorScreen(onPerfMonOpened = onOverlayMenuOpened.takeIf { showPerfMon }) { navigate(PerformanceRecording) }
        }
        entry<LiveMonitorTab> { tab ->
            LiveMonitorScreen(shortcutTab = tab.tab) { navigate(PerformanceRecording) }
        }
        entry<PerformanceRecording> {
            PerformanceRecordingScreen(
                onResult = { navigate(PerformanceResult(it)) },
                onCompare = { first, second -> navigate(PerformanceComparison(first, second)) },
                onSetupOpened = onOverlayMenuOpened.takeIf { showRecordingSetup },
            )
        }
        entry<PerformanceResult> { PerformanceResultScreen(it.id) }
        entry<PerformanceComparison> { PerformanceComparisonScreen(it.baseline, it.other) }
        entry<BatteryMonitor>(metadata = containerTransition) { BatteryMonitorScreen(Modifier.sharedContainer(it)) }
        entry<BatteryApps> { BatteryAppsScreen() }
        entry<BatteryDetails> { BatteryDetailsDestination() }
        entry<BatteryPower> { BatteryPowerScreen() }
        entry<BatterySessions> { BatterySessionsScreen(onSelected = goBack) }
        entry<BatterySettings> { BatterySettingsDestination() }
        entry<GovernorParams> { GovernorParamsScreen(it.clusterKey) }
        entry<GovernorProfilesRoute> { GovernorProfilesScreen() }
        entry<CoreControl> { CoreControlScreen() }
        entry<CgroupsRoute> { CgroupsScreen() }
        entry<GpuControl> { KernelSettingsScreen(initialTab = KernelPage.GPU) }
        entry<IoTunables> { IoTunablesScreen(it.device) }
        entry<ManualFlasher> { ManualFlasherScreen() }
        entry<KernelConfigDocs> { KernelConfigDocsScreen() }
        entry<SchemaGenerator> { SchemaGeneratorScreen() }
        entry<FlashStorage> { FlashStorageScreen() }
        entry<ScriptEditor> { ScriptEditorScreen(it.name) }
        entry<ProfileEditor> { ProfileEditorScreen(it.name) }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scene = Modifier.drawWithContent {
            // Keep readings clear of the system navigation controls.
            clipRect(bottom = (size.height - systemNavBottom).coerceAtLeast(0f)) { this@drawWithContent.drawContent() }
        }
        SharedTransitionLayout(Modifier.fillMaxSize().then(scene)) {
            CompositionLocalProvider(
                LocalNav provides nav,
                LocalSnackbar provides snackbar,
                LocalNavigate provides navigate,
                LocalSharedScope provides this,
                LocalDashboardContainer provides dashboardContainer,
                LocalToolbarClearance provides if (updateAvailable && !hideFloatingNavigation) {
                    clearance + updateButtonClearance
                } else clearance,
                LocalFloatingNavigationBlockers provides navigationBlockers,
            ) {
                NavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize()
                        .then(if (panelVisible) Modifier.semantics { hideFromAccessibility() } else Modifier),
                    onBack = goBack,
                    entryDecorators = listOf(
                        rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator(),
                        rememberTransitionInputDecorator(
                            backStack, toolbarAnchor, openingFromBar, dockBack, reduced, panel, handoff, centerLayer, openingLayer, sourceLayer, interrupted,
                        ),
                    ),
                    transitionSpec = {
                        when {
                            targetState.metadata[Motion.KIND] == Motion.TOOLBAR -> m.dock()
                            targetState.metadata[Motion.KIND] == Motion.CONTAINER -> m.containerFade()
                            else -> if (backStack.lastOrNull()?.destination() in topLevel) m.fadeThrough() else m.forward()
                        }
                    },
                    popTransitionSpec = {
                        when {
                            initialState.metadata[Motion.KIND] == Motion.TOOLBAR ||
                                initialState.metadata[ToolbarEntryIdentity] == dockBack.value -> if (reduced) m.dock(returning = true) else
                                ContentTransform(EnterTransition.None, ExitTransition.KeepUntilTransitionsFinished, targetContentZIndex = -1f)
                            initialState.metadata[Motion.KIND] == Motion.CONTAINER -> m.containerFade(returning = true)
                            else -> m.back(keepIncomingStationary = targetState.metadata[Motion.KIND] == Motion.DASHBOARD)
                        }
                    },
                    predictivePopTransitionSpec = { edge ->
                        when {
                            initialState.metadata[Motion.KIND] == Motion.TOOLBAR -> if (reduced) m.dock(returning = true) else
                                ContentTransform(EnterTransition.None, ExitTransition.KeepUntilTransitionsFinished, targetContentZIndex = -1f)
                            initialState.metadata[Motion.KIND] == Motion.CONTAINER -> m.containerFade(returning = true)
                            else -> m.predictiveBack(edge, keepIncomingStationary = targetState.metadata[Motion.KIND] == Motion.DASHBOARD)
                        }
                    },
                    entryProvider = { key ->
                        val entry = if (key is ToolbarRoute) {
                            NavEntry<NavKey>(key, metadata = mapOf(Motion.KIND to Motion.TOOLBAR)) {
                                entries(key.route).Content()
                            }
                        } else if (key is SearchLanding) {
                            NavEntry<NavKey>(key) {
                                CompositionLocalProvider(LocalSearchLanding provides key) {
                                    entries(key.route).Content()
                                }
                            }
                        } else entries(key)
                        NavEntry(key, entry.contentKey, entry.metadata + (ToolbarEntryIdentity to key)) { entry.Content() }
                    },
                )
            }
        }
        interrupted.value?.let { closing ->
            key(closing) {
                val finish = remember { Animatable(0f) }
                val restore = remember { Animatable(0f) }
                val committed = closing.opening.key !in backStack
                val previewing = closing.previewing && !committed
                val returnTo = if (committed) backStack.lastOrNull() else backStack.getOrNull(backStack.lastIndex - 1)
                LaunchedEffect(previewing, committed) {
                    if (!previewing) {
                        if (committed) finish.animateTo(1f, dockFoldSpec)
                        else restore.animateTo(1f, dockFoldSpec)
                        if (interrupted.value === closing) interrupted.value = null
                    }
                }
                val start = closing.start
                if (start != null && closing.opening.recorded) {
                    Box(Modifier.fillMaxSize().then(scene).motionFrameRate(true)
                        .drawBehind {
                            if (closing.fromGesture && closing.opening.source == returnTo && closing.opening.sourceRecorded) drawLayer(sourceLayer)
                        }
                        .dockFold(closing.dock, start, restore = { restore.value }) {
                            val held = closing.gestureProgress * (1f - restore.value)
                            held + (1f - held) * finish.value
                        }
                        .drawBehind { drawLayer(openingLayer) })
                }
            }
        }
        if (!hideFloatingNavigation) {
            FloatingNavigation(
                panel = panel,
                panelSpec = panelSpec,
                currentRoute = currentRoute,
                activeDestination = backStack.lastOrNull()?.destination(),
                modifier = Modifier.fillMaxSize(),
                maxMenuHeight = (maxHeight * 0.74f - clearance).coerceAtLeast(64.dp),
                canGoBack = backStack.size > 1,
                canSearch = backStack.lastOrNull()?.destination() != TweakSearch,
                updateAvailable = updateAvailable,
                onBack = { pop(fromDock = true) },
                onDestination = openFromToolbar,
                toolbarAnchor = toolbarAnchor,
                centerAnchor = centerAnchor,
                centerLayer = centerLayer,
            )
        }
    }
}

private const val ToolbarEntryIdentity = "kp.toolbarEntryIdentity"
internal val LocalToolbarClearance = staticCompositionLocalOf { 0.dp }
private val LocalFloatingNavigationBlockers = staticCompositionLocalOf<MutableIntState?> { null }

/** Keeps the activity toolbar out of a modal window's keyboard transition. */
@Composable
internal fun HideFloatingNavigation() {
    val blockers = LocalFloatingNavigationBlockers.current ?: return
    DisposableEffect(blockers) {
        blockers.intValue++
        onDispose { blockers.intValue-- }
    }
}

private val containerTransition = mapOf(Motion.KIND to Motion.CONTAINER)
private val LocalSharedScope = staticCompositionLocalOf<SharedTransitionScope?> { null }
private val LocalDashboardContainer = staticCompositionLocalOf<State<NavKey?>?> { null }

@Composable
private fun rememberTransitionInputDecorator(
    backStack: List<NavKey>,
    pill: ToolbarAnchor,
    openingFromBar: State<ToolbarRoute?>,
    dockBack: State<NavKey?>,
    reduced: Boolean,
    panel: AnchoredDraggableState<NavigationExpansion>,
    handoff: MutableState<ToolbarHandoff?>,
    centerLayer: GraphicsLayer,
    openingLayer: GraphicsLayer,
    sourceLayer: GraphicsLayer,
    interrupted: State<InterruptedFold?>,
): NavEntryDecorator<NavKey> = remember(backStack, pill, openingFromBar, dockBack, reduced, panel, handoff, centerLayer, openingLayer, sourceLayer, interrupted) {
    NavEntryDecorator { entry ->
        val visibility = LocalNavAnimatedContentScope.current
        val transition = visibility.transition
        val entryKey = entry.metadata[ToolbarEntryIdentity] as NavKey
        val moving = transition.isSeeking || transition.isRunning || transition.currentState != transition.targetState
        val route = entryKey.destination()
        val settled = when (route) {
            is KernelSection, KernelSettings, CpuGpu, GpuControl, BusControl, DisplayRefreshRate, is TweakTarget -> {
                val shared = LocalSharedScope.current
                remember(transition, entryKey, shared) {
                    derivedStateOf {
                        entryKey == backStack.lastOrNull() && transition.currentState == EnterExitState.Visible &&
                            transition.targetState == EnterExitState.Visible && !transition.isSeeking && !transition.isRunning &&
                            shared?.isTransitionActive != true && panel.targetValue == NavigationExpansion.Collapsed &&
                            panel.expansion == 0f
                    }
                }
            }
            else -> null
        }
        val opening = handoff.value
        val target = opening?.takeIf { it.key == entryKey }
        val shared = LocalSharedScope.current
        if (target != null && transition.currentState == EnterExitState.Visible && transition.targetState == EnterExitState.Visible &&
            !moving && shared?.isTransitionActive != true) {
            SideEffect {
                if (handoff.value === target) handoff.value = null
            }
        }
        val throughDock = !reduced && (entryKey is ToolbarRoute || dockBack.value == entryKey)
        val fold = if (throughDock && moving) {
            val role = toolbarRole(entryKey, transition.targetState == EnterExitState.Visible, openingFromBar.value, backStack)
            if (returnsThroughToolbar(role, transition.currentState, moving)) {
                Modifier.foldIntoDock(transition, pill)
            } else Modifier
        } else Modifier
        Box(Modifier.fillMaxSize().motionFrameRate(moving)
            .then(if (entryKey == backStack.lastOrNull()) Modifier else Modifier.semantics { hideFromAccessibility() })
            .pointerInput(entryKey, backStack) {
            awaitEachGesture {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    // A canceled predictive gesture does not change the owner of input.
                    if (entryKey != backStack.lastOrNull()) event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }.then(when {
            opening?.source == entryKey -> Modifier.drawWithContent {
                sourceLayer.record { this@drawWithContent.drawContent() }
                opening.sourceRecorded = true
                drawLayer(sourceLayer)
            }
            interrupted.value?.opening?.key == entryKey -> Modifier.drawWithContent { }
            target != null -> Modifier.toolbarSharedBounds(target, visibility, capture = true).drawWithContent {
                openingLayer.record { this@drawWithContent.drawContent() }
                target.recorded = true
                drawLayer(openingLayer)
            }
            else -> fold
        }), propagateMinConstraints = true) {
            if (settled == null) entry.Content()
            else CompositionLocalProvider(LocalMenuSettled provides settled) { entry.Content() }
            if (opening?.source == entryKey) ToolbarSharedSource(Modifier.matchParentSize(), opening, visibility, centerLayer)
        }
    }
}

@Composable
fun Modifier.sharedContainer(route: Route, dashboardCard: Boolean = false): Modifier {
    if (LocalReducedMotion.current) return this
    val shared = LocalSharedScope.current ?: return this
    val dashboardContainer = LocalDashboardContainer.current
    val content = LocalNavAnimatedContentScope.current
    // A dock return reveals Dashboard as a single screen. Wait until it is visible
    // before registering individual cards for their next shared-element opening.
    if (dashboardCard && content.transition.currentState == EnterExitState.PreEnter &&
        dashboardContainer?.value == null) return this
    val anchor = if (dashboardCard) {
        var visible by remember(route) { mutableStateOf(false) }
        val visibility = onVisibilityChanged(minFractionVisible = 0.001f) { visible = it }
        // Keep a participating card attached when its entry is being drawn in the overlay.
        if (!visible && !(dashboardContainer?.value == route && shared.isTransitionActive)) return visibility
        visibility
    } else this
    val bounds = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    return with(shared) {
        val config = remember(route, dashboardContainer) {
            object : SharedTransitionScope.SharedContentConfig {
                // A predictive pop can begin before the stack changes. The direct Dashboard
                // child is already eligible, and remains eligible while the pop settles.
                override val SharedTransitionScope.SharedContentState.isEnabled: Boolean
                    get() = dashboardContainer?.value == route
            }
        }
        val state = rememberSharedContentState(route, config)
        anchor.sharedBounds(state, content, boundsTransform = { _, _ -> bounds })
    }
}

private class ToolbarHandoff(val key: ToolbarRoute, val source: NavKey, val center: Rect) {
    // Sampled in the shared overlay draw pass and consumed only when Back interrupts it.
    var lastBounds: Rect? = null
    var recorded = false
    var sourceRecorded = false
}

private class InterruptedFold(val opening: ToolbarHandoff, val dock: Rect, previewing: Boolean = false) {
    val fromGesture = previewing
    val start = opening.lastBounds
    var previewing by mutableStateOf(previewing)
    var gestureProgress by mutableFloatStateOf(0f)
}

@Composable
private fun Modifier.toolbarSharedBounds(handoff: ToolbarHandoff, scope: AnimatedVisibilityScope, capture: Boolean = false): Modifier {
    val shared = LocalSharedScope.current ?: return this
    val bounds = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    return with(shared) {
        val state = rememberSharedContentState(handoff)
        if (capture) {
            val captureBounds = remember(handoff) {
                object : SharedTransitionScope.OverlayClip {
                    override fun getClipPath(sharedContentState: SharedTransitionScope.SharedContentState,
                        bounds: Rect, layoutDirection: LayoutDirection, density: Density): Path? {
                        handoff.lastBounds = bounds
                        return sharedContentState.parentSharedContentState?.clipPathInOverlay
                    }
                }
            }
            this@toolbarSharedBounds.sharedBounds(state, scope, boundsTransform = { _, _ -> bounds },
                clipInOverlayDuringTransition = captureBounds)
        } else this@toolbarSharedBounds.sharedBounds(state, scope, boundsTransform = { _, _ -> bounds })
    }
}

@Composable
private fun ToolbarSharedSource(
    modifier: Modifier,
    handoff: ToolbarHandoff,
    scope: AnimatedVisibilityScope,
    centerButton: GraphicsLayer,
) {
    val bounds = handoff.center
    val color = floatingNavigationColor
    Layout(
        modifier = modifier,
        content = {
            Box(Modifier.toolbarSharedBounds(handoff, scope).drawBehind {
                drawRoundRect(color, cornerRadius = CornerRadius(size.height / 2f))
                drawLayer(centerButton)
            })
        },
    ) { measurables, constraints ->
        val origin = measurables.single().measure(Constraints.fixed(bounds.width.roundToInt(), bounds.height.roundToInt()))
        layout(constraints.maxWidth, constraints.maxHeight) {
            origin.place(bounds.left.roundToInt(), bounds.top.roundToInt())
        }
    }
}

/** What moves a toolbar entry's surface during its own navigation transition. */
internal enum class ToolbarRole {
    /** The toolbar navigation that opened it: the entry uses the forward side slide. */
    Opening,
    /** It is being popped (or a back gesture previews that): the surface folds back into the dock. */
    Closing,
    /** A child screen or another toolbar destination covers it: the surface stays where it is. */
    Held,
    /** Any other arrival, such as returning from a child: the entry is simply full size. */
    Settled,
}

internal fun toolbarRole(key: NavKey, entering: Boolean, handoff: NavKey?, backStack: List<NavKey>): ToolbarRole = when {
    // Decided by the stack, not the entry's transition, whose target trails a pop by a frame or two.
    key !in backStack -> if (handoff == null || handoff == key) ToolbarRole.Closing else ToolbarRole.Held
    entering -> if (handoff == key) ToolbarRole.Opening else ToolbarRole.Settled
    // A back gesture previews the pop while the entry is still on top of the stack; the entry's own
    // finished opening may still be the latest toolbar navigation.
    (handoff == null || handoff == key) && key == backStack.lastOrNull() -> ToolbarRole.Closing
    else -> ToolbarRole.Held
}

internal fun returnsThroughToolbar(role: ToolbarRole, current: EnterExitState, inMotion: Boolean): Boolean =
    role == ToolbarRole.Closing || (role == ToolbarRole.Settled && inMotion && current == EnterExitState.Visible)

/** Interpolate the visible surface in window coordinates without resizing the screen's layout. */
internal fun toolbarReturnOutline(dock: Rect, viewport: Size, fraction: Float): RoundRect {
    val rect = androidx.compose.ui.geometry.lerp(Rect(Offset.Zero, viewport), dock, fraction)
    return RoundRect(rect, CornerRadius(dock.height / 2f * fraction))
}

private val dockFoldSpec = tween<Float>(durationMillis = 320, easing = navigationEasing)

private class DockClip(val height: Float, val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(Rect(0f, 0f, size.width, height), CornerRadius(radius)))
}

@Composable
private fun Modifier.foldIntoDock(transition: Transition<EnterExitState>, anchor: ToolbarAnchor): Modifier {
    val dock = remember(anchor) { anchor.bounds() } ?: return this
    val fold = transition.animateFloat(transitionSpec = { dockFoldSpec }, label = "Fold into dock") {
        if (it == EnterExitState.Visible) 0f else 1f
    }
    return dockFold(dock, start = null) { fold.value }
}

@Composable
private fun Modifier.dockFold(dock: Rect, start: Rect?, restore: () -> Float = { 0f }, progress: () -> Float): Modifier {
    val dockColor = floatingNavigationColor
    return graphicsLayer {
        val t = progress()
        val outline = if (start == null) toolbarReturnOutline(dock, size, t) else {
            val origin = androidx.compose.ui.geometry.lerp(start, Rect(Offset.Zero, size), restore())
            RoundRect(androidx.compose.ui.geometry.lerp(origin, dock, t), CornerRadius(dock.height / 2f * t))
        }
        val scale = outline.width / size.width
        transformOrigin = TransformOrigin(0f, 0f)
        scaleX = scale
        scaleY = scale
        translationX = outline.left
        translationY = outline.top
        shape = DockClip(outline.height / scale, outline.topLeftCornerRadius.x / scale)
        clip = true
    }.drawWithContent {
        // Tint over the recorded screen. Animating its alpha would require a full-screen buffer.
        val tint = (progress() * 1.5f).coerceIn(0f, 1f)
        if (tint < 1f) drawContent()
        if (tint > 0f) drawRect(dockColor, alpha = tint)
    }.graphicsLayer()
}
