package io.github.kernelpilot.ui.nav

import androidx.activity.compose.BackHandler
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.background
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
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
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
import io.github.kernelpilot.R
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
import io.github.kernelpilot.ui.screens.ChargingSettingsScreen
import io.github.kernelpilot.ui.screens.MonitorSetupPrompt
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
import io.github.kernelpilot.ui.theme.LocalPredictiveBack
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalSystemRemovesAnimations
import io.github.kernelpilot.ui.theme.Motion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.cardContentEnterSpec
import io.github.kernelpilot.ui.theme.cardContentExitSpec
import io.github.kernelpilot.ui.theme.containerBoundsSpec
import io.github.kernelpilot.ui.theme.containerEnterFade
import io.github.kernelpilot.ui.theme.containerExitFade
import io.github.kernelpilot.ui.theme.dockMorphSpec
import io.github.kernelpilot.ui.theme.motion
import io.github.kernelpilot.ui.theme.motionFrameRate
import io.github.kernelpilot.ui.theme.navigationPanelSpec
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
    BatteryMonitor, BatteryApps, BatteryDetails, BatteryPower, ChargingSettings, BatterySessions, BatterySettings -> true
    else -> false
}

@Composable
internal fun AppShell(
    start: Route,
    overlayMenu: OverlayTile?,
    onOverlayMenuOpened: () -> Unit,
    homeMenu: ShortcutDestination?,
    onHomeMenuOpened: () -> Unit,
    openBootSettings: Boolean,
    onBootSettingsOpened: () -> Unit,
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
    val panelVisible by remember(panel) { computedStateOf { panel.expansion > 0f } }
    val m = motion
    val panelSpec = navigationPanelSpec(LocalSystemRemovesAnimations.current)
    val closePanel: () -> Unit = { scope.launch { panel.animateTo(NavigationExpansion.Collapsed, panelSpec) } }
    val toolbarAnchor = remember { ToolbarAnchor() }
    val openingFromBar = remember { mutableStateOf<ToolbarRoute?>(null) }
    val dockBack = remember { mutableStateOf<NavKey?>(null) }
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val keyboard = remember(ime, density) { computedStateOf { ime.getBottom(density) > 0 } }.value
    val navigationBlockers = remember { mutableIntStateOf(0) }
    // The IME covers the dock. Keep it composed at its normal window position throughout.
    val hideFloatingNavigation = navigationBlockers.intValue > 0
    val appRelease by graph.appUpdates.release.collectAsStateWithLifecycle()
    val showUpdateButton by remember { graph.settings.flow(Settings.showAppUpdateButton) }
        .collectAsStateWithLifecycle(graph.settingsSnapshot.value?.get(Settings.showAppUpdateButton.key)
            ?: Settings.showAppUpdateButton.default)
    val updateAvailable = showUpdateButton && appRelease != null
    val systemNavBottom = WindowInsets.navigationBars.getBottom(density)
    // Keep the content behind a modal in place while the keyboard changes the activity insets.
    val clearance = if (keyboard && !hideFloatingNavigation) 0.dp else toolbarClearance + with(density) { systemNavBottom.toDp() }
    LaunchedEffect(keyboard, hideFloatingNavigation) {
        if (keyboard || hideFloatingNavigation) panel.snapTo(NavigationExpansion.Collapsed)
    }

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
    fun pop(fromDock: Boolean) {
        if (backStack.size > 1) {
            graph.prefetch.navigationChanged()
            val leaving = backStack.last()
            dockBack.value = leaving.takeIf { fromDock }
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
            openingFromBar.value = null
            if (fromToolbar && existing >= 0) dockBack.value = previous
            if (route == Dashboard) returningFromCard = previous?.takeUnless { fromToolbar || it is ToolbarRoute }
            while (backStack.lastIndex > keepThrough) backStack.removeAt(backStack.lastIndex)
            if (existing < 0) {
                val key = if (fromToolbar) ToolbarRoute(route) else route
                openingFromBar.value = key as? ToolbarRoute
                backStack.add(key)
            }
        }
        if (!previous?.destination().isBatteryDestination() && route.isBatteryDestination()) BatterySelection.enter()
        if (panelVisible || panel.targetValue == NavigationExpansion.Expanded) closePanel()
    }
    val navigate: (Route) -> Unit = { open(it, fromToolbar = false) }
    val openFromToolbar: (Route) -> Unit = { route -> open(route, fromToolbar = true) }
    LaunchedEffect(openBootSettings) {
        if (openBootSettings) {
            navigate(Dashboard)
            backStack.add(SearchLanding(SettingsRoute, anchor = "h_res_${R.string.apply_on_boot}"))
            onBootSettingsOpened()
        }
    }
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
    val destination = backStack.lastOrNull()?.destination()
    if (destination.isBatteryDestination() || destination == SettingsRoute) {
        MonitorSetupPrompt(temperatureOnly = destination == SettingsRoute)
    }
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
        entry<ChargingSettings> { ChargingSettingsScreen() }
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
                LocalToolbarClearance provides if (updateAvailable && !hideFloatingNavigation && !keyboard) {
                    clearance + updateButtonClearance
                } else clearance,
                LocalFloatingNavigationBlockers provides navigationBlockers,
            ) {
                val saveableDecorator = rememberSaveableStateHolderNavEntryDecorator<NavKey>()
                val viewModelDecorator = rememberViewModelStoreNavEntryDecorator<NavKey>()
                val transitionDecorator = rememberTransitionInputDecorator(
                    backStack, toolbarAnchor, openingFromBar, dockBack, panel, goBack,
                )
                val entryDecorators = remember(saveableDecorator, viewModelDecorator, transitionDecorator) {
                    listOf(saveableDecorator, viewModelDecorator, transitionDecorator)
                }
                NavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize()
                        .then(if (panelVisible) Modifier.semantics { hideFromAccessibility() } else Modifier),
                    onBack = goBack,
                    entryDecorators = entryDecorators,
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
                                initialState.metadata[ToolbarEntryIdentity] == dockBack.value -> m.dock(returning = true)
                            initialState.metadata[Motion.KIND] == Motion.CONTAINER -> m.containerFade(returning = true)
                            else -> m.back(keepIncomingStationary = targetState.metadata[Motion.KIND] == Motion.DASHBOARD)
                        }
                    },
                    predictivePopTransitionSpec = { edge ->
                        when {
                            initialState.metadata[Motion.KIND] == Motion.TOOLBAR -> m.dock(returning = true)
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
    panel: AnchoredDraggableState<NavigationExpansion>,
    onBack: () -> Unit,
): NavEntryDecorator<NavKey> {
    val currentOnBack = rememberUpdatedState(onBack)
    return remember(backStack, pill, openingFromBar, dockBack, panel) {
        NavEntryDecorator { entry ->
            val visibility = LocalNavAnimatedContentScope.current
            val transition = visibility.transition
            val entryKey = entry.metadata[ToolbarEntryIdentity] as NavKey
            val reduced = LocalReducedMotion.current
            val predictiveBack = LocalPredictiveBack.current
            // Intercept before NavDisplay's predictive callback when predictive back is disabled,
            // while keeping inner screen BackHandlers (registered inside entry.Content()) above us.
            BackHandler(
                enabled = !predictiveBack && entryKey == backStack.lastOrNull() && backStack.size > 1,
                onBack = { currentOnBack.value() },
            )
            val shared = LocalSharedScope.current
            // Predictive back can move between visibility states without a running frame clock.
            val moving = transition.isRunning || transition.currentState != transition.targetState
            val route = entryKey.destination()
            val settled = when (route) {
                is KernelSection, KernelSettings, CpuGpu, GpuControl, BusControl, DisplayRefreshRate, is TweakTarget -> {
                    remember(transition, entryKey, shared) {
                        derivedStateOf {
                            entryKey == backStack.lastOrNull() && transition.currentState == EnterExitState.Visible &&
                                transition.targetState == EnterExitState.Visible && !transition.isRunning &&
                                shared?.isTransitionActive != true && panel.targetValue == NavigationExpansion.Collapsed &&
                                panel.expansion == 0f
                        }
                    }
                }
                else -> null
            }
            val throughDock = !reduced && (entryKey is ToolbarRoute || dockBack.value == entryKey)
            val dockModifier = if (throughDock && moving) {
                val role = toolbarRole(entryKey, transition.targetState == EnterExitState.Visible, openingFromBar.value, backStack)
                if (role == ToolbarRole.Opening || returnsThroughToolbar(role, transition.currentState, moving)) {
                    Modifier.dockMorph(transition, pill)
                } else Modifier
            } else Modifier
            val surfaceBackground = if (entry.metadata[Motion.KIND] == Motion.CONTAINER) Modifier
            else Modifier.background(MaterialTheme.colorScheme.surface)
            Box(Modifier.fillMaxSize().motionFrameRate(moving || shared?.isTransitionActive == true)
                .then(dockModifier)
                .then(surfaceBackground)
                .then(if (entryKey == backStack.lastOrNull()) Modifier else Modifier.semantics { hideFromAccessibility() })
                .pointerInput(entryKey, backStack) {
                awaitEachGesture {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        // A canceled predictive gesture does not change the owner of input.
                        if (entryKey != backStack.lastOrNull()) event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                }
            }, propagateMinConstraints = true) {
                if (settled == null) entry.Content()
                else CompositionLocalProvider(LocalMenuSettled provides settled) { entry.Content() }
            }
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
        // Attach the active card immediately on frame 0 so returning bounds never pop in late.
        if (!visible && dashboardContainer?.value != route) return visibility
        visibility
    } else this
    val cardRadius = MaterialTheme.shapes.extraLarge.topStart
    val cardBackdrop = MaterialTheme.colorScheme.surfaceContainer
    val viewportHeight = LocalWindowInfo.current.containerSize.height.toFloat()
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
        val overlayClip = remember(cardRadius, viewportHeight) {
            val path = Path()
            object : SharedTransitionScope.OverlayClip {
                override fun getClipPath(
                    sharedContentState: SharedTransitionScope.SharedContentState,
                    bounds: Rect,
                    layoutDirection: LayoutDirection,
                    density: Density,
                ): Path? {
                    val gutterPx = with(density) { Space.gutter.toPx() }
                    val gutterFactor = if (gutterPx > 0f) (bounds.left / gutterPx).coerceIn(0f, 1f) else 0f
                    val heightFactor = if (viewportHeight > 0f) {
                        ((1f - bounds.height / viewportHeight) * 2.2f).coerceIn(0f, 1f)
                    } else 0f
                    val factor = maxOf(gutterFactor, heightFactor)
                    if (factor <= 0.001f) return sharedContentState.parentSharedContentState?.clipPathInOverlay
                    val radius = cardRadius.toPx(bounds.size, density) * factor
                    path.rewind()
                    path.addRoundRect(RoundRect(bounds, CornerRadius(radius)))
                    return path
                }
            }
        }
        if (dashboardCard) {
            val restingWidth = remember(route) { IntArray(1) }
            val cardContentAlpha = content.transition.animateFloat(
                transitionSpec = {
                    if (targetState == EnterExitState.Visible) cardContentEnterSpec else cardContentExitSpec
                },
                label = "Dashboard card content",
            ) { state ->
                if (state == EnterExitState.Visible) 1f else 0f
            }
            anchor.sharedBounds(
                sharedContentState = state,
                animatedVisibilityScope = content,
                enter = EnterTransition.None,
                exit = ExitTransition.None,
                boundsTransform = { _, _ -> containerBoundsSpec },
                resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                zIndexInOverlay = 0f,
                clipInOverlayDuringTransition = overlayClip,
            ).drawBehind {
                if (shared.isTransitionActive && dashboardContainer?.value == route) {
                    drawRect(cardBackdrop)
                }
            }.layout { measurable, constraints ->
                if (isLookingAhead) {
                    val placeable = measurable.measure(constraints)
                    restingWidth[0] = placeable.width
                    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                } else {
                    val width = restingWidth[0]
                    if (width > 0 && shared.isTransitionActive && dashboardContainer?.value == route) {
                        val placeable = measurable.measure(
                            Constraints(minWidth = width, maxWidth = width, minHeight = 0, maxHeight = Constraints.Infinity),
                        )
                        val scale = constraints.maxWidth.toFloat() / width
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.placeRelativeWithLayer(0, 0) {
                                transformOrigin = TransformOrigin(0f, 0f)
                                scaleX = scale
                                scaleY = scale
                                alpha = cardContentAlpha.value.coerceIn(0f, 1f)
                            }
                        }
                    } else {
                        val placeable = measurable.measure(constraints)
                        restingWidth[0] = placeable.width
                        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                    }
                }
            }
        } else {
            anchor.sharedBounds(
                sharedContentState = state,
                animatedVisibilityScope = content,
                enter = containerEnterFade,
                exit = containerExitFade,
                boundsTransform = { _, _ -> containerBoundsSpec },
                resizeMode = SharedTransitionScope.ResizeMode.scaleToBounds(ContentScale.FillWidth, Alignment.TopCenter),
                zIndexInOverlay = 1f,
                clipInOverlayDuringTransition = overlayClip,
            )
        }
    }
}

/** What moves a toolbar entry's surface during its own navigation transition. */
internal enum class ToolbarRole {
    /** Opening from the floating bar: the surface expands upward out of the pill. */
    Opening,
    /** Popped or previewed by a back gesture: the surface tucks back into the pill. */
    Closing,
    /** Covered by a child screen or another toolbar destination: stays full size. */
    Held,
    /** Any other arrival, such as returning from a child: stays full size. */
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

/** Interpolate a destination surface smoothly between full viewport (0f) and the floating pill (1f). */
internal fun toolbarSurfaceOutline(dock: Rect, viewport: Size, fraction: Float): RoundRect {
    val t = fraction.coerceIn(0f, 1f)
    val left = androidx.compose.ui.util.lerp(0f, dock.left, t)
    val top = androidx.compose.ui.util.lerp(0f, dock.top, t)
    val right = androidx.compose.ui.util.lerp(viewport.width, dock.right, t)
    // Tuck the bottom edge behind the floating bar quickly so nothing peeks beneath the pill.
    val bottom = androidx.compose.ui.util.lerp(viewport.height, dock.bottom, (t * 4f).coerceIn(0f, 1f))
    val rect = Rect(left, top, right, bottom)
    val radiusProgress = 1f - (1f - t) * (1f - t)
    val radius = (dock.height / 2f * radiusProgress).coerceAtMost(minOf(rect.width, rect.height) / 2f)
    return RoundRect(rect, CornerRadius(radius))
}

private class DockClip(private val height: Float, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(Rect(0f, 0f, size.width, height), CornerRadius(radius)))
}

@Composable
private fun Modifier.dockMorph(transition: Transition<EnterExitState>, anchor: ToolbarAnchor): Modifier {
    val dock = remember(anchor) { anchor.bounds() } ?: return this
    val dockColor = floatingNavigationColor
    val progress = transition.animateFloat(
        transitionSpec = { dockMorphSpec },
        label = "Dock morph",
    ) { state ->
        if (state == EnterExitState.Visible) 0f else 1f
    }
    return graphicsLayer {
        val t = progress.value.coerceIn(0f, 1f)
        if (t <= 0.0001f) {
            scaleX = 1f
            scaleY = 1f
            translationX = 0f
            translationY = 0f
            alpha = 1f
            clip = false
        } else {
            val outline = toolbarSurfaceOutline(dock, size, t)
            val scale = (outline.width / size.width).coerceAtLeast(0.01f)
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = scale
            scaleY = scale
            translationX = outline.left
            translationY = outline.top
            shape = DockClip(outline.height / scale, outline.topLeftCornerRadius.x / scale)
            clip = true
            alpha = (1f - ((t - 0.90f) / 0.10f).coerceIn(0f, 1f))
        }
    }.drawWithContent {
        val t = progress.value.coerceIn(0f, 1f)
        val u = ((t - 0.50f) / 0.40f).coerceIn(0f, 1f)
        val veil = u * u * (3f - 2f * u)
        if (veil < 1f) drawContent()
        if (veil > 0f) drawRect(dockColor, alpha = veil)
    }
}
