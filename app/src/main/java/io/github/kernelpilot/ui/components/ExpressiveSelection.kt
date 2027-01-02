package io.github.kernelpilot.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.github.kernelpilot.ui.theme.Space

@Composable
internal fun Modifier.fadeTabSelection(selected: Boolean, horizontalInset: Dp = Space.xxs): Modifier {
    val color = MaterialTheme.colorScheme.secondaryContainer
    val opacity = animateFloatAsState(
        if (selected) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec(), label = "Tab selection",
    )
    return drawBehind {
        val alpha = opacity.value.coerceIn(0f, 1f)
        if (alpha > 0f) {
            val bounds = Rect(Offset.Zero, size)
            drawExpressiveSelection(color.copy(alpha = alpha), bounds, bounds, 0f, horizontalInset)
        }
    }
}

/** The tab fill stretches in transit and returns to the same corners and insets at rest. */
internal fun DrawScope.drawExpressiveSelection(
    color: Color, from: Rect, to: Rect, fraction: Float, horizontalInset: Dp = Space.xxs,
) {
    val stretch = 4f * fraction * (1f - fraction)
    val shapeProgress = stretch * stretch
    val extension = Space.xs.toPx() * shapeProgress
    val left = lerp(from.left, to.left, fraction) + horizontalInset.toPx() - extension
    val right = lerp(from.right, to.right, fraction) - horizontalInset.toPx() + extension
    val verticalInset = Space.xs.toPx() + Space.xxs.toPx() * shapeProgress
    val top = lerp(from.top, to.top, fraction) + verticalInset
    val bottom = lerp(from.bottom, to.bottom, fraction) - verticalInset
    if (right > left && bottom > top) {
        val radius = (bottom - top) / 2f
        drawRoundRect(color, Offset(left, top), Size(right - left, bottom - top), CornerRadius(radius))
    }
}
