package io.github.kernelpilot.scripts

import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.annotation.DrawableRes
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.data.ScriptTileConfig
import io.github.kernelpilot.data.ScriptTileIcon
import io.github.kernelpilot.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Component names are part of SystemUI's persisted tile identity. Keep them stable.
internal fun scriptTileComponent(context: Context, slot: Int) =
    ComponentName(context, "io.github.kernelpilot.scripts.ScriptTile${slot + 1}")

internal fun syncScriptTileComponents(context: Context, enabled: Set<Int>, previous: Set<Int>?) {
    val pm = context.packageManager
    val candidates = if (previous == null) QuickTiles.slots.toSet() else (previous - enabled) + (enabled - previous)
    val changes = candidates.mapNotNull { slot ->
        val component = scriptTileComponent(context, slot)
        val state = if (slot in enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if (previous == null) {
            val current = pm.getComponentEnabledSetting(component)
            // The original components default to enabled so an update preserves placed tiles.
            val defaultEnabled = slot < LEGACY_COMPONENT_COUNT
            if (current == state ||
                current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && defaultEnabled == (slot in enabled)
            ) return@mapNotNull null
        }
        component to state
    }
    if (changes.isEmpty()) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.setComponentEnabledSettings(changes.map { (component, state) ->
            PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        })
    } else {
        for ((component, state) in changes) {
            pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
        }
    }
}

private const val LEGACY_COMPONENT_COUNT = 3

@get:DrawableRes
internal val ScriptTileIcon.scriptTileIconRes: Int get() = when (this) {
    ScriptTileIcon.TERMINAL -> R.drawable.ic_qs_terminal
    ScriptTileIcon.BOLT -> R.drawable.ic_qs_bolt
    ScriptTileIcon.CHIP -> R.drawable.ic_stat_chip
    ScriptTileIcon.GAME -> R.drawable.ic_qs_game
    ScriptTileIcon.BATTERY -> R.drawable.ic_qs_battery
    ScriptTileIcon.ROCKET -> R.drawable.ic_qs_rocket
}

private fun ScriptTileIcon.toSystemIcon(context: Context): Icon = Icon.createWithResource(context, scriptTileIconRes)

internal fun requestScriptTile(
    context: Context,
    slot: Int,
    tile: ScriptTileConfig,
    showMessage: (String) -> Unit,
) {
    fun manual() = showMessage(context.getString(R.string.script_tile_add_manually, slot + 1))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        manual()
        return
    }
    val statusBar = context.getSystemService(StatusBarManager::class.java)
    if (statusBar == null) {
        manual()
        return
    }
    try {
        statusBar.requestAddTileService(scriptTileComponent(context, slot), tile.name, tile.icon.toSystemIcon(context),
            context.mainExecutor) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                    showMessage(context.getString(R.string.script_tile_added))
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    showMessage(context.getString(R.string.script_tile_already_added))
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                else -> manual()
            }
        }
    } catch (e: RuntimeException) {
        Log.w("ScriptTile", "Could not request the system tile prompt", e)
        manual()
    }
}

class ScriptTilesUpdated : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        graph.scope.launch {
            try {
                graph.scripts.initializeTiles()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("ScriptTile", "Could not reconcile script tile components", e)
            } finally {
                pending.finish()
            }
        }
    }
}

abstract class ScriptTile(private val slot: Int) : TileService() {
    private var listening: Job? = null

    override fun onStartListening() {
        listening?.cancel()
        listening = graph.scope.launch(Dispatchers.Main.immediate) {
            val presentation = graph.tiles.state.map { it.migrated().configured[slot] }.distinctUntilChanged().map { config ->
                val ready = config != null && withContext(Dispatchers.IO) {
                    with(graph.scripts) { config.isReady() }
                }
                config to ready
            }
            val active = graph.tiles.state.map { slot in it.activeIn(graph.scripts.bootSession) }.distinctUntilChanged()
            val running = graph.scripts.runningTiles.map { slot in it }.distinctUntilChanged()
            combine(presentation, active, running) { (config, ready), toggledOn, inProgress ->
                val highlighted = if (config?.offScript != null) toggledOn else inProgress
                Triple(config, ready, highlighted)
            }.collect { (config, ready, highlighted) ->
                qsTile?.apply {
                    label = config?.name ?: getString(R.string.script_tile_number, slot + 1)
                    icon = (config?.icon ?: ScriptTileIcon.TERMINAL).toSystemIcon(this@ScriptTile)
                    state = when {
                        !ready -> Tile.STATE_UNAVAILABLE
                        highlighted -> Tile.STATE_ACTIVE
                        else -> Tile.STATE_INACTIVE
                    }
                    updateTile()
                }
            }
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
        val config = graph.tiles.value.migrated().configured[slot] ?: return
        val scripts = graph.scripts
        if (config.reviewRequired || !scripts.beginTileRun(slot)) return
        graph.scope.launch {
            try {
                val result = try {
                    scripts.runTile(slot, config)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ShellResult(1, emptyList(), listOf(e.message.orEmpty()))
                }
                val message = if (result.ok) getString(R.string.script_ok, config.name)
                    else getString(R.string.script_failed, config.name, result.error)
                withContext(Dispatchers.Main) {
                    Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
                }
            } finally {
                scripts.endTileRun(slot)
            }
        }
    }
}

class ScriptTile1 : ScriptTile(0)
class ScriptTile2 : ScriptTile(1)
class ScriptTile3 : ScriptTile(2)
class ScriptTile4 : ScriptTile(3)
class ScriptTile5 : ScriptTile(4)
class ScriptTile6 : ScriptTile(5)
class ScriptTile7 : ScriptTile(6)
class ScriptTile8 : ScriptTile(7)
class ScriptTile9 : ScriptTile(8)
class ScriptTile10 : ScriptTile(9)
class ScriptTile11 : ScriptTile(10)
class ScriptTile12 : ScriptTile(11)
class ScriptTile13 : ScriptTile(12)
class ScriptTile14 : ScriptTile(13)
class ScriptTile15 : ScriptTile(14)
class ScriptTile16 : ScriptTile(15)
class ScriptTile17 : ScriptTile(16)
class ScriptTile18 : ScriptTile(17)
class ScriptTile19 : ScriptTile(18)
class ScriptTile20 : ScriptTile(19)
class ScriptTile21 : ScriptTile(20)
class ScriptTile22 : ScriptTile(21)
class ScriptTile23 : ScriptTile(22)
class ScriptTile24 : ScriptTile(23)
class ScriptTile25 : ScriptTile(24)
class ScriptTile26 : ScriptTile(25)
class ScriptTile27 : ScriptTile(26)
class ScriptTile28 : ScriptTile(27)
class ScriptTile29 : ScriptTile(28)
class ScriptTile30 : ScriptTile(29)
class ScriptTile31 : ScriptTile(30)
class ScriptTile32 : ScriptTile(31)
