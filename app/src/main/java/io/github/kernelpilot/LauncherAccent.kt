package io.github.kernelpilot

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.datastore.preferences.core.Preferences
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal val supportsWallpaperColors: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@RequiresApi(Build.VERSION_CODES.S)
internal fun wallpaperAccent(context: Context): Accent {
    val primary = Color(context.getColor(android.R.color.system_accent1_200)).convert(ColorSpaces.Oklab)
    return Accent.entries.minBy { accent ->
        val swatch = Color(context.getColor(accent.swatch)).convert(ColorSpaces.Oklab)
        val lightness = primary.red - swatch.red
        val a = primary.green - swatch.green
        val b = primary.blue - swatch.blue
        lightness * lightness + a * a + b * b
    }
}

internal class LauncherAccent(
    private val context: Context,
    settings: Flow<Preferences?>,
    scope: CoroutineScope,
    updateLauncher: Boolean = true,
) {
    private val revision = MutableStateFlow(0)
    val wallpaperRevision = revision.asStateFlow()
    private val choices = settings.filterNotNull().map { prefs ->
        val dynamic = prefs[Settings.dynamicColor.key] ?: Settings.dynamicColor.default
        Accent.fromId(prefs[Settings.accentColor.key]) to dynamic
    }.distinctUntilChanged()
    val accent = choices.combine(revision) { (manual, dynamic), _ ->
        if (dynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) wallpaperAccent(context) else manual
    }.stateIn(scope, SharingStarted.Eagerly, if (updateLauncher) activeLauncherAccent() else Accent.ORIGINAL)

    init {
        if (updateLauncher) scope.launch {
            @OptIn(FlowPreview::class)
            accent.debounce(300).collect { selected ->
                try {
                    apply(selected)
                } catch (e: RuntimeException) {
                    Log.w("LauncherAccent", "Could not update the launcher entry", e)
                }
            }
        }
    }

    // Wallpaper overlays update the framework resources and dispatch a configuration change.
    // Recheck on foreground entry as well, including after Android has frozen the process.
    fun refreshWallpaper() {
        if (supportsWallpaperColors) revision.update { it + 1 }
    }

    private fun activeLauncherAccent(): Accent {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
        val name = context.packageManager.resolveActivity(launcher, 0)?.activityInfo?.name
        // The enabled alias already reflects the saved selection before DataStore's first emission.
        return Accent.fromId(name?.substringAfterLast('.'))
    }

    private fun apply(accent: Accent) {
        val pm = context.packageManager
        // On older Android versions the first write must leave a launchable entry if interrupted.
        val variants = listOf(accent) + Accent.entries.filter { it != accent }
        val changes = variants.mapNotNull { variant ->
            val component = ComponentName(context.packageName, "io.github.kernelpilot.launcher.${variant.id}")
            val defaultEnabled = variant == Accent.ORIGINAL
            val wanted = variant == accent
            val enabled = when (pm.getComponentEnabledSetting(component)) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> defaultEnabled
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                else -> false
            }
            if (enabled == wanted) return@mapNotNull null
            val state = when {
                wanted == defaultEnabled -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                wanted -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            component to state
        }
        if (changes.isEmpty()) return
        val flags = PackageManager.DONT_KILL_APP
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.setComponentEnabledSettings(changes.map { (component, state) ->
                PackageManager.ComponentEnabledSetting(component, state, flags)
            })
        } else {
            for ((component, state) in changes) pm.setComponentEnabledSetting(component, state, flags)
        }
    }
}

internal val Context.launcherIconAccent get() = (applicationContext as KernelPilotApp).launcherAccent.accent
