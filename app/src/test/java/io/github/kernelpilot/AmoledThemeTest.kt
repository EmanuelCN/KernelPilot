package io.github.kernelpilot

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.datastore.preferences.core.preferencesOf
import io.github.kernelpilot.data.OverlayPalette
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.decodePreference
import io.github.kernelpilot.ui.theme.amoledChartAlternate
import io.github.kernelpilot.ui.theme.amoledColorScheme
import io.github.kernelpilot.ui.theme.contrastAgainst
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmoledThemeTest {
    @Test
    fun mutesWallpaperAccentsWhileKeepingTheirHue() {
        val source = darkColorScheme(primary = Color(0xFFF2BE8F), tertiary = Color(0xFFA8D4AE))
        val scheme = amoledColorScheme(source)
        assertTrue(scheme.primary.luminance() < source.primary.luminance())
        assertTrue(scheme.primary.red > scheme.primary.green && scheme.primary.green > scheme.primary.blue)
        val alternate = amoledChartAlternate(scheme)
        assertTrue(alternate.green > alternate.red && alternate.green > alternate.blue)
        assertTrue(alternate.luminance() < source.tertiary.luminance())
        assertEquals(Color.Black, scheme.surface)
        assertEquals(Color.Black, scheme.background)
        val surfaces = with(scheme) {
            listOf(surface, surfaceContainerLowest, surfaceContainerLow, surfaceContainer, surfaceContainerHigh,
                surfaceContainerHighest, surfaceBright)
        }
        assertTrue(surfaces.zipWithNext().all { (lower, higher) -> lower.luminance() < higher.luminance() })
    }

    @Test
    fun liftsLowContrastColorsAndSeparatesMonochromeGraphSeries() {
        val accent = Color(0xFF363636)
        val source = darkColorScheme(
            primary = accent, onPrimary = accent,
            secondary = accent, onSecondary = accent, secondaryContainer = accent,
            tertiary = accent, onTertiary = accent,
            error = accent, onError = accent,
            inversePrimary = Color.White,
        )
        val scheme = amoledColorScheme(source)
        with(scheme) {
            listOf(onSurface, onSurfaceVariant, primary, secondary, tertiary, error).forEach {
                assertTrue(it.contrastAgainst(surfaceBright) >= 4.5f)
            }
            listOf(
                onPrimary to primary, onSecondary to secondary, onTertiary to tertiary, onError to error,
                onPrimaryContainer to primaryContainer, onSecondaryContainer to secondaryContainer,
                onTertiaryContainer to tertiaryContainer, onErrorContainer to errorContainer,
                inversePrimary to inverseSurface, inverseOnSurface to inverseSurface,
            ).forEach { (text, fill) -> assertTrue(text.contrastAgainst(fill) >= 4.5f) }
            assertTrue(outline.contrastAgainst(surfaceBright) >= 3f)
            assertTrue(secondaryContainer.contrastAgainst(surfaceContainerHigh) >= 3f)
            val alternate = amoledChartAlternate(this)
            assertNotEquals(primary, alternate)
            assertTrue(alternate.contrastAgainst(surfaceContainer) >= 4.5f)
            assertEquals(alternate.red, alternate.blue, 0.01f)
        }
    }

    @Test
    fun acceptsAmoledAndLegacyThemeIdsInBackups() {
        for (theme in listOf("system", "light", "dark", "amoled")) {
            assertEquals(theme, decodePreference(Settings.theme, "s:$theme"))
        }
        assertNull(decodePreference(Settings.overlayTheme, "s:amoled"))
    }

    @Test
    fun keepsOverlayPaletteSeparateFromAmoledAndItsDynamicToggle() {
        val saved = preferencesOf(
            Settings.theme.key to "amoled",
            Settings.dynamicColor.key to false,
            Settings.overlayTheme.key to "light",
            Settings.overlayDynamicColor.key to true,
        )
        assertEquals(OverlayPalette(true, "light"), OverlayPalette.from(saved))
        val legacy = preferencesOf(Settings.theme.key to "dark", Settings.dynamicColor.key to false)
        assertEquals(OverlayPalette(false, "dark"), OverlayPalette.from(legacy))
    }
}
