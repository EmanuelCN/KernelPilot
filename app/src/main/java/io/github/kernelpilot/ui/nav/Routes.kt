package io.github.kernelpilot.ui.nav

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable sealed interface Route : NavKey

/** Keeps toolbar origin with the saved back-stack entry, including after process recreation. */
@Serializable internal data class ToolbarRoute(val route: Route) : NavKey

/** A separate entry keeps Search and its saved state on the stack, even for primary destinations. */
@Serializable
internal data class SearchLanding(
    val route: Route,
    val tab: Int? = null,
    val anchor: String? = null,
    val detail: String? = null,
) : NavKey

// Top-level destinations (navigation rail)
@Serializable data object Dashboard : Route
@Serializable data object Flasher : Route
@Serializable data object Backups : Route
@Serializable data object KernelModules : Route
@Serializable data object CpuGpu : Route
@Serializable data object KernelSettings : Route
@Serializable data object Profiles : Route
@Serializable data object ScriptsRoute : Route
@Serializable data object PropsRoute : Route
@Serializable data object SettingsRoute : Route
@Serializable data object About : Route

// Secondary destinations
@Serializable data object LiveMonitor : Route
@Serializable internal data class LiveMonitorTab(val tab: Int) : Route
// Saved navigation stacks can still reference the former Settings destination.
@Serializable internal data object DisplayRefreshRate : Route
@Serializable data object PerformanceRecording : Route
@Serializable data class PerformanceResult(val id: Long) : Route
@Serializable data class PerformanceComparison(val baseline: Long, val other: Long) : Route
@Serializable data object TweakSearch : Route
@Serializable data class TweakTarget(val section: String, val id: String? = null, val group: String? = null) : Route
@Serializable data object BatteryMonitor : Route
@Serializable data object BatteryApps : Route
@Serializable data object BatteryDetails : Route
@Serializable data object BatteryPower : Route
@Serializable data object ChargingSettings : Route
@Serializable data object BatterySessions : Route
@Serializable data object BatterySettings : Route
@Serializable data class GovernorParams(val clusterKey: String) : Route
@Serializable data object GovernorProfilesRoute : Route
@Serializable data object CoreControl : Route
@Serializable data object CgroupsRoute : Route
@Serializable data object GpuControl : Route
@Serializable data class KernelSection(val tab: Int) : Route
@Serializable data object EemTunables : Route
@Serializable data object PpmTunables : Route
@Serializable data class SchedulerTunables(val group: String) : Route
@Serializable data object BusControl : Route
@Serializable data class IoTunables(val device: String) : Route
@Serializable data object CreateBackup : Route
@Serializable data object ManualFlasher : Route
@Serializable data object KernelConfigDocs : Route
@Serializable data object SchemaGenerator : Route
@Serializable data object FlashStorage : Route
@Serializable data class ScriptEditor(val name: String?) : Route
@Serializable data class ProfileEditor(val name: String?) : Route

object KernelPage {
    const val IO = 0
    const val MEMORY = 1
    const val SCHEDULER = 2
    const val MISC = 3
    const val CUSTOM = 4
    const val CPU = 5
    const val GPU = 6
    const val DDR = 7
    const val DISPLAY = 8
}

/** Ids used by the "start-up page" setting. */
val startPages = linkedMapOf<String, Route>(
    "dashboard" to Dashboard, "live_monitor" to LiveMonitor, "cpu_gpu" to KernelSection(KernelPage.CPU), "kernel" to KernelSettings,
    "flasher" to Flasher, "backups" to Backups, "profiles" to Profiles, "scripts" to ScriptsRoute, "props" to PropsRoute,
)
