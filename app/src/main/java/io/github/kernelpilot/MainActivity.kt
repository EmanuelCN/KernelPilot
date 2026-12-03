package io.github.kernelpilot

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.monitor.OverlayTile
import io.github.kernelpilot.ui.nav.AppShell
import io.github.kernelpilot.ui.nav.Dashboard
import io.github.kernelpilot.ui.nav.startPages
import io.github.kernelpilot.ui.theme.KernelTheme
import kotlinx.coroutines.launch
import java.io.File

class KernelPilotApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val processName = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else runCatching {
            File("/proc/self/cmdline").readText().substringBefore('\u0000')
        }.getOrNull()
        // The battery service initializes its own dependencies, without the UI and root graph.
        if (processName == packageName + MonitorService.PROCESS_SUFFIX) return
        initGraph(this)
        Channels.ensure(this)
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
    }
}

class MainActivity : ComponentActivity() {
    private var overlayMenu by mutableStateOf<OverlayTile?>(null)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        graph.search.configurationChanged(newConfig)
    }

    override fun onStart() {
        super.onStart()
        graph.search.configurationChanged(resources.configuration)
        graph.onForeground()
    }

    override fun onResume() {
        super.onResume()
        graph.activityVisible.value = true
        MonitorService.startIfEnabled(this)
    }

    override fun onPause() {
        graph.activityVisible.value = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        OverlayTile.entries.firstOrNull { it.menuAction == intent.action }?.let { overlayMenu = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_OVERLAY_MENU, overlayMenu?.menuAction)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val menuAction = if (savedInstanceState == null) intent.action else savedInstanceState.getString(STATE_OVERLAY_MENU)
        overlayMenu = OverlayTile.entries.firstOrNull { it.menuAction == menuAction }
        setContent {
            val preferences = graph.settingsSnapshot.collectAsStateWithLifecycle()
            val appearance by remember(preferences) {
                derivedStateOf(structuralEqualityPolicy()) {
                    val saved = preferences.value
                    Appearance(
                        theme = saved?.get(Settings.theme.key) ?: Settings.theme.default,
                        dynamic = saved?.get(Settings.dynamicColor.key) ?: Settings.dynamicColor.default,
                        reduceMotion = saved?.get(Settings.reduceAppMotion.key) ?: Settings.reduceAppMotion.default,
                    )
                }
            }
            val (theme, dynamic, reduceAppMotion) = appearance
            // The start page is read once; null until DataStore answers, which takes a frame.
            val start by produceState<String?>(null) { value = graph.settings.get(Settings.startPage) }
            // Notifications carry boot results, battery stats and flashing alerts (Android 13+ asks once).
            val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    notify.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val dark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            LaunchedEffect(dark) {
                WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = !dark
            }
            KernelTheme(dark, dynamic, reduceAppMotion) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    start?.let { AppShell(startPages[it] ?: Dashboard, overlayMenu) { overlayMenu = null } }
                }
            }
        }
    }

    companion object {
        private const val STATE_OVERLAY_MENU = "overlay_menu"
    }
}

private data class Appearance(val theme: String, val dynamic: Boolean, val reduceMotion: Boolean)
