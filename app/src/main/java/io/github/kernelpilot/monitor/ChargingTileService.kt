package io.github.kernelpilot.monitor

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.github.kernelpilot.R
import io.github.kernelpilot.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

/** User actions outlive the settings screen or shade. Only the monitor writes to the driver. */
internal fun changeCharging(change: (ChargeState) -> ChargeState) {
    graph.scope.launch(Dispatchers.Main.immediate) {
        try {
            var monitor = false
            graph.settings.updateCharging { old ->
                val next = change(old)
                monitor = old.needsService || next.needsService
                next
            }
            if (monitor) MonitorService.startIfEnabled(graph.app, retryCharging = true)
        } catch (_: IOException) {
            Toast.makeText(graph.app, R.string.save_failed, Toast.LENGTH_SHORT).show()
        }
    }
}

class ChargingTileService : TileService() {
    private var listening: Job? = null
    private var support: ChargingSupport? = null

    override fun onStartListening() {
        listening?.cancel()
        listening = graph.scope.launch(Dispatchers.Main.immediate) {
            val states = graph.settings.monitorPreferences.map { it.charging() }.distinctUntilChanged()
            val active = states.first().takeIf { it.needsService }
            val detected = graph.chargingDiscovery.refresh(active?.path)
            support = detected
            states.collect { state ->
                val node = detected.control
                qsTile?.apply {
                    label = getString(if (node?.bypass == true) R.string.charge_bypass else R.string.charge_tile)
                    this.state = when {
                        node?.manual != true -> Tile.STATE_UNAVAILABLE
                        state.options.manual && state.claim?.verified == true -> Tile.STATE_ACTIVE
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
        support = null
    }

    override fun onDestroy() {
        onStopListening()
        super.onDestroy()
    }

    override fun onClick() {
        val toggle = Runnable {
            graph.scope.launch(Dispatchers.Main.immediate) {
                val state = graph.settings.monitorPreferences.first().charging()
                // System UI can deliver a click before listening finishes or after the shade closes.
                val path = state.path.takeIf { state.needsService }
                val device = support?.takeIf { path == null || it.control?.path == path }
                    ?: graph.chargingDiscovery.refresh(path)
                if (device.control?.manual != true) return@launch
                if (state.claim == null && !state.options.manual && BatteryReader.read(graph.app, includeCurrent = false)?.powered != true) {
                    Toast.makeText(graph.app, R.string.charge_connect, Toast.LENGTH_SHORT).show()
                } else {
                    changeCharging { current ->
                        current.edit(device) { it.copy(manual = !it.manual, fullOnce = false) }
                    }
                }
            }
        }
        if (isLocked) unlockAndRun(toggle) else toggle.run()
    }
}
