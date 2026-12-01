package io.github.kernelpilot

import android.Manifest
import android.app.Application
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.monitor.MonitorService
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
        // Keep the shared monitor interval in sync with the setting.
        graph.scope.launch { graph.settings.flow(Settings.refreshMs).collect { graph.monitor.intervalMs.value = it } }
    }
}

class MainActivity : ComponentActivity() {
    override fun onStart() {
        super.onStart()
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

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val preferences by graph.settingsSnapshot.collectAsStateWithLifecycle()
            val theme = preferences?.get(Settings.theme.key) ?: Settings.theme.default
            val dynamic = preferences?.get(Settings.dynamicColor.key) ?: Settings.dynamicColor.default
            val reduceAppMotion = preferences?.get(Settings.reduceAppMotion.key) ?: Settings.reduceAppMotion.default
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
                    start?.let { AppShell(startPages[it] ?: Dashboard) }
                }
            }
        }
    }
}
