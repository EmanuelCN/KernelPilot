package io.github.kernelpilot.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import kotlin.math.cos
import kotlin.math.sin

/** Build Material roles from five OKLab tonal palettes with restrained surface chroma. */
internal fun accentColorScheme(seed: Color, base: ColorScheme, dark: Boolean): ColorScheme {
    val lab = seed.convert(ColorSpaces.Oklab)
    val primary = TonalPalette(lab, chroma = 1.4f)
    val secondary = TonalPalette(lab, chroma = 0.55f)
    val tertiary = TonalPalette(lab, chroma = 0.75f, hueShift = 60.0)
    val neutral = TonalPalette(lab, chroma = 0.10f)
    val neutralVariant = TonalPalette(lab, chroma = 0.21f)

    fun role(light: Float, night: Float) = if (dark) night else light
    val accentTone = role(0.43f, 0.81f)
    val onAccent = role(1f, 0.25f)
    val container = role(0.92f, 0.35f)
    val onContainer = role(0.25f, 0.92f)
    val surface = neutral.tone(role(0.98f, 0.17f))
    val onSurface = neutral.tone(role(0.20f, 0.91f))
    val primaryColor = primary.tone(accentTone)

    return base.copy(
        primary = primaryColor,
        onPrimary = primary.tone(onAccent),
        primaryContainer = primary.tone(container),
        onPrimaryContainer = primary.tone(onContainer),
        secondary = secondary.tone(accentTone),
        onSecondary = secondary.tone(onAccent),
        secondaryContainer = secondary.tone(role(0.91f, 0.42f)),
        onSecondaryContainer = secondary.tone(onContainer),
        tertiary = tertiary.tone(accentTone),
        onTertiary = tertiary.tone(onAccent),
        tertiaryContainer = tertiary.tone(container),
        onTertiaryContainer = tertiary.tone(onContainer),
        background = surface,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceTint = primaryColor,
        surfaceVariant = neutralVariant.tone(role(0.90f, 0.34f)),
        onSurfaceVariant = neutralVariant.tone(role(0.38f, 0.81f)),
        outline = neutralVariant.tone(role(0.51f, 0.64f)),
        outlineVariant = neutralVariant.tone(role(0.75f, 0.42f)),
        inverseSurface = neutral.tone(role(0.30f, 0.91f)),
        inverseOnSurface = neutral.tone(role(0.94f, 0.28f)),
        inversePrimary = primary.tone(role(0.81f, 0.43f)),
        surfaceDim = neutral.tone(role(0.88f, 0.17f)),
        surfaceBright = neutral.tone(role(0.98f, 0.37f)),
        surfaceContainerLowest = neutral.tone(role(1f, 0.13f)),
        surfaceContainerLow = neutral.tone(role(0.95f, 0.22f)),
        surfaceContainer = neutral.tone(role(0.93f, 0.25f)),
        surfaceContainerHigh = neutral.tone(role(0.91f, 0.29f)),
        surfaceContainerHighest = neutral.tone(role(0.89f, 0.33f)),
        primaryFixed = primary.tone(0.92f),
        primaryFixedDim = primary.tone(0.81f),
        onPrimaryFixed = primary.tone(0.25f),
        onPrimaryFixedVariant = primary.tone(0.35f),
        secondaryFixed = secondary.tone(0.92f),
        secondaryFixedDim = secondary.tone(0.81f),
        onSecondaryFixed = secondary.tone(0.25f),
        onSecondaryFixedVariant = secondary.tone(0.35f),
        tertiaryFixed = tertiary.tone(0.92f),
        tertiaryFixedDim = tertiary.tone(0.81f),
        onTertiaryFixed = tertiary.tone(0.25f),
        onTertiaryFixedVariant = tertiary.tone(0.35f),
    )
}

private class TonalPalette(lab: Color, chroma: Float, hueShift: Double = 0.0) {
    private val angle = Math.toRadians(hueShift)
    private val a = (lab.green * cos(angle) - lab.blue * sin(angle)).toFloat() * chroma
    private val b = (lab.green * sin(angle) + lab.blue * cos(angle)).toFloat() * chroma

    fun tone(lightness: Float): Color {
        val scale = minOf(1f, 3f * lightness, 3f * (1f - lightness))
        return Color(lightness, a * scale, b * scale, colorSpace = ColorSpaces.Oklab).convert(ColorSpaces.Srgb)
    }
}
