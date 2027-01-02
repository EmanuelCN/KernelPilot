package io.github.kernelpilot.ui.theme

import android.content.Context
import android.os.Build
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.wallpaperAccent

/**
 * Fallback palettes (Android < 12 or dynamic color off), built from one teal-green seed so the
 * app keeps a recognisable identity. All Material color roles are set, including surface containers.
 */
private val LightScheme = lightColorScheme(
    primary = Color(0xFF006B57), onPrimary = Color.White, primaryContainer = Color(0xFF8DF5D7), onPrimaryContainer = Color(0xFF002019),
    secondary = Color(0xFF4B635B), onSecondary = Color.White, secondaryContainer = Color(0xFFCDE8DE), onSecondaryContainer = Color(0xFF072019),
    tertiary = Color(0xFF426278), onTertiary = Color.White, tertiaryContainer = Color(0xFFC7E7FF), onTertiaryContainer = Color(0xFF001E2E),
    error = Color(0xFFBA1A1A), onError = Color.White, errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF5FBF7), onBackground = Color(0xFF171D1A), surface = Color(0xFFF5FBF7), onSurface = Color(0xFF171D1A),
    surfaceVariant = Color(0xFFDBE5DF), onSurfaceVariant = Color(0xFF3F4945), outline = Color(0xFF6F7975), outlineVariant = Color(0xFFBFC9C4),
    inverseSurface = Color(0xFF2C3230), inverseOnSurface = Color(0xFFECF2EE), inversePrimary = Color(0xFF71D8BB),
    surfaceDim = Color(0xFFD6DBD8), surfaceBright = Color(0xFFF5FBF7), surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFEFF5F1), surfaceContainer = Color(0xFFE9EFEB), surfaceContainerHigh = Color(0xFFE4EAE6),
    surfaceContainerHighest = Color(0xFFDEE4E0), scrim = Color.Black,
)

private val DarkScheme = darkColorScheme(
    primary = Color(0xFF71D8BB), onPrimary = Color(0xFF00382C), primaryContainer = Color(0xFF005141), onPrimaryContainer = Color(0xFF8DF5D7),
    secondary = Color(0xFFB2CCC2), onSecondary = Color(0xFF1D352E), secondaryContainer = Color(0xFF344C44), onSecondaryContainer = Color(0xFFCDE8DE),
    tertiary = Color(0xFFAACBE4), onTertiary = Color(0xFF113448), tertiaryContainer = Color(0xFF2A4A5F), onTertiaryContainer = Color(0xFFC7E7FF),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005), errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1512), onBackground = Color(0xFFDEE4E0), surface = Color(0xFF0F1512), onSurface = Color(0xFFDEE4E0),
    surfaceVariant = Color(0xFF3F4945), onSurfaceVariant = Color(0xFFBFC9C4), outline = Color(0xFF89938E), outlineVariant = Color(0xFF3F4945),
    inverseSurface = Color(0xFFDEE4E0), inverseOnSurface = Color(0xFF2C3230), inversePrimary = Color(0xFF006B57),
    surfaceDim = Color(0xFF0F1512), surfaceBright = Color(0xFF353B38), surfaceContainerLowest = Color(0xFF0A0F0D),
    surfaceContainerLow = Color(0xFF171D1A), surfaceContainer = Color(0xFF1B211E), surfaceContainerHigh = Color(0xFF252B29),
    surfaceContainerHighest = Color(0xFF303634), scrim = Color.Black,
)

/** Spacing scale; screens use these instead of ad-hoc numbers. */
object Space {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    /** Gap between segmented list items. */
    val segment = 2.dp
    /** Side margin of content. */
    val gutter = 16.dp
}

/** Semantic extras not covered by Material color roles (charts, status). */
@Immutable
data class Extended(
    val chartLine: Color,
    val chartAlternate: Color,
    val chartFill: Color,
    val chartGrid: Color,
    val batteryScreenOn: Color,
    val batteryPluggedIn: Color,
    val success: Color,
    val warning: Color,
    val floatingNavigationContainer: Color,
    val mono: TextStyle,
    val monoSmall: TextStyle,
)

val LocalExtended = staticCompositionLocalOf<Extended> { error("No theme") }
internal enum class ThemeAppearance { Light, Dark, Amoled }
internal val LocalThemeAppearance = staticCompositionLocalOf { ThemeAppearance.Light }
internal val LocalLauncherAccent = staticCompositionLocalOf { Accent.ORIGINAL }

private val manualSchemes = mutableMapOf<Pair<Accent, ThemeAppearance>, ColorScheme>()

internal fun manualColorScheme(appearance: ThemeAppearance, accent: Accent, seed: Color): ColorScheme =
    synchronized(manualSchemes) {
        manualSchemes.getOrPut(accent to appearance) {
            val dark = appearance != ThemeAppearance.Light
            val base = if (dark) DarkScheme else LightScheme
            val palette = if (accent == Accent.ORIGINAL) base else accentColorScheme(seed, base, dark)
            appearanceColorScheme(palette, appearance, originalLightSurfaces = accent == Accent.ORIGINAL)
        }
    }

private fun appearanceColorScheme(palette: ColorScheme, appearance: ThemeAppearance, originalLightSurfaces: Boolean) =
    when {
        appearance == ThemeAppearance.Amoled -> amoledColorScheme(palette)
        appearance == ThemeAppearance.Light && originalLightSurfaces -> palette.copy(
            surfaceContainerLow = lerp(palette.surface, palette.onSurface, 0.055f),
            surfaceContainer = lerp(palette.surface, palette.onSurface, 0.085f),
            surfaceContainerHigh = lerp(palette.surface, palette.onSurface, 0.11f),
            surfaceContainerHighest = lerp(palette.surface, palette.onSurface, 0.145f),
            outlineVariant = lerp(palette.outlineVariant, palette.onSurface, 0.16f),
        )
        else -> palette
    }

private fun manualColorScheme(context: Context, appearance: ThemeAppearance, accent: Accent): ColorScheme =
    manualColorScheme(appearance, accent, Color(context.getColor(accent.swatch)))

object AppTheme {
    val ext: Extended @Composable get() = LocalExtended.current
}

@Composable
internal fun KernelTheme(
    appearance: ThemeAppearance,
    dynamic: Boolean,
    accent: Accent,
    wallpaperRevision: Int,
    reduceAppMotion: Boolean,
    systemRemovesAnimations: Boolean,
    predictiveBackAnimations: Boolean = true,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val configuration = LocalConfiguration.current
    val dark = appearance != ThemeAppearance.Light
    val amoled = appearance == ThemeAppearance.Amoled
    val (scheme, launcherAccent) = if (dynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val icon = remember(ctx, configuration, wallpaperRevision) { wallpaperAccent(ctx) }
        val palette = remember(ctx, configuration, wallpaperRevision, dark) {
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        }
        val effectiveScheme = remember(palette, appearance) {
            appearanceColorScheme(palette, appearance, originalLightSurfaces = true)
        }
        effectiveScheme to icon
    } else {
        remember(ctx, appearance, accent) { manualColorScheme(ctx, appearance, accent) } to accent
    }
    val reduceMotion = reduceAppMotion || systemRemovesAnimations
    val ext = remember(scheme, appearance) {
        val alternate = if (amoled) amoledChartAlternate(scheme) else scheme.tertiary
        val screenOn = if (dark) Color(0xFF75B9FF) else Color(0xFF1765A1)
        val pluggedIn = if (dark) Color(0xFFF2BD64) else Color(0xFF935A00)
        val success = if (dark) Color(0xFF7DDC9A) else Color(0xFF1E6B36)
        val warning = if (dark) Color(0xFFF5C26B) else Color(0xFF7A5900)
        Extended(
            chartLine = scheme.primary,
            chartAlternate = alternate,
            chartFill = scheme.primary.copy(alpha = if (amoled) 0.15f else 0.22f),
            chartGrid = scheme.outlineVariant.copy(alpha = if (amoled) 0.95f else 0.6f),
            batteryScreenOn = if (amoled) screenOn.amoledAccent() else screenOn,
            batteryPluggedIn = if (amoled) pluggedIn.amoledAccent() else pluggedIn,
            success = if (amoled) success.amoledAccent() else success,
            warning = if (amoled) warning.amoledAccent() else warning,
            floatingNavigationContainer = if (amoled) scheme.surfaceContainerHigh
                else if (dark) scheme.surfaceContainer
                else scheme.surfaceContainerHigh,
            mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp),
            monoSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium),
        )
    }
    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = remember(reduceMotion) { if (reduceMotion) MotionScheme.standard() else AppMotionScheme() },
        typography = Typography(
            titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
            bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
            labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        ),
        shapes = Shapes(
            extraSmall = RoundedCornerShape(5.dp),
            small = RoundedCornerShape(8.dp),
            medium = RoundedCornerShape(12.dp),
            large = RoundedCornerShape(16.dp),
            extraLarge = RoundedCornerShape(20.dp),
        ),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalExtended provides ext,
            LocalThemeAppearance provides appearance,
            LocalLauncherAccent provides launcherAccent,
            LocalReducedMotion provides reduceMotion,
            LocalSystemRemovesAnimations provides systemRemovesAnimations,
            LocalPredictiveBack provides (predictiveBackAnimations && !systemRemovesAnimations),
        ) {
            content()
        }
    }
}

/** Accessor kept short for call sites. */
val colors @Composable get() = MaterialTheme.colorScheme
