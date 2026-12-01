package io.github.kernelpilot.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate
import kotlinx.coroutines.CoroutineScope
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
fun ExpressiveTabs(pager: PagerState, labels: List<Int>) {
    val scroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val selection = rememberExpressivePagerSelection(pager)
    val reduced = LocalReducedMotion.current
    // Let the fill lead when a tap also needs to reveal more of the strip.
    val stripMotion = remember {
        spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 300f)
    }
    val widths = remember(pager) { mutableStateMapOf<Int, Int>() }
    val edge = with(LocalDensity.current) { Space.m.roundToPx() }
    val bounds by remember(widths, edge, labels.size) {
        derivedStateOf {
            var left = edge
            labels.indices.map { index ->
                val right = left + widths.getOrElse(index) { 0 }
                (left to right).also { left = right }
            }
        }
    }
    LaunchedEffect(selection, scroll, labels.size, edge) {
        snapshotFlow {
            val tab = bounds.getOrNull(selection.requestedPage ?: pager.currentPage)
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
                if (reduced) scroll.scrollTo(target) else scroll.animateScrollTo(target, stripMotion)
            }
        }
    }

    Box(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow).padding(bottom = 5.dp)
            .horizontalScroll(scroll).selectableGroup()
            .motionFrameRate(selection.inMotion || scroll.isScrollInProgress),
    ) {
        // Keep per-frame fill updates in their own layer so the labels can reuse their draw commands.
        if (!reduced) Canvas(Modifier.matchParentSize().graphicsLayer()) {
            if (bounds.isEmpty()) return@Canvas
            val page = selection.position.coerceIn(0f, bounds.lastIndex.toFloat())
            val index = page.toInt()
            val from = bounds[index]
            val to = bounds[(index + 1).coerceAtMost(bounds.lastIndex)]
            if (from.first == from.second || to.first == to.second) return@Canvas
            val fraction = page - index
            fun tabBounds(tab: Pair<Int, Int>): Rect {
                val (left, right) = tab
                return if (layoutDirection == LayoutDirection.Ltr) Rect(left.toFloat(), 0f, right.toFloat(), size.height)
                else Rect(size.width - right, 0f, size.width - left, size.height)
            }
            drawExpressiveSelection(colors.secondaryContainer, tabBounds(from), tabBounds(to), fraction)
        }
        CompositionLocalProvider(LocalRippleConfiguration provides null) {
            Row(Modifier.padding(horizontal = Space.m), verticalAlignment = Alignment.CenterVertically) {
                labels.forEachIndexed { index, label ->
                    val selected = pager.currentPage == index
                    Tab(
                        selected = selected,
                        onClick = { selection.select(index) },
                        modifier = Modifier.widthIn(min = 88.dp).heightIn(min = 48.dp)
                            .onSizeChanged { widths[index] = it.width }
                            .then(if (reduced) Modifier.fadeTabSelection(selected) else Modifier),
                        selectedContentColor = colors.onSecondaryContainer,
                        unselectedContentColor = colors.onSurfaceVariant,
                    ) {
                        Text(stringResource(label), Modifier.padding(horizontal = Space.xl, vertical = Space.m),
                            style = MaterialTheme.typography.titleSmall, softWrap = false)
                    }
                }
            }
        }
    }
}
