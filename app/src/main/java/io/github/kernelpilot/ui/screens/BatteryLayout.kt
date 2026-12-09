package io.github.kernelpilot.ui.screens

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import io.github.kernelpilot.ui.nav.LocalToolbarClearance
import io.github.kernelpilot.ui.theme.Space

@Composable
internal fun batteryListPadding() =
    PaddingValues(top = Space.s, bottom = LocalToolbarClearance.current + Space.l)
