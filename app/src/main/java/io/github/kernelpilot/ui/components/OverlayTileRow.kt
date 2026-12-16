package io.github.kernelpilot.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.ui.theme.LocalSystemRemovesAnimations
import io.github.kernelpilot.ui.theme.Space

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OverlaySettingRow(
    icon: ImageVector,
    label: String,
    supporting: String,
    actionWidth: Dp,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val measure = rememberTextMeasurer()
    val labelWidth = with(LocalDensity.current) {
        maxOf(measure.measure(label, typography.labelLarge, softWrap = false).size.width,
            measure.measure(supporting, typography.bodySmall, softWrap = false).size.width).toDp()
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fitsOnOneRow = maxWidth >= 18.dp + Space.s + labelWidth + Space.s + actionWidth
        FlowRow(
            modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.s, Alignment.End),
            itemVerticalAlignment = Alignment.CenterVertically,
            maxItemsInEachRow = if (fitsOnOneRow) 2 else 1,
        ) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(Space.s),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                Column {
                    Text(label, style = typography.labelLarge)
                    Text(supporting, style = typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            action()
        }
    }
}

@Composable
internal fun overlaySettingActionWidth(selectorLabel: String = ""): Dp {
    val labels = listOf(selectorLabel, stringResource(R.string.overlay_tile_add),
        stringResource(R.string.overlay_tile_added))
    val measure = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    val labelWidth = with(LocalDensity.current) {
        labels.maxOf { measure.measure(it, style, softWrap = false).size.width }.toDp()
    }
    return maxOf(ButtonDefaults.MinWidth, labelWidth + Space.m + Space.s + Space.xs + 14.dp)
}

@Composable
internal fun OverlaySettingButton(
    width: Dp,
    onClick: () -> Unit,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.widthIn(min = width),
        enabled = enabled,
        contentPadding = PaddingValues(start = Space.m, end = Space.s, top = Space.xs, bottom = Space.xs),
        content = content,
    )
}

@Composable
internal fun OverlayTileRow(overlay: OverlayTile, actionWidth: Dp = overlaySettingActionWidth()) {
    val context = LocalContext.current
    val settings = graph.settingsSnapshot.collectAsStateWithLifecycle()
    val added by remember(overlay, settings) { derivedStateOf { overlay.isAdded(settings.value) } }
    var requesting by remember(overlay) { mutableStateOf(false) }
    var showManual by remember(overlay) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val removeAnimations = LocalSystemRemovesAnimations.current

    OverlaySettingRow(
        Icons.Rounded.Widgets,
        stringResource(R.string.overlay_tile_title),
        stringResource(if (added) R.string.overlay_tile_available else overlay.subtitle),
        actionWidth,
    ) {
        AnimatedContent(
            targetState = added,
            transitionSpec = {
                if (removeAnimations) EnterTransition.None togetherWith ExitTransition.None
                else fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
            },
            label = "Quick Settings tile confirmation",
        ) { confirmed ->
            if (confirmed) {
                Row(
                    Modifier.widthIn(min = actionWidth).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(Space.xs, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(14.dp),
                        tint = colors.onSurfaceVariant)
                    Text(stringResource(R.string.overlay_tile_added), style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant)
                }
            } else {
                OverlaySettingButton(
                    width = actionWidth,
                    onClick = {
                        requesting = true
                        overlay.requestAdd(context, manual = {
                            requesting = false
                            showManual = true
                        }) { requesting = false }
                    },
                    enabled = !requesting && !added,
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                    Text(stringResource(R.string.overlay_tile_add), Modifier.padding(start = Space.xs), softWrap = false)
                }
            }
        }
    }

    if (showManual) {
        AppDialog(
            onDismissRequest = { showManual = false },
            title = { Text(stringResource(R.string.overlay_tile_manual_title)) },
            text = { Text(stringResource(R.string.overlay_tile_manual_steps, stringResource(overlay.label))) },
            confirmButton = {
                TextButton(onClick = { showManual = false }) { Text(stringResource(R.string.done)) }
            },
        )
    }
}
