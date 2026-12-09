package io.github.kernelpilot.ui.nav

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Transition
import androidx.compose.animation.core.animateFloat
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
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
import kotlin.math.hypot
import kotlin.math.roundToInt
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
internal fun AppShell(start: Route, overlayMenu: OverlayTile?, onOverlayMenuOpened: () -> Unit) {
    val initialStack = remember {
        when (overlayMenu) {
            OverlayTile.PERF_MON -> arrayOf<NavKey>(Dashboard, LiveMonitor)
            OverlayTile.RECORDING -> arrayOf<NavKey>(Dashboard, LiveMonitor, PerformanceRecording)
            null -> if (start == Dashboard) arrayOf<NavKey>(Dashboard) else arrayOf(Dashboard, start)
        }
    }
    val backStack = rememberNavBackStack(*initialStack)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val panel = remember { AnchoredDraggableState(NavigationExpansion.Collapsed) }
    val panelVisible by remember(panel) { derivedStateOf { panel.expansion > 0f } }
    val reduced = LocalReducedMotion.current
    val m = motion
    val panelSpec = m.navigationPanelSpec(LocalSystemRemovesAnimations.current)
    val closePanel: () -> Unit = { scope.launch { panel.animateTo(NavigationExpansion.Collapsed, panelSpec) } }
    // Runs in the frame where the destination's surface first draws in the menu's place, so the
    // menu, its scrim and the surface swap with no frame showing neither or both.
    val collapseForHandoff: () -> Unit = remember(panel, scope) {
        { scope.launch(start = CoroutineStart.UNDISPATCHED) { panel.snapTo(NavigationExpansion.Collapsed) } }
    }
    val toolbarAnchor = remember { ToolbarAnchor() }
    val centerButtonAnchor = remember { ToolbarAnchor() }
    val centerButtonLayer = rememberGraphicsLayer()
    val sharedFrame = remember { ToolbarSharedFrame() }
    val interruptedReturn = remember { mutableStateOf<ToolbarReturn?>(null) }
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime.getBottom(density) > 0
    val navigationBlockers = remember { mutableIntStateOf(0) }
    val toolbarHiddenByModal = navigationBlockers.intValue > 0
    val hideFloatingNavigation = keyboard || toolbarHiddenByModal
    val systemNavBottom = WindowInsets.navigationBars.getBottom(density)
    // Keep the content behind a modal in place while the keyboard changes the activity insets.
    val clearance = if (keyboard && !toolbarHiddenByModal) 0.dp else toolbarClearance + with(density) { systemNavBottom.toDp() }
    LaunchedEffect(hideFloatingNavigation) {
        if (hideFloatingNavigation) panel.snapTo(NavigationExpansion.Collapsed)
    }

    // The toolbar transform belongs to the one navigation that opened an entry from the toolbar.
    // Every other navigation clears it, so later returns to that entry use their own transitions.
    val handoff = remember { mutableStateOf<ToolbarHandoff?>(null) }
    var returningFromCard by remember { mutableStateOf<NavKey?>(null) }
    val dashboardContainer = remember(backStack) {
        derivedStateOf {
            when (backStack.size) {
                1 -> returningFromCard
                2 -> backStack.last().takeUnless { it is ToolbarRoute }
                else -> null
            }
        }
    }
    val goBack: () -> Unit = {
        if (backStack.size > 1) {
            graph.prefetch.navigationChanged()
            val leaving = backStack.last()
            val opening = handoff.value?.takeIf { it.isShared && it.key == leaving }
            // Navigation 3 can stop seeking an unfinished opening when Back commits. Finish
            // from the shared overlay's last drawn frame. If it never drew, suppress the exit.
            interruptedReturn.value = opening?.let {
                val start = sharedFrame.bounds?.takeIf { rect -> !rect.isEmpty && rect.height > checkNotNull(it.center).height + 1f }
                ToolbarReturn(it.key, start, toolbarAnchor.bounds() ?: it.dock)
            }
            handoff.value = null
            if (backStack.size == 2) returningFromCard = leaving.takeUnless { it is ToolbarRoute }
            backStack.removeAt(backStack.lastIndex)
            if (!leaving.destination().isBatteryDestination() && backStack.last().destination().isBatteryDestination()) {
                BatterySelection.enter()
            }
        }
    }
    fun open(route: Route, fromToolbar: Boolean) {
        interruptedReturn.value = null
        val existing = backStack.indexOfFirst { it !is SearchLanding && it.destination() == route }
        val previous = backStack.lastOrNull()
        val keepThrough = when {
            existing >= 0 -> existing
            route in menuRoutes -> 0
            else -> backStack.lastIndex
        }
        var grows = false
        if (existing != backStack.lastIndex) {
            graph.prefetch.navigationChanged()
            handoff.value = null
            if (route == Dashboard) returningFromCard = previous?.takeUnless { it is ToolbarRoute }
            while (backStack.lastIndex > keepThrough) backStack.removeAt(backStack.lastIndex)
            if (existing < 0) {
                val key = if (fromToolbar) ToolbarRoute(route) else route
                if (key is ToolbarRoute) {
                    val center = if (panelVisible) centerButtonAnchor.bounds() else null
                    sharedFrame.bounds = null
                    handoff.value = ToolbarHandoff(key, toolbarAnchor.bounds(), previous, center)
                    grows = !reduced
                }
                backStack.add(key)
            }
        }
        if (!previous?.destination().isBatteryDestination() && route.isBatteryDestination()) BatterySelection.enter()
        // A destination growing from the menu takes the menu over when its surface first appears.
        if (!grows && (panelVisible || panel.targetValue == NavigationExpansion.Expanded)) closePanel()
    }
    val navigate: (Route) -> Unit = { open(it, fromToolbar = false) }
    val openFromToolbar: (Route) -> Unit = { route -> open(route, fromToolbar = true) }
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
            else -> null
        }
    } ?: Dashboard
    val nav = NavActions(goBack)
    val entries = entryProvider<NavKey> {
        entry<Dashboard>(metadata = mapOf(Motion.KIND to Motion.DASHBOARD)) { DashboardScreen() }
        entry<TweakSearch> {
            TweakSearchScreen { target ->
                if (backStack.lastOrNull()?.destination() == TweakSearch) {
                    graph.prefetch.navigationChanged()
                    handoff.value = null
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
                LocalToolbarClearance provides clearance,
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
                            backStack, toolbarAnchor, handoff, centerButtonLayer,
                            sharedFrame, interruptedReturn, reduced, collapseForHandoff, panel,
                        ),
                    ),
                    transitionSpec = {
                        when {
                            opensFromToolbar(targetState.metadata[ToolbarOrigin], handoff.value) -> if (reduced || handoff.value?.isShared == true) m.containerFade() else
                                ContentTransform(EnterTransition.None, ExitTransition.KeepUntilTransitionsFinished, targetContentZIndex = 1f)
                            targetState.metadata[Motion.KIND] == Motion.CONTAINER -> m.containerFade()
                            else -> if (backStack.lastOrNull()?.destination() in topLevel) m.fadeThrough() else m.forward()
                        }
                    },
                    popTransitionSpec = {
                        when (initialState.metadata[Motion.KIND]) {
                            Motion.TOOLBAR -> if (reduced) m.containerFade(returning = true) else
                                ContentTransform(EnterTransition.None, ExitTransition.KeepUntilTransitionsFinished, targetContentZIndex = -1f)
                            Motion.CONTAINER -> m.containerFade(returning = true)
                            else -> m.back(keepIncomingStationary = targetState.metadata[Motion.KIND] == Motion.DASHBOARD)
                        }
                    },
                    predictivePopTransitionSpec = { edge ->
                        when (initialState.metadata[Motion.KIND]) {
                            Motion.TOOLBAR -> if (reduced) m.containerFade(returning = true) else
                                ContentTransform(EnterTransition.None, ExitTransition.KeepUntilTransitionsFinished, targetContentZIndex = -1f)
                            Motion.CONTAINER -> m.containerFade(returning = true)
                            else -> m.predictiveBack(edge, keepIncomingStationary = targetState.metadata[Motion.KIND] == Motion.DASHBOARD)
                        }
                    },
                    entryProvider = { key ->
                        val entry = if (key is ToolbarRoute) {
                            NavEntry<NavKey>(key, metadata = mapOf(Motion.KIND to Motion.TOOLBAR, ToolbarOrigin to key)) {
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
        interruptedReturn.value?.let { pose ->
            key(pose) { ToolbarReturnOverlay(pose, systemNavBottom) }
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
                onBack = goBack,
                onSearch = { openFromToolbar(TweakSearch) },
                onShortcut = navigate,
                onDestination = openFromToolbar,
                toolbarAnchor = toolbarAnchor,
                centerButtonAnchor = centerButtonAnchor,
                centerButtonLayer = centerButtonLayer,
                selectingDestination = handoff.value?.isShared == true,
            )
        }
    }
}

private const val ToolbarOrigin = "kp.toolbarOrigin"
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
    handoff: MutableState<ToolbarHandoff?>,
    centerButton: GraphicsLayer,
    sharedFrame: ToolbarSharedFrame,
    interruptedReturn: State<ToolbarReturn?>,
    reduced: Boolean,
    onHandoff: () -> Unit,
    panel: AnchoredDraggableState<NavigationExpansion>,
): NavEntryDecorator<NavKey> = remember(
    backStack, pill, handoff, centerButton, sharedFrame, interruptedReturn, reduced, onHandoff, panel,
) {
    NavEntryDecorator { entry ->
        val visibility = LocalNavAnimatedContentScope.current
        val transition = visibility.transition
        val entryKey = entry.metadata[ToolbarEntryIdentity]
        val key = entry.metadata[ToolbarOrigin] as? ToolbarRoute
        val moving = transition.isSeeking || transition.isRunning || transition.currentState != transition.targetState
        val route = (entryKey as? NavKey)?.destination()
        val settled = when (route) {
            is KernelSection, KernelSettings, CpuGpu, GpuControl, BusControl, DisplayRefreshRate, is TweakTarget -> {
                val shared = LocalSharedScope.current
                remember(transition, entryKey, shared) {
                    derivedStateOf {
                        entryKey == backStack.lastOrNull() && transition.currentState == EnterExitState.Visible &&
                            transition.targetState == EnterExitState.Visible && !transition.isSeeking && !transition.isRunning &&
                            shared?.isTransitionActive != true && panel.targetValue == NavigationExpansion.Collapsed &&
                            panel.expansion == 0f && interruptedReturn.value == null
                    }
                }
            }
            else -> null
        }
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
        }, propagateMinConstraints = true) {
            val content = @Composable {
                if (settled == null) entry.Content()
                else CompositionLocalProvider(LocalMenuSettled provides settled) { entry.Content() }
            }
            if (key == null || reduced) content()
            else ToolbarSurface(
                key, visibility, backStack, pill, handoff, sharedFrame,
                hiddenDuringReturn = interruptedReturn.value?.key == key, onHandoff = onHandoff,
                content = content,
            )
            val opening = handoff.value
            if (!reduced && opening?.isShared == true && entry.metadata[ToolbarEntryIdentity] == opening.source) {
                ToolbarSharedSource(Modifier.matchParentSize(), opening, visibility, centerButton)
            }
        }
    }
}

@Composable
fun Modifier.sharedContainer(route: Route, dashboardCard: Boolean = false): Modifier {
    if (LocalReducedMotion.current) return this
    val shared = LocalSharedScope.current ?: return this
    val dashboardContainer = LocalDashboardContainer.current
    val anchor = if (dashboardCard) {
        var visible by remember(route) { mutableStateOf(false) }
        val visibility = onVisibilityChanged(minFractionVisible = 0.001f) { visible = it }
        // Keep a participating card attached when its entry is being drawn in the overlay.
        if (!visible && !(dashboardContainer?.value == route && shared.isTransitionActive)) return visibility
        visibility
    } else this
    val content = LocalNavAnimatedContentScope.current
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

/** One navigation opened from the floating toolbar: the entry it opens and the surface it grows from. */
@Immutable
internal class ToolbarHandoff(
    val key: ToolbarRoute,
    // The dock is the same visible element with the menu expanded or collapsed.
    val dock: Rect?,
    val source: NavKey? = null,
    val center: Rect? = null,
) {
    val isShared: Boolean get() = source != null && center != null
}

@Composable
private fun Modifier.toolbarSharedBounds(
    handoff: ToolbarHandoff,
    scope: AnimatedVisibilityScope,
    capturedFrame: ToolbarSharedFrame? = null,
    reversing: Boolean = false,
): Modifier {
    val shared = LocalSharedScope.current ?: return this
    val bounds = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    return with(shared) {
        val state = rememberSharedContentState(handoff)
        if (capturedFrame != null) {
            val capture = remember(capturedFrame, reversing) {
                object : SharedTransitionScope.OverlayClip {
                    override fun getClipPath(
                        sharedContentState: SharedTransitionScope.SharedContentState,
                        bounds: Rect,
                        layoutDirection: LayoutDirection,
                        density: Density,
                    ): Path? {
                        val previous = capturedFrame.bounds
                        if (!reversing || previous == null || bounds.height <= previous.height) capturedFrame.bounds = bounds
                        return sharedContentState.parentSharedContentState?.clipPathInOverlay
                    }
                }
            }
            this@toolbarSharedBounds.sharedBounds(
                state, scope, exit = ExitTransition.None, boundsTransform = { _, _ -> bounds },
                clipInOverlayDuringTransition = capture,
            )
        } else {
            this@toolbarSharedBounds.sharedBounds(state, scope, boundsTransform = { _, _ -> bounds })
        }
    }
}

@Composable
private fun ToolbarSharedSource(
    modifier: Modifier,
    handoff: ToolbarHandoff,
    scope: AnimatedVisibilityScope,
    centerButton: GraphicsLayer,
) {
    val bounds = checkNotNull(handoff.center)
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

/** Whether a forward transition to an entry with [origin] is the toolbar navigation that opened it. */
internal fun opensFromToolbar(origin: Any?, handoff: ToolbarHandoff?): Boolean = origin != null && origin == handoff?.key

/** What moves a toolbar entry's surface during its own navigation transition. */
internal enum class ToolbarRole {
    /** The toolbar navigation that opened it: the surface grows on the transition clock. */
    Opening,
    /** It is being popped (or a back gesture previews that): the surface folds back into the pill. */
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

/** The toolbar's rounded outline spreads in every direction until it covers the destination. */
internal fun toolbarRevealOutline(
    origin: Rect,
    viewport: Size,
    progress: Float,
    radius: Float = minOf(origin.width, origin.height) / 2f,
): RoundRect {
    val corner = radius.coerceIn(0f, minOf(origin.width, origin.height) / 2f)
    // The outline is the set of points at a fixed distance from this inset rectangle.
    val dx = maxOf(origin.left + corner, viewport.width - origin.right + corner, 0f)
    val dy = maxOf(origin.top + corner, viewport.height - origin.bottom + corner, 0f)
    val spread = (hypot(dx, dy) - corner).coerceAtLeast(0f) * progress
    return RoundRect(origin.inflate(spread), CornerRadius(corner + spread))
}

private class ToolbarSharedFrame {
    var bounds: Rect? = null
}

private data class ToolbarReturn(val key: ToolbarRoute, val start: Rect?, val dock: Rect?)

@Composable
private fun ToolbarReturnOverlay(pose: ToolbarReturn, systemNavBottom: Int) {
    val start = pose.start ?: return
    val dock = pose.dock ?: return
    val progress = remember { Animatable(0f) }
    val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val surface = MaterialTheme.colorScheme.surface
    val toolbar = floatingNavigationColor
    LaunchedEffect(pose) { progress.animateTo(1f, spec) }
    val finished by remember(progress) { derivedStateOf { progress.value == 1f && !progress.isRunning } }
    if (finished) return
    Box(Modifier.fillMaxSize().motionFrameRate(progress.isRunning).drawBehind {
        val fraction = progress.value.coerceIn(0f, 1f)
        if (fraction >= 1f) return@drawBehind
        val rect = Rect(
            lerp(start.left, dock.left, fraction),
            lerp(start.top, dock.top, fraction),
            lerp(start.right, dock.right, fraction),
            lerp(start.bottom, dock.bottom, fraction),
        )
        val radius = CornerRadius(lerp(0f, dock.height / 2f, fraction))
        val color = lerp(surface, toolbar, fraction)
        // Only the surface continues after the gesture commits. The outgoing text was already
        // clipped by the preview; replaying it in a new layout can reveal it a second time.
        clipRect(bottom = (size.height - systemNavBottom).coerceAtLeast(0f)) {
            drawRoundRect(color, topLeft = rect.topLeft, size = rect.size, cornerRadius = radius)
        }
    })
}

@Composable
private fun ToolbarSurface(
    key: ToolbarRoute,
    visibility: AnimatedVisibilityScope,
    backStack: List<NavKey>,
    pill: ToolbarAnchor,
    handoff: MutableState<ToolbarHandoff?>,
    sharedFrame: ToolbarSharedFrame,
    hiddenDuringReturn: Boolean,
    onHandoff: () -> Unit,
    content: @Composable () -> Unit,
) {
    val transition = visibility.transition
    val scheme = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val toolbarColor = floatingNavigationColor
    val opened = remember(key) { handoff.value?.takeIf { it.key == key } }
    val role = toolbarRole(key, transition.targetState == EnterExitState.Visible, handoff.value?.key, backStack)
    val closing = role == ToolbarRole.Closing
    val hideContent = hiddenDuringReturn ||
        (closing && opened?.isShared == true && handoff.value === opened && sharedFrame.bounds == null)
    // Reverse an opening from its current shared bounds. Once it has settled, the handoff
    // is released and Back uses the regular dock return.
    val activeShared = opened?.takeIf {
        !hideContent && (role == ToolbarRole.Opening || closing) && it.isShared && handoff.value === it
    }
    val opening = role == ToolbarRole.Opening && transition.currentState != EnterExitState.Visible
    // Keep the aperture attached while a canceled back gesture settles to Visible.
    val returning = returnsThroughToolbar(role, transition.currentState, transition.isSeeking || transition.isRunning)
    val useAperture = activeShared == null && !hideContent && (opening || returning)
    val dock = if (useAperture) remember(returning) {
        if (returning) pill.bounds() ?: opened?.dock else opened?.dock
    } else null
    val spatial = if (useAperture) {
        transition.animateFloat(transitionSpec = { scheme.defaultSpatialSpec() }, label = "Toolbar aperture") {
            if (it == EnterExitState.Visible) 1f else 0f
        }
    } else null
    val shortcutLift = if (spatial != null && opened?.isShared == false) {
        transition.animateFloat(transitionSpec = { scheme.defaultSpatialSpec() }, label = "Toolbar shortcut lift") {
            if (it == EnterExitState.PreEnter) 28f else 0f
        }
    } else null

    if (opened != null) {
        var handedOver by remember(opened) { mutableStateOf(false) }
        SideEffect {
            if (opening && !handedOver) {
                handedOver = true
                onHandoff()
            }
            if (activeShared != null && transition.currentState == EnterExitState.Visible &&
                transition.targetState == EnterExitState.Visible && handoff.value === activeShared
            ) handoff.value = null
        }
        DisposableEffect(opened) {
            onDispose { if (opened.isShared && handoff.value === opened) handoff.value = null }
        }
    }

    val shared = if (activeShared != null) {
        Modifier.toolbarSharedBounds(activeShared, visibility, capturedFrame = sharedFrame, reversing = closing)
            .then(if (closing) Modifier.drawBehind { drawRect(colors.surface) } else Modifier)
    } else Modifier
    // A shared-bounds opening already has an overlay layer. The aperture's clip and content
    // layer are needed only for a return into the dock or the collapsed-toolbar shortcut.
    val aperture = if (spatial != null && dock != null) {
        Modifier.drawWithCache {
            val path = Path()
            val end = toolbarRevealOutline(dock, size, 1f)
            val radius = dock.height.coerceAtMost(dock.width) / 2f
            val spread = end.topLeftCornerRadius.x - radius
            onDrawWithContent {
                val progress = spatial.value.coerceIn(0f, 1f)
                if (progress >= 1f) {
                    drawContent()
                } else {
                    val inset = spread * progress
                    path.rewind()
                    path.addRoundRect(RoundRect(dock.inflate(inset), CornerRadius(radius + inset)))
                    clipPath(path) {
                        drawRect(lerp(toolbarColor, colors.surface, toolbarContentAlpha(progress)))
                        this@onDrawWithContent.drawContent()
                    }
                }
            }
        }
    } else Modifier
    val contentLayer = if (spatial != null) {
        Modifier.graphicsLayer {
            alpha = toolbarContentAlpha(spatial.value.coerceIn(0f, 1f))
            translationY = (shortcutLift?.value ?: 0f).dp.toPx()
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }
    } else Modifier
    Box(
        Modifier.fillMaxSize()
            .then(shared)
            .then(if (hideContent) Modifier.drawWithContent { } else aperture)
            .then(contentLayer),
        propagateMinConstraints = true,
    ) { content() }
}

/** Fade more quickly than the bounds move, using the same progress when interrupted. */
private fun toolbarContentAlpha(progress: Float): Float = progress * (2f - progress)
