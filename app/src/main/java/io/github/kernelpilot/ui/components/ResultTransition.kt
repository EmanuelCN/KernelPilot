package io.github.kernelpilot.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import io.github.kernelpilot.ui.theme.LocalReducedMotion
import io.github.kernelpilot.ui.theme.motionFrameRate

/** Swap results at the midpoint of a fade-through while keeping one lazy layout and scroll state. */
@Composable
internal fun <T> ResultTransition(
    selection: T,
    modifier: Modifier = Modifier,
    content: @Composable (shown: T, current: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.motionScheme
    val reduceMotion = LocalReducedMotion.current
    val opacity = remember { Animatable(1f) }
    var shown by remember { mutableStateOf(selection) }
    LaunchedEffect(selection, scheme, reduceMotion) {
        if (reduceMotion) {
            shown = selection
            opacity.snapTo(1f)
            return@LaunchedEffect
        }
        if (shown != selection) {
            opacity.animateTo(0f, scheme.fastEffectsSpec())
            shown = selection
        }
        if (opacity.value < 1f) opacity.animateTo(1f, scheme.defaultEffectsSpec())
    }
    val current = shown == selection
    val accessibility = if (current) Modifier else Modifier.clearAndSetSemantics {}
    Box(modifier.then(accessibility).motionFrameRate(opacity.isRunning).graphicsLayer {
        val progress = opacity.value.coerceIn(0f, 1f)
        alpha = progress
        val scale = 0.975f + 0.025f * progress
        scaleX = scale
        scaleY = scale
        transformOrigin = TransformOrigin(0.5f, 0f)
    }) {
        content(shown, current)
    }
}
