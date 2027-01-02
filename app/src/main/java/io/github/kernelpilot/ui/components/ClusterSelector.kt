package io.github.kernelpilot.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.LocalThemeAppearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.motionFrameRate

private val ClusterBarHeight = 48.dp
private val ClusterBarMaxWidth = 440.dp
private val ClusterDarkElevation = 4.dp
private val ClusterLightElevation = 2.dp
private val ClusterLightAmbientShadow = Color.Black.copy(alpha = 0.28f)
private val ClusterLightSpotShadow = Color.Black.copy(alpha = 0.36f)

private fun Modifier.floatingBarShadow(appearance: ThemeAppearance, shape: Shape): Modifier = when (appearance) {
    ThemeAppearance.Light -> shadow(
        ClusterLightElevation, shape, clip = false,
        ambientColor = ClusterLightAmbientShadow, spotColor = ClusterLightSpotShadow,
    )
    ThemeAppearance.Dark -> shadow(ClusterDarkElevation, shape, clip = false)
    ThemeAppearance.Amoled -> this
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ClusterSelector(
    clusters: List<String>, pager: PagerState, settingsOpen: Boolean,
    onSettings: () -> Unit, modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val appearance = LocalThemeAppearance.current
    val reduced = LocalReducedMotion.current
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
    val settingsContainerColor by animateColorAsState(
        if (settingsOpen) colors.secondaryContainer else colors.surfaceContainerHigh,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "CPU Stats settings container",
    )
    val settingsContentColor by animateColorAsState(
        if (settingsOpen) colors.onSecondaryContainer else colors.onSurfaceVariant,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "CPU Stats settings content",
    )
    val minimumWidth = 64.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)

    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.widthIn(max = ClusterBarMaxWidth).fillMaxWidth(),
            horizontalArrangement = if (clusters.isEmpty()) Arrangement.End else Arrangement.spacedBy(Space.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (clusters.isNotEmpty()) {
                BoxWithConstraints(Modifier.weight(1f)) {
                    val capacity = (maxWidth / minimumWidth).toInt().coerceAtLeast(1)
                    val rowCount = (clusters.size + capacity - 1) / capacity
                    val columns = (clusters.size + rowCount - 1) / rowCount
                    val shape = if (rowCount == 1) CircleShape else MaterialTheme.shapes.extraLarge
                    Surface(
                        modifier = Modifier.fillMaxWidth()
                            .floatingBarShadow(appearance, shape)
                            .scrollable(
                                state = swipeState, orientation = Orientation.Horizontal, enabled = clusters.size > 1,
                                reverseDirection = ScrollableDefaults.reverseDirection(
                                    LocalLayoutDirection.current, Orientation.Horizontal, false,
                                ),
                                flingBehavior = PagerDefaults.flingBehavior(pager),
                                interactionSource = interaction,
                            )
                            .motionFrameRate(selection.inMotion),
                        shape = shape,
                        color = colors.surfaceContainerHigh,
                    ) {
                        Box(Modifier.fillMaxWidth()) {
                            if (!reduced) Canvas(Modifier.matchParentSize().graphicsLayer()) {
                                val position = selection.position.coerceIn(0f, clusters.lastIndex.toFloat())
                                val index = position.toInt()
                                val from = bounds[index] ?: return@Canvas
                                val to = bounds[(index + 1).coerceAtMost(clusters.lastIndex)] ?: from
                                drawExpressiveSelection(
                                    colors.secondaryContainer, from, to, position - index, horizontalInset = Space.xs,
                                )
                            }
                            FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = columns) {
                                clusters.forEachIndexed { index, name ->
                                    val selected = (selection.requestedPage ?: pager.currentPage) == index
                                    val highlight = if (reduced) Modifier.fadeTabSelection(selected, Space.xs)
                                        else Modifier.onPlaced { bounds[index] = Rect(it.positionInParent(), it.size.toSize()) }
                                    Box(
                                        Modifier.weight(1f).fillMaxRowHeight().heightIn(min = ClusterBarHeight)
                                            .then(highlight)
                                            .selectable(
                                                selected, interactionSource = null, indication = null, role = Role.Tab,
                                                onClick = { selection.select(index) },
                                            )
                                            .padding(horizontal = Space.s, vertical = Space.xs),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            name,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                                            textAlign = TextAlign.Center,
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
            FilledTonalIconButton(
                onClick = onSettings,
                modifier = Modifier.size(ClusterBarHeight).floatingBarShadow(appearance, CircleShape),
                shapes = IconButtonDefaults.shapes(shape = CircleShape, pressedShape = MaterialTheme.shapes.medium),
                colors = IconButtonDefaults.filledTonalIconButtonColors(
                    containerColor = settingsContainerColor,
                    contentColor = settingsContentColor,
                ),
            ) {
                Icon(
                    Icons.Rounded.Settings,
                    stringResource(R.string.settings),
                    Modifier.size(20.dp).graphicsLayer { rotationZ = settingsRotation },
                )
            }
        }
    }
}
