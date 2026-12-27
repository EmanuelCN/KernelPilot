package io.github.kernelpilot.ui.nav

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Balance
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.DataObject
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.DeveloperBoard
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ElectricBolt
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.VideogameAsset
import androidx.compose.ui.graphics.vector.ImageVector
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.ui.screens.MonitorPage
import io.github.kernelpilot.ui.screens.kernelTabs

internal data class ShortcutDestination(
    val id: String,
    val route: Route,
    @param:StringRes val title: Int,
    val icon: ImageVector,
    val parent: Route? = null,
) {
    fun label(resources: Resources): String {
        val name = resources.getString(title)
        return menuLabels[parent]?.let { resources.getString(R.string.shortcut_submenu, resources.getString(it), name) } ?: name
    }
}

internal val floatingShortcuts = buildList {
    val ids = startPages.entries.associate { it.value to it.key } + mapOf(
        BatteryMonitor to "battery", KernelModules to "modules", SettingsRoute to "settings", About to "about",
    )
    for (destination in destinations) {
        add(ShortcutDestination(ids.getValue(destination.route), destination.route, destination.label, destination.icon))
    }
    for (page in MonitorPage.entries) {
        val icon = when (page) {
            MonitorPage.PERFMON -> Icons.Rounded.MonitorHeart
            MonitorPage.PROCESSES -> Icons.Rounded.Apps
            MonitorPage.CPU_STATS -> Icons.Rounded.BarChart
            MonitorPage.HARDWARE -> Icons.Rounded.DeveloperBoard
            MonitorPage.MEMORY -> Icons.Rounded.Memory
            MonitorPage.DRAM_IO -> Icons.Rounded.SwapHoriz
            MonitorPage.WAKES -> Icons.Rounded.Bedtime
            MonitorPage.SENSORS -> Icons.Rounded.Thermostat
            MonitorPage.LOG -> Icons.Rounded.Description
            MonitorPage.LOGCAT -> Icons.Rounded.Terminal
        }
        add(ShortcutDestination("monitor_${page.preferenceId}", LiveMonitorTab(page.preferenceId), page.label, icon, LiveMonitor))
    }
    add(ShortcutDestination("recording", PerformanceRecording, R.string.performance_recording, Icons.Rounded.FiberManualRecord, LiveMonitor))
    for ((tab, title) in kernelTabs) {
        val id = if (tab == KernelPage.DISPLAY) "display_refresh_rate" else "kernel_$tab"
        val icon = when (tab) {
            KernelPage.CPU -> Icons.Rounded.Memory
            KernelPage.GPU -> Icons.Rounded.VideogameAsset
            KernelPage.DISPLAY -> Icons.Rounded.ScreenRotation
            KernelPage.DDR -> Icons.Rounded.Dns
            KernelPage.IO -> Icons.Rounded.Storage
            KernelPage.MEMORY -> Icons.Rounded.Layers
            KernelPage.SCHEDULER -> Icons.Rounded.Schedule
            KernelPage.MISC -> Icons.Rounded.Tune
            KernelPage.CUSTOM -> Icons.Rounded.Edit
            else -> Icons.Rounded.Settings
        }
        add(ShortcutDestination(id, KernelSection(tab), title, icon, KernelSettings))
    }
    add(ShortcutDestination("core_control", CoreControl, R.string.core_control, Icons.Rounded.GridView, KernelSettings))
    add(ShortcutDestination("governor_profiles", GovernorProfilesRoute, R.string.governor_profiles, Icons.Rounded.Speed, KernelSettings))
    add(ShortcutDestination("cpusets", CgroupsRoute, R.string.cpusets, Icons.Rounded.AccountTree, KernelSettings))
    add(ShortcutDestination("eem", EemTunables, R.string.eem_settings, Icons.Rounded.ElectricBolt, KernelSettings))
    add(ShortcutDestination("ppm", PpmTunables, R.string.ppm_settings, Icons.Rounded.Balance, KernelSettings))
    add(ShortcutDestination("battery_apps", BatteryApps, R.string.app_usage, Icons.Rounded.Apps, BatteryMonitor))
    add(ShortcutDestination("battery_details", BatteryDetails, R.string.detailed_stats, Icons.Rounded.BatteryFull, BatteryMonitor))
    add(ShortcutDestination("battery_power", BatteryPower, R.string.power_estimates, Icons.Rounded.BatteryChargingFull, BatteryMonitor))
    add(ShortcutDestination("charging_settings", ChargingSettings, R.string.charging_settings, Icons.Rounded.ElectricBolt, BatteryMonitor))
    add(ShortcutDestination("battery_sessions", BatterySessions, R.string.charging_history, Icons.Rounded.History, BatteryMonitor))
    add(ShortcutDestination("battery_settings", BatterySettings, R.string.battery_monitor_settings, Icons.Rounded.BatterySaver, BatteryMonitor))
    add(ShortcutDestination("manual_flasher", ManualFlasher, R.string.manual_flasher, Icons.Rounded.UploadFile, Flasher))
    add(ShortcutDestination("flash_storage", FlashStorage, R.string.flash_storage, Icons.Rounded.Folder, Flasher))
    add(ShortcutDestination("flash_docs", KernelConfigDocs, R.string.documentation, Icons.Rounded.Description, Flasher))
    add(ShortcutDestination("flash_generator", SchemaGenerator, R.string.flash_generate_config, Icons.Rounded.DataObject, Flasher))
    add(ShortcutDestination("create_backup", CreateBackup, R.string.backup_create_title, Icons.Rounded.Save, Backups))
    add(ShortcutDestination("new_script", ScriptEditor(null), R.string.new_script, Icons.Rounded.EditNote, ScriptsRoute))
}

internal fun floatingShortcut(id: String): ShortcutDestination =
    floatingShortcuts.firstOrNull { it.id == id } ?: floatingShortcuts.first { it.id == Settings.floatingShortcut.default }
