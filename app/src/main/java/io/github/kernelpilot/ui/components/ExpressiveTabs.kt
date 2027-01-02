package io.github.kernelpilot.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal class ExpressivePagerSelection(
    private val pager: PagerState,
    private val scope: CoroutineScope,
    private val reduced: Boolean,
) {
    private val indicator = Animatable(pager.currentPage.toFloat())
    var requestedPage by mutableStateOf<Int?>(null)
        private set

    private val pagerPosition: Float
        get() = pager.currentPage + pager.currentPageOffsetFraction

    val position: Float
        get() = when {
            requestedPage != null -> indicator.value
            else -> pagerPosition
        }

    val inMotion: Boolean
        get() = requestedPage != null || indicator.isRunning || pager.isScrollInProgress

    fun select(page: Int) {
        scope.launch {
            if (!reduced && requestedPage == null) indicator.snapTo(pagerPosition)
            requestedPage = page
        }
    }

    fun jump(page: Int) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            requestedPage = null
            pager.scrollToPage(page)
            indicator.snapTo(page.toFloat())
        }
    }

    @Composable
    fun Animate(interactions: InteractionSource) {
        val motion = MaterialTheme.motionScheme
        val pageMotion = motion.fastSpatialSpec<Float>()
        val indicatorMotion = motion.defaultSpatialSpec<Float>()
        val dragging by interactions.collectIsDraggedAsState()
        LaunchedEffect(dragging) {
            if (dragging) requestedPage = null
        }
        LaunchedEffect(requestedPage) {
            val target = requestedPage ?: return@LaunchedEffect
            if (reduced) {
                pager.scrollToPage(target)
            } else {
                coroutineScope {
                    launch { pager.animateScrollToPage(target, animationSpec = pageMotion) }
                    // Distant taps can skip pages in the pager. The fill still crosses every tab.
                    indicator.animateTo(target.toFloat(), indicatorMotion)
                }
            }
            if (requestedPage == target) requestedPage = null
        }
    }
}

@Composable
internal fun rememberExpressivePagerSelection(
    pager: PagerState,
    interactions: InteractionSource = pager.interactionSource,
): ExpressivePagerSelection {
    val scope = rememberCoroutineScope()
    val reduced = LocalReducedMotion.current
    val selection = remember(pager, scope, reduced) { ExpressivePagerSelection(pager, scope, reduced) }
    selection.Animate(interactions)
    return selection
}

@Composable
fun ExpressiveTabs(
    pager: PagerState,
    labels: List<Int>,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    val selection = rememberExpressivePagerSelection(pager)
    ExpressiveTabStrip(labels, pager.currentPage, selection.requestedPage ?: pager.currentPage,
        { selection.position }, selection.inMotion, selection::select, onJump = selection::jump,
        containerColor = containerColor)
}

@Composable
internal fun ExpressiveTabs(
    labels: List<Int>,
    selectedIndex: Int?,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onSelect: (Int) -> Unit,
) {
    val reduced = LocalReducedMotion.current
    val position = remember { Animatable(selectedIndex?.toFloat() ?: 0f) }
    val motion = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    LaunchedEffect(selectedIndex, reduced) {
        val target = selectedIndex?.toFloat() ?: return@LaunchedEffect
        if (reduced) position.snapTo(target) else position.animateTo(target, motion)
    }
    ExpressiveTabStrip(labels, selectedIndex, selectedIndex,
        { position.value.takeIf { selectedIndex != null } }, position.isRunning, onSelect,
        compact = true, containerColor = containerColor)
}

@Composable
private fun ExpressiveTabStrip(
    labels: List<Int>,
    selectedIndex: Int?,
    revealIndex: Int?,
    position: () -> Float?,
    inMotion: Boolean,
    onSelect: (Int) -> Unit,
    onJump: (Int) -> Unit = onSelect,
    compact: Boolean = false,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    val scroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val reduced = LocalReducedMotion.current
    // Let the fill lead when a tap also needs to reveal more of the strip.
    val stripMotion = remember {
        spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 300f)
    }
    val widths = remember { mutableStateMapOf<Int, Int>() }
    val edgePadding = if (compact) Space.xxs else Space.m
    val edge = with(LocalDensity.current) { edgePadding.roundToPx() }
    val bounds by remember(widths, edge, labels.size) {
        derivedStateOf {
            var left = edge
            labels.indices.map { index ->
                val right = left + widths.getOrElse(index) { 0 }
                (left to right).also { left = right }
            }
        }
    }
    val indexToReveal by rememberUpdatedState(revealIndex)
    var snapStrip by remember { mutableStateOf(false) }
    LaunchedEffect(scroll, labels.size, edge, reduced) {
        snapshotFlow {
            val tab = indexToReveal?.let { bounds.getOrNull(it) }
            val viewport = scroll.viewportSize
            if (tab == null || tab.first == tab.second || viewport == 0) null
            else {
                val leading = (tab.first - edge).coerceIn(0, scroll.maxValue)
                val trailing = (tab.second + edge - viewport).coerceIn(0, leading)
                trailing..leading
            }
        }.collectLatest { visibleRange ->
            // Keep the strip still when the selected label already fits.
            if (visibleRange != null && scroll.value !in visibleRange) {
                val target = scroll.value.coerceIn(visibleRange)
                if (reduced || snapStrip) {
                    snapStrip = false
                    scroll.scrollTo(target)
                } else {
                    scroll.animateScrollTo(target, stripMotion)
                }
            } else {
                snapStrip = false
            }
        }
    }

    var tabSheetOpen by rememberSaveable { mutableStateOf(false) }
    val showTabPicker = !compact && labels.size >= 6
    val fadeModifier = Modifier.drawWithContent {
        drawContent()
        val fadeWidth = 22.dp.toPx().coerceAtMost(size.width / 4f)
        if (scroll.canScrollBackward) {
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(containerColor, Color.Transparent),
                    startX = 0f,
                    endX = fadeWidth,
                ),
                size = Size(fadeWidth, size.height),
            )
        }
        if (scroll.canScrollForward) {
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(Color.Transparent, containerColor),
                    startX = size.width - fadeWidth,
                    endX = size.width,
                ),
                topLeft = Offset(size.width - fadeWidth, 0f),
                size = Size(fadeWidth, size.height),
            )
        }
    }

    @Composable
    fun ScrollableStrip(modifier: Modifier) {
        Box(
            modifier.horizontalScroll(scroll).selectableGroup()
                .motionFrameRate(inMotion || scroll.isScrollInProgress),
            propagateMinConstraints = compact,
        ) {
            // Keep per-frame fill updates in their own layer so the labels can reuse their draw commands.
            if (!reduced) Canvas(Modifier.matchParentSize().graphicsLayer()) {
                if (bounds.isEmpty()) return@Canvas
                val page = position()?.coerceIn(0f, bounds.lastIndex.toFloat()) ?: return@Canvas
                val index = page.toInt()
                val from = bounds[index]
                val to = bounds[(index + 1).coerceAtMost(bounds.lastIndex)]
                if (from.first == from.second || to.first == to.second) return@Canvas
                val fraction = page - index
                val inset = if (compact) ((size.width - bounds.last().second - edge) / 2f).coerceAtLeast(0f) else 0f
                fun tabBounds(tab: Pair<Int, Int>): Rect {
                    val (left, right) = tab
                    return if (layoutDirection == LayoutDirection.Ltr) Rect(left + inset, 0f, right + inset, size.height)
                    else Rect(size.width - right - inset, 0f, size.width - left - inset, size.height)
                }
                drawExpressiveSelection(colors.secondaryContainer, tabBounds(from), tabBounds(to), fraction)
            }
            CompositionLocalProvider(LocalRippleConfiguration provides null) {
                // Fill the viewport when the range labels fit. Retain scrolling at large font scales.
                val row = Modifier.padding(horizontal = edgePadding)
                Row(if (compact) row.width(IntrinsicSize.Max) else row,
                    verticalAlignment = Alignment.CenterVertically) {
                    labels.forEachIndexed { index, label ->
                        val selected = selectedIndex == index
                        Tab(
                            selected = selected,
                            onClick = { onSelect(index) },
                            modifier = (if (compact) Modifier.weight(1f).widthIn(min = 48.dp) else Modifier.widthIn(min = 88.dp))
                                .heightIn(min = 48.dp)
                                .onSizeChanged { widths[index] = it.width }
                                .then(if (reduced) Modifier.fadeTabSelection(selected) else Modifier),
                            selectedContentColor = colors.onSecondaryContainer,
                            unselectedContentColor = colors.onSurfaceVariant,
                        ) {
                            Text(stringResource(label),
                                Modifier.padding(horizontal = if (compact) Space.s else Space.xl, vertical = Space.m),
                                style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleSmall,
                                softWrap = false)
                        }
                    }
                }
            }
        }
    }

    if (compact) {
        ScrollableStrip(Modifier.fillMaxWidth().clip(CircleShape).background(containerColor))
    } else {
        Row(
            Modifier.fillMaxWidth().background(containerColor).padding(bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ScrollableStrip(Modifier.weight(1f).then(fadeModifier))
            if (showTabPicker) {
                val allTabsLabel = stringResource(R.string.all_tabs)
                ActionTooltip(allTabsLabel) {
                    IconButton(
                        onClick = { tabSheetOpen = true },
                        modifier = Modifier.padding(end = Space.xs),
                    ) {
                        Icon(Icons.Rounded.GridView, contentDescription = allTabsLabel,
                            tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }

    if (tabSheetOpen) {
        AppSheet(onDismiss = { tabSheetOpen = false }) { _ ->
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding()
                    .padding(horizontal = Space.gutter).padding(bottom = Space.l),
                verticalArrangement = Arrangement.spacedBy(Space.s),
            ) {
                Text(
                    stringResource(R.string.all_tabs),
                    style = MaterialTheme.typography.titleLargeEmphasized,
                    modifier = Modifier.padding(horizontal = Space.xs, vertical = Space.xs).semantics { heading() },
                )
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                    labels.indices.chunked(2).forEach { pair ->
                        val single = pair.size == 1
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                            pair.forEach { index ->
                                val selected = selectedIndex == index
                                Surface(
                                    shape = MaterialTheme.shapes.large,
                                    color = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
                                    contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface,
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                        .clip(MaterialTheme.shapes.large)
                                        .selectable(selected = selected, role = Role.Tab) {
                                            snapStrip = true
                                            onJump(index)
                                            tabSheetOpen = false
                                        },
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth().padding(horizontal = Space.m, vertical = Space.s),
                                        contentAlignment = if (single) Alignment.Center else Alignment.CenterStart,
                                    ) {
                                        Text(
                                            stringResource(labels[index]),
                                            style = MaterialTheme.typography.labelLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
