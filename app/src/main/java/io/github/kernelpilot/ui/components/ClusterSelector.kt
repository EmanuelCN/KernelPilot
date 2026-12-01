package io.github.kernelpilot.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motionFrameRate

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ClusterSelector(
    clusters: List<String>, pager: PagerState, settingsOpen: Boolean,
    onSettings: () -> Unit, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val reduced = LocalReducedMotion.current
    val shape = MaterialTheme.shapes.extraLarge
    val bounds = remember(clusters) { mutableStateMapOf<Int, Rect>() }
    val interaction = remember { MutableInteractionSource() }
    val selection = rememberExpressivePagerSelection(pager, interaction)
    val swipeState = remember(pager, selection) {
        object : ScrollableState by pager {
            // A programmatic slide should leave taps available. Catch direct swipes and flings.
            override val isScrollInProgress: Boolean
                get() = selection.requestedPage == null && pager.isScrollInProgress
        }
    }
    val settingsRotation by animateFloatAsState(
        if (settingsOpen && !reduced) 30f else 0f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "CPU Stats settings",
    )
    val minimumWidth = 64.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    val slots = clusters.size + 1

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val capacity = (maxWidth / minimumWidth).toInt().coerceAtLeast(1)
        val rowCount = (slots + capacity - 1) / capacity
        val columns = (slots + rowCount - 1) / rowCount
        Box(Modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant, shape)
            .scrollable(
                state = swipeState, orientation = Orientation.Horizontal, enabled = clusters.size > 1,
                reverseDirection = ScrollableDefaults.reverseDirection(LocalLayoutDirection.current, Orientation.Horizontal, false),
                flingBehavior = PagerDefaults.flingBehavior(pager),
                interactionSource = interaction,
            )
            .motionFrameRate(selection.inMotion)) {
            if (!reduced) Canvas(Modifier.matchParentSize().graphicsLayer()) {
                if (clusters.isEmpty()) return@Canvas
                val position = selection.position.coerceIn(0f, clusters.lastIndex.toFloat())
                val index = position.toInt()
                val from = bounds[index] ?: return@Canvas
                val to = bounds[(index + 1).coerceAtMost(clusters.lastIndex)] ?: from
                drawExpressiveSelection(colors.secondaryContainer, from, to, position - index, horizontalInset = Space.xs)
            }
            FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = columns) {
                clusters.forEachIndexed { index, name ->
                    val selected = (selection.requestedPage ?: pager.currentPage) == index
                    val highlight = if (reduced) Modifier.fadeTabSelection(selected, Space.xs)
                        else Modifier.onGloballyPositioned { bounds[index] = Rect(it.positionInParent(), it.size.toSize()) }
                    Box(
                        Modifier.weight(1f).fillMaxRowHeight().heightIn(min = 52.dp)
                            .then(highlight)
                            .selectable(selected, interactionSource = null, indication = null, role = Role.Tab,
                                onClick = { selection.select(index) })
                            .padding(horizontal = Space.xs, vertical = Space.xs),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(name, style = MaterialTheme.typography.titleSmall,
                            color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            textAlign = TextAlign.Center)
                    }
                }
                Box(
                    Modifier.weight(1f).fillMaxRowHeight().heightIn(min = 52.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (clusters.isNotEmpty()) {
                        Canvas(Modifier.matchParentSize()) {
                            val inset = Space.m.toPx()
                            val stroke = 1.dp.toPx()
                            if (clusters.size % columns == 0) {
                                drawLine(colors.outlineVariant, Offset(inset, stroke / 2), Offset(size.width - inset, stroke / 2), stroke)
                            } else {
                                val start = if (layoutDirection == LayoutDirection.Ltr) stroke / 2 else size.width - stroke / 2
                                drawLine(colors.outlineVariant, Offset(start, inset), Offset(start, size.height - inset), stroke)
                            }
                        }
                    }
                    IconButton(
                        onClick = onSettings,
                        shapes = IconButtonDefaults.shapes(shape = MaterialTheme.shapes.large, pressedShape = MaterialTheme.shapes.small),
                    ) {
                        Icon(Icons.Rounded.Settings, stringResource(R.string.settings),
                            Modifier.size(22.dp).graphicsLayer { rotationZ = settingsRotation }, tint = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
