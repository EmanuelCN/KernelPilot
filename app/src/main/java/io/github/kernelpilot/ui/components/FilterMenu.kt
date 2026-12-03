package io.github.kernelpilot.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kernelpilot.ui.theme.Space
import io.github.kernelpilot.ui.theme.motion

@Composable
internal fun ToolbarButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    contentPadding: PaddingValues = PaddingValues(horizontal = Space.m + Space.xs, vertical = Space.xs),
    content: @Composable RowScope.() -> Unit,
) {
    val shapes = MaterialTheme.shapes
    FilledTonalButton(onClick = onClick, modifier = modifier.heightIn(min = 36.dp),
        shapes = ButtonDefaults.shapes(shape = shapes.medium, pressedShape = shapes.small),
        colors = colors, contentPadding = contentPadding,
        content = content)
}

@Composable
fun <T> FilterMenu(icon: ImageVector, title: String, entries: List<T>,
    selected: T, label: @Composable (T) -> String, modifier: Modifier = Modifier,
    buttonModifier: Modifier = Modifier, onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val transition = motion
    val scheme = MaterialTheme.motionScheme
    Box(modifier) {
        ToolbarButton(onClick = { expanded = true }, modifier = buttonModifier) {
            Icon(icon, null, Modifier.size(18.dp))
            AnimatedContent(title, Modifier.padding(start = Space.xs), label = "Filter label",
                transitionSpec = {
                    transition.fadeThrough().using(SizeTransform(clip = true) { _, _ -> scheme.fastSpatialSpec() })
                },
            ) { text ->
                Text(text, if (text == title) Modifier else Modifier.clearAndSetSemantics {},
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            entries.forEach { entry ->
                DropdownMenuItem(text = { Text(label(entry)) }, onClick = {
                    expanded = false
                    onSelect(entry)
                }, leadingIcon = { if (entry == selected) Icon(Icons.Rounded.Check, null) else Spacer(Modifier.size(24.dp)) })
            }
        }
    }
}
