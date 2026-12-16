package io.github.kernelpilot.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.drawable.toBitmap
import io.github.kernelpilot.ui.theme.LocalLauncherAccent

@Composable
internal fun LauncherIcon(size: Dp) {
    val theme = LocalContext.current.theme
    val resources = LocalResources.current
    val resource = LocalLauncherAccent.current.icon
    val pixels = with(LocalDensity.current) { size.roundToPx() }
    val image = remember(resources, theme, LocalConfiguration.current, resource, pixels) {
        resources.getDrawable(resource, theme).toBitmap(pixels, pixels).asImageBitmap()
    }
    Image(image, contentDescription = null, modifier = Modifier.size(size))
}
