package io.github.kernelpilot.monitor

import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.content.IntentCompat
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import io.github.kernelpilot.MainActivity
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.graph
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal enum class OverlayTile(
    val label: Int,
    val icon: Int,
    val subtitle: Int,
    val menuAction: String,
    addedKey: String,
) {
    PERF_MON(R.string.perfmon_qs_label, R.drawable.ic_qs_perfmon, R.string.perfmon_qs_description,
        "io.github.kernelpilot.OPEN_PERFMON", "perfmon_qs_added"),
    RECORDING(R.string.recording_qs_label, R.drawable.ic_qs_recording, R.string.recording_qs_description,
        "io.github.kernelpilot.OPEN_RECORDING_SETUP", "recording_qs_added");

    private val serviceClass get() = when (this) {
        PERF_MON -> PerfMonTileService::class.java
        RECORDING -> RecordingTileService::class.java
    }

    // Track SystemUI reports in device-local settings, outside the user's exported preferences.
    private val addedPref = Pref(booleanPreferencesKey(addedKey), false)
    private var removalVersion = 0
    val added get() = graph.settings.flow(addedPref)

    fun isAdded(prefs: Preferences?) = prefs?.get(addedPref.key) ?: addedPref.default

    fun setAdded(added: Boolean) {
        if (!added) removalVersion++
        graph.scope.launch(start = CoroutineStart.UNDISPATCHED) { graph.settings.set(addedPref, added) }
    }

    fun requestAdd(context: Context, manual: () -> Unit, finished: () -> Unit) {
        if (Build.VERSION.SDK_INT < 33) return manual()
        val statusBar = context.getSystemService(StatusBarManager::class.java) ?: return manual()
        val version = removalVersion
        try {
            statusBar.requestAddTileService(component(context), context.getString(label),
                Icon.createWithResource(context, icon), context.mainExecutor) { response ->
                when (response) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                        // A removal can be delivered before the add result reaches our executor.
                        if (removalVersion == version) setAdded(true)
                        finished()
                    }
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> finished()
                    else -> manual()
                }
            }
        } catch (e: RuntimeException) {
            Log.w("OverlayTile", "Could not request the system tile prompt", e)
            manual()
        }
    }

    fun component(context: Context) = ComponentName(context, serviceClass)

    fun menuIntent(context: Context) = Intent(context, MainActivity::class.java)
        .setAction(menuAction)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    val enabled: Boolean get() = when (this) {
        PERF_MON -> PerfMonService.running.value
        RECORDING -> graph.recorder.status.value.enabled
    }

    fun enable(context: Context) {
        when (this) {
            PERF_MON -> PerfMonService.start(context)
            RECORDING -> PerfMonService.enableRecordingOverlay(context)
        }
    }

    fun disable(context: Context) {
        when (this) {
            PERF_MON -> PerfMonService.stop(context)
            RECORDING -> PerfMonService.dismissRecorder(context)
        }
    }
}

abstract class OverlayTileService internal constructor(private val overlay: OverlayTile) : TileService() {
    private var listening: Job? = null

    override fun onTileAdded() {
        overlay.setAdded(true)
        update(overlay.enabled)
    }

    override fun onTileRemoved() = overlay.setAdded(false)

    override fun onStartListening() {
        listening?.cancel()
        listening = graph.scope.launch(Dispatchers.Main.immediate) {
            val enabled = when (overlay) {
                OverlayTile.PERF_MON -> PerfMonService.running
                OverlayTile.RECORDING -> graph.recorder.status.map { it.enabled }.distinctUntilChanged()
            }
            enabled.collect(::update)
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
    }

    override fun onDestroy() {
        onStopListening()
        super.onDestroy()
    }

    override fun onClick() {
        overlay.setAdded(true)
        if (overlay.enabled || !isLocked) toggle() else unlockAndRun(::toggle)
    }

    private fun toggle() {
        val enabled = overlay.enabled
        if (!enabled && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.overlay_tile_permission, Toast.LENGTH_SHORT).show()
            launchFromTile(overlay.menuIntent(this))
            return
        }
        try {
            if (enabled) overlay.disable(this) else overlay.enable(this)
        } catch (e: RuntimeException) {
            if (!enabled && Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) {
                // Some versions require a visible activity before starting the first overlay.
                // Use a transient activity so the user stays in the foreground app.
                launchFromTile(OverlayTileActivity.startOverlayIntent(this, overlay))
            } else {
                reportOverlayFailure(this, e)
            }
        }
    }

    private fun update(enabled: Boolean) {
        qsTile?.apply {
            state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    private fun launchFromTile(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}

class PerfMonTileService : OverlayTileService(OverlayTile.PERF_MON)
class RecordingTileService : OverlayTileService(OverlayTile.RECORDING)

/** SystemUI's tile preferences entry point and the foreground-start fallback for a tile tap. */
class OverlayTileActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != TileService.ACTION_QS_TILE_PREFERENCES) return
        val component = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
        val overlay = OverlayTile.entries.firstOrNull { it.component(this) == component }
        overlay?.setAdded(true)
        startActivity(overlay?.menuIntent(this) ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null)))
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (intent.action == TileService.ACTION_QS_TILE_PREFERENCES) return
        val overlay = OverlayTile.entries.firstOrNull { it.menuAction == intent.action }
        if (overlay != null && !overlay.enabled) {
            if (Settings.canDrawOverlays(this)) {
                try {
                    overlay.enable(this)
                } catch (e: RuntimeException) {
                    reportOverlayFailure(this, e)
                }
            } else {
                Toast.makeText(this, R.string.overlay_tile_permission, Toast.LENGTH_SHORT).show()
                startActivity(overlay.menuIntent(this))
            }
        }
        finish()
    }

    companion object {
        internal fun startOverlayIntent(context: Context, overlay: OverlayTile) =
            Intent(context, OverlayTileActivity::class.java).setAction(overlay.menuAction)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

private fun reportOverlayFailure(context: Context, error: RuntimeException) {
    Log.w("OverlayTile", "Could not toggle overlay", error)
    Toast.makeText(context, R.string.overlay_tile_start_failed, Toast.LENGTH_SHORT).show()
}
