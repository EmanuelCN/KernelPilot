package io.github.kernelpilot

import android.Manifest
import android.app.ActivityManager.TaskDescription
import android.app.Application
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.ViewTreeObserver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.core.view.WindowCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.kernelpilot.boot.BootDisabledAlert
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.ThemeMode
import io.github.kernelpilot.monitor.monitorPreferences
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.ui.nav.AppShell
import io.github.kernelpilot.ui.nav.Dashboard
import io.github.kernelpilot.ui.nav.ShortcutDestination
import io.github.kernelpilot.ui.nav.floatingShortcuts
import io.github.kernelpilot.ui.nav.homeShortcut
import io.github.kernelpilot.ui.nav.startPages
import io.github.kernelpilot.ui.screens.AppUpdateDialog
import io.github.kernelpilot.ui.screens.LocalOpenAppUpdate
import io.github.kernelpilot.ui.theme.KernelTheme
import io.github.kernelpilot.ui.theme.SystemMotionScale
import io.github.kernelpilot.ui.theme.ThemeAppearance
import io.github.kernelpilot.update.OPEN_APP_UPDATE
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class KernelPilotApp : Application() {
    internal lateinit var launcherAccent: LauncherAccent
        private set

    override fun onCreate() {
        super.onCreate()
        val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else runCatching {
            File("/proc/self/cmdline").readText().substringBefore('\u0000')
        }.getOrNull()
        // The battery service initializes its own dependencies, without the UI and root graph.
        if (processName == packageName + MonitorService.PROCESS_SUFFIX) {
            launcherAccent = LauncherAccent(this, Settings(this).monitorPreferences,
                CoroutineScope(SupervisorJob() + Dispatchers.Default), updateLauncher = false)
            return
        }
        initGraph(this)
        launcherAccent = LauncherAccent(this, graph.settingsSnapshot, graph.scope)
        Channels.ensure(this)
        graph.scope.launch { BootDisabledAlert.observe(this@KernelPilotApp) }
        graph.scope.launch {
            try {
                graph.scripts.initializeTiles()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("ScriptTile", "Could not initialize script tile components", e)
            }
        }
        // Keep the shared monitor interval in sync with the setting.
        graph.scope.launch { graph.settings.flow(Settings.refreshMs).collect { graph.monitor.intervalMs.value = it } }
        graph.scope.launch {
            graph.settings.flow(Settings.automaticAppUpdates).collect { enabled ->
                graph.appUpdates.schedule(enabled)
                if (enabled && graph.activityVisible.value) graph.appUpdates.checkAutomatically()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::launcherAccent.isInitialized) launcherAccent.refreshWallpaper()
    }
}

class MainActivity : ComponentActivity() {
    private var overlayMenu by mutableStateOf<OverlayTile?>(null)
    private var homeMenu by mutableStateOf<ShortcutDestination?>(null)
    private var openBootSettings by mutableStateOf(false)
    private var updateDialog by mutableStateOf<Boolean?>(null)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        graph.search.configurationChanged(newConfig)
    }

    override fun onStart() {
        super.onStart()
        graph.search.configurationChanged(resources.configuration)
        (application as KernelPilotApp).launcherAccent.refreshWallpaper()
        graph.onForeground()
    }

    override fun onResume() {
        super.onResume()
        graph.activityVisible.value = true
        MonitorService.startIfEnabled(this)
        lifecycleScope.launch { graph.appUpdates.checkAutomatically() }
    }

    override fun onPause() {
        graph.activityVisible.value = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == BootDisabledAlert.OPEN) {
            overlayMenu = null
            homeMenu = null
            openBootSettings = true
        }
        if (intent.action == OPEN_APP_UPDATE) openUpdateFromNotification()
        intent.homeShortcut()?.let {
            overlayMenu = null
            homeMenu = it
        }
        OverlayTile.entries.firstOrNull { it.menuAction == intent.action }?.let {
            homeMenu = null
            overlayMenu = it
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_OVERLAY_MENU, overlayMenu?.menuAction)
        outState.putString("home_menu", homeMenu?.id)
        outState.putBoolean(BootDisabledAlert.OPEN, openBootSettings)
        updateDialog?.let { outState.putBoolean(OPEN_APP_UPDATE, it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launcherIconAccent.collect(::applySystemIcon)
            }
        }
        openBootSettings = savedInstanceState?.getBoolean(BootDisabledAlert.OPEN) ?: (intent.action == BootDisabledAlert.OPEN)
        val menuAction = if (savedInstanceState == null) intent.action else savedInstanceState.getString(STATE_OVERLAY_MENU)
        overlayMenu = OverlayTile.entries.firstOrNull { it.menuAction == menuAction }
        homeMenu = if (savedInstanceState == null) intent.homeShortcut()
            else floatingShortcuts.firstOrNull { it.id == savedInstanceState.getString("home_menu") }
        if (savedInstanceState?.containsKey(OPEN_APP_UPDATE) == true) {
            updateDialog = savedInstanceState.getBoolean(OPEN_APP_UPDATE)
        } else if (savedInstanceState == null && intent.action == OPEN_APP_UPDATE) {
            openUpdateFromNotification()
        }
        val decor = window.decorView
        val insets = WindowCompat.getInsetsController(window, decor)
        var firstFrameReady = false
        // Keep Android's starting window until the first frame uses the saved appearance.
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!firstFrameReady) return false
                decor.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
        val motionScale = SystemMotionScale(contentResolver)
        lifecycle.addObserver(motionScale)
        val recomposer = decor.createLifecycleAwareWindowRecomposer(motionScale, lifecycle)
        setContent(parent = recomposer) {
            val preferences = graph.settingsSnapshot.collectAsStateWithLifecycle()
            val appearance by remember(preferences) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val saved = preferences.value ?: return@derivedStateOf null
                    saved.appearance()
                }
            }
            val (theme, dynamic, accent, reduceAppMotion, predictiveBack) = appearance ?: return@setContent
            val wallpaperRevision = if (dynamic && supportsWallpaperColors) {
                (application as KernelPilotApp).launcherAccent.wallpaperRevision.collectAsStateWithLifecycle().value
            } else 0
            val start = remember {
                preferences.value?.get(Settings.startPage.key) ?: Settings.startPage.default
            }
            // Notifications carry boot results, battery stats and flashing alerts (Android 13+ asks once).
            val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted) {
                    BootDisabledAlert.refresh(this@MainActivity)
                    lifecycleScope.launch { graph.appUpdates.checkAutomatically() }
                }
            }
            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    notify.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val effective = theme.effectiveAppearance()
            KernelTheme(
                effective, dynamic, accent, wallpaperRevision, reduceAppMotion,
                motionScale.scaleFactor == 0f, predictiveBack,
            ) {
                val surface = MaterialTheme.colorScheme.surface
                SideEffect {
                    val light = effective == ThemeAppearance.Light
                    insets.isAppearanceLightStatusBars = light
                    insets.isAppearanceLightNavigationBars = light
                    if (Build.VERSION.SDK_INT >= 29) {
                        window.isNavigationBarContrastEnforced = effective != ThemeAppearance.Amoled
                    }
                    val background = surface.toArgb()
                    if ((decor.background as? ColorDrawable)?.color != background) {
                        window.setBackgroundDrawable(background.toDrawable())
                    }
                    firstFrameReady = true
                }
                Surface(Modifier.fillMaxSize(), color = surface) {
                    CompositionLocalProvider(LocalOpenAppUpdate provides { force -> updateDialog = force }) {
                        AppShell(startPages[start] ?: Dashboard, overlayMenu, { overlayMenu = null },
                            homeMenu, { homeMenu = null }, openBootSettings) {
                            openBootSettings = false
                            graph.scope.launch { graph.settings.set(Settings.bootAlertPending, false) }
                        }
                        updateDialog?.let { force -> AppUpdateDialog(force) { updateDialog = null } }
                    }
                }
            }
        }
    }

    private fun openUpdateFromNotification() {
        graph.appUpdates.dismissNotification()
        updateDialog = false
    }

    @Suppress("DEPRECATION")
    private fun applySystemIcon(accent: Accent) {
        val task = when {
            Build.VERSION.SDK_INT >= 33 -> TaskDescription.Builder().setIcon(accent.icon).build()
            Build.VERSION.SDK_INT >= 28 -> TaskDescription(null, accent.icon, 0)
            else -> TaskDescription(null, getDrawable(accent.icon)?.toBitmap(96, 96))
        }
        setTaskDescription(task)
        if (Build.VERSION.SDK_INT >= 31) splashScreen.setSplashScreenTheme(accent.splashTheme)
    }

    companion object {
        private const val STATE_OVERLAY_MENU = "overlay_menu"
    }
}

internal data class Appearance(
    val theme: ThemeMode,
    val dynamic: Boolean,
    val accent: Accent,
    val reduceMotion: Boolean,
    val predictiveBack: Boolean,
)

internal fun Preferences.appearance() = Appearance(
    theme = ThemeMode.fromId(this[Settings.theme.key]),
    dynamic = this[Settings.dynamicColor.key] ?: Settings.dynamicColor.default,
    accent = Accent.fromId(this[Settings.accentColor.key]),
    reduceMotion = this[Settings.reduceAppMotion.key] ?: Settings.reduceAppMotion.default,
    predictiveBack = this[Settings.predictiveBackAnimations.key]
        ?: Settings.predictiveBackAnimations.default,
)

@Composable
internal fun ThemeMode.effectiveAppearance() = when (this) {
    ThemeMode.AMOLED -> ThemeAppearance.Amoled
    ThemeMode.DARK -> ThemeAppearance.Dark
    ThemeMode.LIGHT -> ThemeAppearance.Light
    ThemeMode.SYSTEM -> if (isSystemInDarkTheme()) ThemeAppearance.Dark else ThemeAppearance.Light
}
