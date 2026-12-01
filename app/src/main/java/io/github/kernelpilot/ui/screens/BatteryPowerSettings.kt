package io.github.kernelpilot.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import io.github.kernelpilot.R

private val xiaomiBrands = listOf("Xiaomi", "Redmi", "POCO")
private val hyperOsChinaVersion = Regex("""\b(?:OS)?\d+(?:\.\d+){3}\.[A-Z]{3}CNXM\b""", RegexOption.IGNORE_CASE)

internal fun isXiaomiDevice(manufacturer: String, brand: String): Boolean =
    xiaomiBrands.any { it.equals(manufacturer, ignoreCase = true) || it.equals(brand, ignoreCase = true) }

internal fun isHyperOsChinaBuild(incremental: String, display: String): Boolean =
    hyperOsChinaVersion.containsMatchIn(incremental) || hyperOsChinaVersion.containsMatchIn(display)

internal fun openBatteryPowerSettings(context: Context): Boolean {
    val perAppBatterySaver = Intent().apply {
        setClassName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
        putExtra("package_name", context.packageName)
        putExtra("package_label", context.getString(R.string.app_name))
    }
    val batterySaverList = Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").setPackage("com.miui.powerkeeper")
    val androidBatteryOptimization = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    // HyperOS builds vary in which PowerKeeper pages they expose to third-party apps.
    return listOf(perAppBatterySaver, batterySaverList, androidBatteryOptimization).any { intent ->
        try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
