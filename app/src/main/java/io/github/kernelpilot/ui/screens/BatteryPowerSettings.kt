package io.github.kernelpilot.ui.screens

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.kernelpilot.monitor.MonitorService
import java.text.DateFormat
import java.util.Date
import io.github.kernelpilot.R

private val xiaomiBrands = listOf("Xiaomi", "Redmi", "POCO")
private val hyperOsChinaVersion = Regex("""\b(?:OS)?\d+(?:\.\d+){3}\.[A-Z]{3}CNXM\b""", RegexOption.IGNORE_CASE)

internal fun isXiaomiDevice(manufacturer: String, brand: String): Boolean =
    xiaomiBrands.any { it.equals(manufacturer, ignoreCase = true) || it.equals(brand, ignoreCase = true) }

internal fun isHyperOsChinaBuild(incremental: String, display: String): Boolean =
    hyperOsChinaVersion.containsMatchIn(incremental) || hyperOsChinaVersion.containsMatchIn(display)

internal fun openBatteryPowerSettings(context: Context, xiaomi: Boolean, optimizationListFirst: Boolean = false): Boolean {
    val perAppBatterySaver = Intent().apply {
        setClassName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")
        putExtra("package_name", context.packageName)
        putExtra("package_label", context.getString(R.string.app_name))
    }
    val batterySaverList = Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST").setPackage("com.miui.powerkeeper")
    val androidBatteryOptimization = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    // HyperOS builds vary in which PowerKeeper pages they expose to third-party apps.
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    val routes = if (optimizationListFirst) listOf(androidBatteryOptimization, appDetails)
        else if (xiaomi) listOf(perAppBatterySaver, batterySaverList, androidBatteryOptimization, appDetails)
        else listOf(appDetails, androidBatteryOptimization)
    return routes.any { intent ->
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

/** A user-requested diagnostic. The UI process and monitor have independent exit histories. */
internal fun lastMonitorExit(context: Context): String? {
    if (Build.VERSION.SDK_INT < 30) return null
    val exit = try {
        context.getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .firstOrNull { it.processName == context.packageName + MonitorService.PROCESS_SUFFIX }
    } catch (_: RuntimeException) {
        null
    } ?: return null
    val reason = when (exit.reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_MEMORY_LIMITER -> "MEMORY_LIMITER"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED (${exit.status})"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> exit.reason.toString()
    }
    val time = DateFormat.getDateTimeInstance().format(Date(exit.timestamp))
    val heading = context.getString(R.string.battery_last_monitor_exit, time, reason)
    return listOfNotNull(heading, exit.description?.takeIf { it.isNotBlank() }).joinToString("\n")
}
