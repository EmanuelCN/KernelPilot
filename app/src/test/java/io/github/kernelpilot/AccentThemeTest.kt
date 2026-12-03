package io.github.kernelpilot

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.datastore.preferences.core.preferencesOf
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.OverlayPalette
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.decodePreference
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.ui.theme.contrastAgainst
import io.github.kernelpilot.ui.theme.manualColorScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AccentThemeTest {
    // Use the published swatch values to exercise the same seeds without an Android Context.
    private val seeds = mapOf(
        Accent.ORIGINAL to Color(0xFF8CE5CC),
        Accent.BLUE to Color(0xFFA7C8FF),
        Accent.CYAN to Color(0xFF82DEEF),
        Accent.PURPLE to Color(0xFFD1BCFF),
        Accent.PINK to Color(0xFFFFB0D1),
        Accent.RED to Color(0xFFFFB3B7),
        Accent.ORANGE to Color(0xFFFFC18C),
        Accent.AMBER to Color(0xFFEFDB91),
        Accent.GREEN to Color(0xFFB0DB99),
        Accent.NEUTRAL to Color(0xFFD7D7DC),
        Accent.GRAPHITE to Color(0xFFA3ADB9),
    )

    @Test
    fun manualSchemesKeepTextAndIndicatorsReadable() {
        for (appearance in ThemeAppearance.entries) for (accent in Accent.entries - Accent.ORIGINAL) {
            val seed = seeds.getValue(accent)
            val scheme = manualColorScheme(appearance, accent, seed)
            assertSame(scheme, manualColorScheme(appearance, accent, seed))
            with(scheme) {
                val surfaces = listOf(surface, surfaceDim, surfaceBright, surfaceContainerLowest,
                    surfaceContainerLow, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest)
                val pairs = listOf(
                    onBackground to background, onSurfaceVariant to surfaceVariant,
                    onPrimary to primary, onSecondary to secondary, onTertiary to tertiary, onError to error,
                    onPrimaryContainer to primaryContainer, onSecondaryContainer to secondaryContainer,
                    onTertiaryContainer to tertiaryContainer, onErrorContainer to errorContainer,
                    inversePrimary to inverseSurface, inverseOnSurface to inverseSurface,
                ) + surfaces.flatMap { fill -> listOf(onSurface to fill, onSurfaceVariant to fill, primary to fill) }
                for ((text, fill) in pairs) {
                    assertTrue("$appearance ${accent.id} $text on $fill", text.contrastAgainst(fill) >= 4.5f)
                }
                for (fill in surfaces) {
                    assertTrue("$appearance ${accent.id} outline on $fill", outline.contrastAgainst(fill) >= 3f)
                }
            }
        }
    }

    @Test
    fun originalKeepsTheExistingMintPalette() {
        val seed = seeds.getValue(Accent.ORIGINAL)
        assertEquals(Color(0xFF006B57), manualColorScheme(ThemeAppearance.Light, Accent.ORIGINAL, seed).primary)
        assertEquals(Color(0xFF71D8BB), manualColorScheme(ThemeAppearance.Dark, Accent.ORIGINAL, seed).primary)
    }

    @Test
    fun graphiteUsesACoolerPrimaryThanNeutral() {
        for (appearance in ThemeAppearance.entries) {
            fun primary(accent: Accent) = manualColorScheme(appearance, accent, seeds.getValue(accent))
                .primary.convert(ColorSpaces.Oklab)
            val graphite = primary(Accent.GRAPHITE).blue
            val neutral = primary(Accent.NEUTRAL).blue
            assertTrue("$appearance graphite b=$graphite neutral b=$neutral", graphite < neutral)
        }
    }

    @Test
    fun accentBackupAcceptsKnownIdsAndKeepsTheOverlayOverride() {
        for (accent in Accent.entries) {
            assertEquals(accent.id, decodePreference(Settings.accentColor, "s:${accent.id}"))
        }
        assertNull(decodePreference(Settings.accentColor, "s:unknown"))
        assertEquals(Accent.ORIGINAL, Accent.fromId(null))
        val manualAccent = preferencesOf(
            Settings.theme.key to "dark",
            Settings.accentColor.key to "graphite",
            Settings.dynamicColor.key to false,
            Settings.overlayDynamicColor.key to true,
            Settings.overlayKeepsDynamicColor.key to true,
        )
        assertEquals(OverlayPalette(true, "dark"), OverlayPalette.from(manualAccent))
    }
}
