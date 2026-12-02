package io.github.kernelpilot.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.theme.Space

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
) {
    val action = if (onDetails == null) Modifier else
        Modifier.heightIn(min = 48.dp).clickable(onClickLabel = detailsLabel, onClick = onDetails)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = horizontalPadding).then(action).padding(bottom = bottomPadding)) {
        val contextWidth = maxWidth * 0.45f
        val secondary = MaterialTheme.colorScheme.onSurfaceVariant
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            Text(
                title, Modifier.weight(1f).alignByBaseline().semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
            )
            if (context != null || onDetails != null) {
                Row(
                    Modifier.widthIn(max = contextWidth).alignByBaseline(),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (context != null) Text(
                        context, Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall, color = secondary, textAlign = TextAlign.End,
                    )
                    if (onDetails != null) Icon(Icons.Rounded.Info, detailsLabel, Modifier.size(16.dp), tint = secondary)
                }
            }
        }
    }
}
