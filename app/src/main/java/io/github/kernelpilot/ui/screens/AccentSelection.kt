package io.github.kernelpilot.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlexBox
import androidx.compose.foundation.layout.FlexJustifyContent
import androidx.compose.foundation.layout.FlexWrap
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.ui.components.LauncherIcon
import io.github.kernelpilot.ui.components.Segment
import io.github.kernelpilot.ui.theme.Space

private val SwatchTarget = 48.dp

@Composable
internal fun AccentSelection(selected: Accent, dynamic: Boolean, onSelect: (Accent) -> Unit) {
    val name = stringResource(if (dynamic) R.string.accent_wallpaper else selected.label)
    Segment(2, 6, "", headlineContent = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Space.xxs)) {
                    Text(stringResource(R.string.accent_color), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.accent_color_summary, name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LauncherIcon(44.dp)
            }
            val accents = Accent.entries
            val swatchAlpha = animateFloatAsState(
                targetValue = if (dynamic) 0.42f else 1f,
                animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
                label = "Accent swatch availability",
            )
            FlexBox(
                Modifier.fillMaxWidth().selectableGroup().graphicsLayer { alpha = swatchAlpha.value },
                config = {
                    val width = constraints.maxWidth.toDp()
                    val capacity = ((width + Space.xxs) / (SwatchTarget + Space.xxs)).toInt().coerceIn(1, 6)
                    val rows = (accents.size + capacity - 1) / capacity
                    wrap(FlexWrap.Wrap)
                    maxItemsInEachLine((accents.size + rows - 1) / rows)
                    columnGap(Space.xxs)
                    justifyContent(FlexJustifyContent.Center)
                },
            ) {
                for (accent in accents) {
                    AccentSwatch(accent, checked = !dynamic && accent == selected) { onSelect(accent) }
                }
            }
        }
    })
}

@Composable
private fun AccentSwatch(accent: Accent, checked: Boolean, onSelect: () -> Unit) {
    val name = stringResource(accent.label)
    val color = colorResource(accent.swatch)
    val ring = MaterialTheme.colorScheme.onSurfaceVariant
    val outline = MaterialTheme.colorScheme.outline
    val selection = animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "Accent selection",
    )
    IconToggleButton(
        checked = checked,
        onCheckedChange = { if (it) onSelect() },
        modifier = Modifier.size(SwatchTarget).semantics {
            contentDescription = name
            role = Role.RadioButton
        },
        colors = IconButtonDefaults.iconToggleButtonColors(
            containerColor = Color.Transparent,
            checkedContainerColor = Color.Transparent,
            contentColor = Color.Black,
            checkedContentColor = Color.Black,
        ),
    ) {
        Box(
            Modifier.size(36.dp).drawBehind {
                drawCircle(color, radius = 13.5.dp.toPx())
                drawCircle(outline, radius = 13.5.dp.toPx(), style = Stroke(1.dp.toPx()))
                drawCircle(
                    ring,
                    radius = 17.dp.toPx(),
                    alpha = selection.value.coerceIn(0f, 1f),
                    style = Stroke(2.dp.toPx()),
                )
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(17.dp).graphicsLayer { alpha = selection.value.coerceIn(0f, 1f) },
            )
        }
    }
}
