package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import io.github.kernelpilot.ui.components.ToolbarButton
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.theme.Space

@Composable
internal fun batteryListPadding() =
    PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.l)

@Composable
internal fun BatteryFilter(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    ToolbarButton(
        onClick = onClick,
        modifier = modifier.semantics { this.selected = selected },
        contentPadding = PaddingValues(horizontal = Space.m, vertical = Space.xs),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
            contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        ),
    ) {
        Text(label, maxLines = 1, softWrap = false)
    }
}
