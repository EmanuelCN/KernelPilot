package io.github.kernelpilot.ui.nav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.graph
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.monitor.PerfMonService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

internal val LocalMenuSettled = staticCompositionLocalOf<State<Boolean>> { derivedStateOf { false } }

private fun Route.sectionKey(): String? = when (this) {
    is IoTunables -> "iotun_$device"
    is GovernorParams -> "gov_$clusterKey"
    else -> null
}

/** Candidates come from the parent currently on screen, after its foreground data is ready. */
@Composable
internal fun PrefetchChildren(children: List<Route>, ready: Boolean) {
    if (children.isEmpty() || !ready) return
    val menu = LocalMenuSettled.current
    LaunchedEffect(menu, children) {
        val recorder = graph.recorder.status
        val allowed = combine(snapshotFlow { menu.value }, graph.activityVisible,
            PerfMonService.running, recorder, graph.priv.state) { settled, visible, overlay, recording, root ->
            settled && visible && !overlay && !recording.enabled && !recording.busy &&
                root != RootState.UNKNOWN && root != RootState.CHECKING && root != RootState.LOST
        }
        fun batteryMonitoring() = graph.settingsSnapshot.value?.let {
            it[Settings.batteryService.key] == true || it[Settings.tempNotification.key] == true
        } ?: true
        var prepared = false
        combine(allowed, graph.prefetch.foregroundLoads, graph.settingsSnapshot) { idle, foreground, _ ->
            idle && foreground == 0 && !batteryMonitoring()
        }.distinctUntilChanged().collectLatest { idle ->
            if (!menu.value) prepared = false
            if (!idle || prepared) return@collectLatest
            val routes = children.mapNotNull { route -> route.sectionKey()?.let { it to route } }.toMap()
            val root = graph.priv.state.value
            graph.prefetch.prepare(routes.keys.toList(), allowed = {
                graph.activityVisible.value && !PerfMonService.running.value && !recorder.value.enabled &&
                    !recorder.value.busy && graph.priv.state.value == root && !batteryMonitoring()
            }, prepare = { key, canRead ->
                withContext(Dispatchers.Default) {
                    val route = routes.getValue(key)
                    graph.sections.prefetch(key, root == RootState.GRANTED, canRead) { stored ->
                        graph.io.prefetch(canRead) {
                            val specs = when (route) {
                                is IoTunables -> {
                                    val live = Block.deviceSpecs(graph.io, route.device)
                                    (live + stored).distinctBy { it.path }
                                }
                                is GovernorParams -> {
                                    val cluster = graph.cachedTopology()?.clusters?.firstOrNull { it.key == route.clusterKey }
                                    val live = cluster?.let { Cpu.governorSpecs(graph.io, it) }.orEmpty()
                                    live.ifEmpty { stored }
                                }
                                else -> stored
                            }
                            graph.tunables.preview(specs)
                        }
                    }
                }
            }, failed = { key, error ->
                android.util.Log.w("KernelPilot", "Could not prepare $key", error)
            })
            prepared = true
        }
    }
}
