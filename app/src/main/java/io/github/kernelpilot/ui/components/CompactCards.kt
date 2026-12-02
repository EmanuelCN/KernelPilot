package io.github.kernelpilot.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion
import io.github.kernelpilot.ui.search.searchCardColor

@Composable
internal fun CompactModeButton(compact: Boolean, label: String, onClick: () -> Unit) {
    val transition = motion
    ToolbarButton(onClick = onClick, modifier = Modifier.widthIn(min = 64.dp).semantics { contentDescription = label }) {
        AnimatedContent(compact, label = "List or grid", transitionSpec = { transition.fadeThrough() }) { grid ->
            Icon(if (grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView, null, Modifier.size(20.dp))
        }
    }
}

@Composable
internal fun CompactCards(
    compact: Boolean,
    state: LazyGridState,
    bottomPadding: Dp = Space.m,
    content: LazyGridScope.() -> Unit,
) {
    val gutter = if (compact) Space.gutter else 0.dp
    LazyVerticalGrid(GridCells.Fixed(if (compact) 2 else 1), Modifier.fillMaxSize(), state = state,
        contentPadding = PaddingValues(start = gutter, end = gutter, top = Space.xxs, bottom = LocalToolbarClearance.current + bottomPadding),
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(if (compact) Space.xs else 0.dp),
        content = content,
    )
}

@Composable
internal fun CompactMetricCard(title: String, value: String, detail: String? = null, uniform: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = searchCardColor(colors.surfaceContainer)) {
        Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
            val overflow = if (uniform) TextOverflow.Ellipsis else TextOverflow.Clip
            Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                minLines = if (uniform) 2 else 1, maxLines = if (uniform) 2 else Int.MAX_VALUE, overflow = overflow)
            Text(value, style = MaterialTheme.typography.titleMediumEmphasized, color = colors.primary,
                maxLines = if (uniform) 1 else Int.MAX_VALUE, overflow = overflow)
            detail?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = if (uniform) 1 else Int.MAX_VALUE, overflow = overflow)
            }
        }
    }
}
