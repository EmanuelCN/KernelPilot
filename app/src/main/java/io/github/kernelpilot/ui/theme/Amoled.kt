package io.github.kernelpilot.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

private val lowest = Color(0xFF080808)
private val card = Color(0xFF101010)
private val elevated = Color(0xFF181818)
private val highest = Color(0xFF242424)
private val bright = Color(0xFF2C2C2C)
private val foreground = Color(0xFFE8E8E8)
private val secondaryText = Color(0xFFB8B8B8)

internal fun amoledColorScheme(palette: ColorScheme): ColorScheme {
    val primary = palette.primary.amoledAccent()
    val secondary = palette.secondary.amoledAccent()
    val tertiary = palette.tertiary.amoledAccent()
    val primaryContainer = palette.primaryContainer.muted().dimmedOnBlack(2.45f)
    val tertiaryContainer = palette.tertiaryContainer.muted().dimmedOnBlack(2.45f)
    val errorContainer = palette.errorContainer.muted().dimmedOnBlack(2.45f)
    // Connected selections need a visible edge against the elevated control surface.
    val selection = palette.secondaryContainer.muted()
        .withContrast(elevated, 3f, secondary)
        .withContrast(foreground, 4.5f, Color.Black)
    val error = palette.error.amoledAccent()
    return palette.copy(
        background = Color.Black,
        onBackground = foreground,
        surface = Color.Black,
        onSurface = foreground,
        onSurfaceVariant = secondaryText,
        surfaceDim = Color.Black,
        surfaceBright = bright,
        surfaceContainerLowest = lowest,
        surfaceContainerLow = Color(0xFF0C0C0C),
        surfaceContainer = card,
        surfaceContainerHigh = elevated,
        surfaceContainerHighest = highest,
        surfaceVariant = highest,
        outline = Color(0xFF858585),
        outlineVariant = Color(0xFF454545),
        inverseSurface = foreground,
        inverseOnSurface = elevated,
        inversePrimary = palette.inversePrimary.withContrast(foreground, 4.5f, lowest),
        primary = primary,
        onPrimary = palette.onPrimary.readableOn(primary),
        primaryContainer = primaryContainer,
        onPrimaryContainer = palette.onPrimaryContainer.readableOn(primaryContainer),
        secondary = secondary,
        onSecondary = palette.onSecondary.readableOn(secondary),
        secondaryContainer = selection,
        onSecondaryContainer = foreground,
        tertiary = tertiary,
        onTertiary = palette.onTertiary.readableOn(tertiary),
        tertiaryContainer = tertiaryContainer,
        onTertiaryContainer = palette.onTertiaryContainer.readableOn(tertiaryContainer),
        error = error,
        onError = palette.onError.readableOn(error),
        errorContainer = errorContainer,
        onErrorContainer = palette.onErrorContainer.readableOn(errorContainer),
        surfaceTint = primary,
    )
}

internal fun amoledChartAlternate(scheme: ColorScheme): Color {
    val primary = scheme.primary.convert(ColorSpaces.Oklab)
    val alternate = scheme.tertiary.convert(ColorSpaces.Oklab)
    val a = primary.green - alternate.green
    val b = primary.blue - alternate.blue
    if (a * a + b * b >= 0.0064f) return scheme.tertiary
    // Keep the wallpaper hue and use a lower tone alongside the dashed series stroke.
    return scheme.tertiary.dimmedOnBlack(5.5f)
}

internal fun Color.amoledAccent(): Color = muted()
    .dimmedOnBlack(7f)
    .withContrast(bright, 4.5f, foreground)

private fun Color.muted(): Color {
    val lab = convert(ColorSpaces.Oklab)
    return Color(lab.red, lab.green * 0.8f, lab.blue * 0.8f, colorSpace = ColorSpaces.Oklab)
        .convert(ColorSpaces.Srgb)
}

private fun Color.dimmedOnBlack(maximum: Float): Color =
    mixUntil(Color.Black) { it.contrastAgainst(Color.Black) <= maximum }

internal fun Color.contrastAgainst(background: Color): Float {
    val foreground = luminance()
    val behind = background.luminance()
    return (maxOf(foreground, behind) + 0.05f) / (minOf(foreground, behind) + 0.05f)
}

private fun Color.readableOn(background: Color): Color {
    if (contrastAgainst(background) >= 4.5f) return this
    if (foreground.contrastAgainst(background) >= 4.5f) return foreground
    if (lowest.contrastAgainst(background) >= 4.5f) return lowest
    return if (Color.Black.contrastAgainst(background) >= 4.5f) Color.Black else Color.White
}

private fun Color.withContrast(background: Color, minimum: Float, target: Color): Color =
    mixUntil(target) { it.contrastAgainst(background) >= minimum }

private inline fun Color.mixUntil(target: Color, accepts: (Color) -> Boolean): Color {
    if (accepts(this)) return this
    var lower = 0f
    var upper = 1f
    repeat(12) {
        val fraction = (lower + upper) / 2f
        if (accepts(lerp(this, target, fraction))) upper = fraction
        else lower = fraction
    }
    return lerp(this, target, upper)
}
