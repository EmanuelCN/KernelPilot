package io.github.kernelpilot.ui.nav

import android.content.res.Resources
import androidx.annotation.StringRes
import io.github.kernelpilot.R
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.ui.screens.MonitorPage
import io.github.kernelpilot.ui.screens.kernelTabs

internal data class ShortcutDestination(
    val id: String,
    val route: Route,
    @param:StringRes val title: Int,
    val parent: Route? = null,
) {
    fun label(resources: Resources): String {
        val name = resources.getString(title)
        return menuLabels[parent]?.let { resources.getString(R.string.shortcut_submenu, resources.getString(it), name) } ?: name
    }
}

internal val floatingShortcuts = buildList {
    for ((id, route) in startPages) {
        menuLabels[route]?.let { add(ShortcutDestination(id, route, it)) }
    }
    add(ShortcutDestination("battery", BatteryMonitor, R.string.battery_monitor))
    add(ShortcutDestination("modules", KernelModules, R.string.nav_kernel_modules))
    add(ShortcutDestination("settings", SettingsRoute, R.string.nav_settings))
    add(ShortcutDestination("about", About, R.string.nav_about))
    for (page in MonitorPage.entries) {
        add(ShortcutDestination("monitor_${page.preferenceId}", LiveMonitorTab(page.preferenceId), page.label, LiveMonitor))
    }
    add(ShortcutDestination("recording", PerformanceRecording, R.string.performance_recording, LiveMonitor))
    for ((tab, title) in kernelTabs) {
        val id = if (tab == KernelPage.DISPLAY) "display_refresh_rate" else "kernel_$tab"
        add(ShortcutDestination(id, KernelSection(tab), title, KernelSettings))
    }
    add(ShortcutDestination("core_control", CoreControl, R.string.core_control, KernelSettings))
    add(ShortcutDestination("governor_profiles", GovernorProfilesRoute, R.string.governor_profiles, KernelSettings))
    add(ShortcutDestination("cpusets", CgroupsRoute, R.string.cpusets, KernelSettings))
    add(ShortcutDestination("eem", EemTunables, R.string.eem_settings, KernelSettings))
    add(ShortcutDestination("ppm", PpmTunables, R.string.ppm_settings, KernelSettings))
    add(ShortcutDestination("battery_apps", BatteryApps, R.string.app_usage, BatteryMonitor))
    add(ShortcutDestination("battery_details", BatteryDetails, R.string.detailed_stats, BatteryMonitor))
    add(ShortcutDestination("battery_power", BatteryPower, R.string.power_estimates, BatteryMonitor))
    add(ShortcutDestination("battery_sessions", BatterySessions, R.string.charging_history, BatteryMonitor))
    add(ShortcutDestination("battery_settings", BatterySettings, R.string.battery_monitor_settings, BatteryMonitor))
    add(ShortcutDestination("manual_flasher", ManualFlasher, R.string.manual_flasher, Flasher))
    add(ShortcutDestination("flash_storage", FlashStorage, R.string.flash_storage, Flasher))
    add(ShortcutDestination("flash_docs", KernelConfigDocs, R.string.documentation, Flasher))
    add(ShortcutDestination("flash_generator", SchemaGenerator, R.string.flash_generate_config, Flasher))
    add(ShortcutDestination("create_backup", CreateBackup, R.string.backup_create_title, Backups))
    add(ShortcutDestination("new_script", ScriptEditor(null), R.string.new_script, ScriptsRoute))
}

internal fun floatingShortcut(id: String): ShortcutDestination =
    floatingShortcuts.firstOrNull { it.id == id } ?: floatingShortcuts.first { it.id == Settings.floatingShortcut.default }
