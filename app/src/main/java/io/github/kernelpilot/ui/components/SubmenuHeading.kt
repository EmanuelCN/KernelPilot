package io.github.kernelpilot.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.theme.Space
import kotlin.math.roundToInt

@Composable
internal fun Modifier.submenuInsets() =
    windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))

@Composable
internal fun SubmenuScaffold(
    floatingActionButton: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    ScreenScaffold(
        modifier = Modifier.submenuInsets(),
        floatingActionButton = floatingActionButton,
        content = content,
    )
}

@Composable
internal fun SubmenuHeading(
    title: String,
    context: String? = null,
    horizontalPadding: Dp = Space.gutter,
    detailsLabel: String? = null,
    onDetails: (() -> Unit)? = null,
    bottomPadding: Dp = Space.m,
    expandContext: Boolean = false,
) {
    val action = if (onDetails == null) Modifier else
        Modifier.heightIn(min = 48.dp).clickable(onClickLabel = detailsLabel, onClick = onDetails)
    val headingModifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPadding).then(action).padding(bottom = bottomPadding)
    if (context == null && onDetails == null) {
        Text(
            title,
            headingModifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
        )
    } else {
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        Layout(
            modifier = headingModifier,
            content = {
                Text(
                    title,
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineSmall,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (context != null) Text(
                        context, Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall, color = secondary, textAlign = TextAlign.End,
                    )
                    if (onDetails != null) Icon(Icons.Rounded.Info, detailsLabel, Modifier.size(16.dp), tint = secondary)
                }
            },
        ) { measurables, constraints ->
            val gap = Space.s.roundToPx()
            val defaultWidth = (constraints.maxWidth * 0.45f).roundToInt()
            val detailMaxWidth = if (expandContext) {
                val titleWidth = measurables[0].maxIntrinsicWidth(constraints.maxHeight)
                maxOf(defaultWidth, constraints.maxWidth - titleWidth - gap)
            } else defaultWidth
            val detail = measurables[1].measure(
                constraints.copy(minWidth = 0, maxWidth = detailMaxWidth, minHeight = 0),
            )
            val titleMaxWidth = (constraints.maxWidth - detail.width - gap).coerceAtLeast(0)
            val heading = measurables[0].measure(
                constraints.copy(minWidth = 0, maxWidth = titleMaxWidth, minHeight = 0),
            )
            val titleBase = heading[FirstBaseline]
            val detailBase = detail[FirstBaseline]
            val (titleY, detailY) = if (titleBase != AlignmentLine.Unspecified && detailBase != AlignmentLine.Unspecified) {
                val base = maxOf(titleBase, detailBase)
                (base - titleBase) to (base - detailBase)
            } else {
                val h = maxOf(heading.height, detail.height)
                ((h - heading.height) / 2) to ((h - detail.height) / 2)
            }
            val height = maxOf(titleY + heading.height, detailY + detail.height)
            layout(constraints.maxWidth, height) {
                heading.placeRelative(0, titleY)
                detail.placeRelative(constraints.maxWidth - detail.width, detailY)
            }
        }
    }
}
