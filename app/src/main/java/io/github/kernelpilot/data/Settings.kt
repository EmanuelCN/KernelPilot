package io.github.kernelpilot.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

private val settingsStores = mutableMapOf<File, DataStore<Preferences>>()

private fun Context.settingsStore(): DataStore<Preferences> {
    val file = preferencesDataStoreFile("settings")
    return synchronized(settingsStores) {
        settingsStores.getOrPut(file) { MultiProcessDataStoreFactory.create(PreferencesFileSerializer) { file } }
    }
}

/** A typed preference with its default, so screens never repeat defaults. */
class Pref<T>(val key: Preferences.Key<T>, val default: T)

internal enum class ThemeMode(val id: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark"), AMOLED("amoled");

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

internal data class OverlayPalette(val dynamic: Boolean, val theme: String) {
    companion object {
        fun from(prefs: Preferences?): OverlayPalette {
            fun <T> value(pref: Pref<T>) = prefs?.get(pref.key) ?: pref.default
            val theme = value(Settings.theme)
            return if (theme == ThemeMode.AMOLED.id) {
                OverlayPalette(value(Settings.overlayDynamicColor), value(Settings.overlayTheme))
            } else {
                val dynamic = if (value(Settings.overlayKeepsDynamicColor)) {
                    value(Settings.overlayDynamicColor)
                } else {
                    value(Settings.dynamicColor)
                }
                OverlayPalette(dynamic, theme)
            }
        }
    }
}

internal data class RecordingOverlayAppearance(
    val widthDp: Int,
    val heightDp: Int,
    val opacity: Float,
    val fpsOnly: Boolean,
) {
    companion object {
        val widthRange = 88..280
        val heightRange = 28..96
        val opacityRange = 0f..1f

        fun from(prefs: Preferences?): RecordingOverlayAppearance {
            fun <T> value(pref: Pref<T>): T = prefs?.get(pref.key) ?: pref.default
            return RecordingOverlayAppearance(
                value(Settings.recordingWidthDp).coerceIn(widthRange),
                value(Settings.recordingHeightDp).coerceIn(heightRange),
                value(Settings.recordingOpacity).takeIf(Float::isFinite)?.coerceIn(opacityRange) ?: Settings.recordingOpacity.default,
                value(Settings.recordingFpsOnly),
            )
        }
    }
}

internal fun Preferences.pendingBootAlert(): String? {
    if (this[Settings.bootEnabled.key] != false) return null
    val reason = this[Settings.bootDisabledReason.key].orEmpty()
    // Older versions saved the guard reason without tracking acknowledgement.
    return reason.takeIf { this[Settings.bootAlertPending.key] ?: reason.isNotBlank() }
}

internal fun MutablePreferences.setBootSwitch(enabled: Boolean, restoring: Boolean) {
    if (restoring && (this[Settings.bootEnabled.key] ?: Settings.bootEnabled.default) == enabled) return
    this[Settings.bootEnabled.key] = enabled
    this[Settings.bootAlertPending.key] = restoring && !enabled
    if (enabled && !restoring) {
        this[Settings.bootDisabledReason.key] = ""
        this[Settings.bootStrikes.key] = 0
    }
}

/** All app preferences. Values are simple types; nothing here is executed. */
class Settings(context: Context) {
    private val ds = context.applicationContext.settingsStore()

    fun <T> observe(read: (Preferences) -> T): Flow<T> = ds.data.map(read)
    fun <T> flow(p: Pref<T>): Flow<T> = observe { it[p.key] ?: p.default }.distinctUntilChanged()
    suspend fun <T> get(p: Pref<T>): T = flow(p).first()
    suspend fun <T> set(p: Pref<T>, v: T) { ds.edit { it[p.key] = v } }

    internal suspend fun <T> update(p: Pref<T>, change: (T) -> T) {
        ds.edit { it[p.key] = change(it[p.key] ?: p.default) }
    }

    internal suspend fun setKernelLogFolder(uri: String, enable: Boolean) {
        ds.edit {
            it[kernelLogFolder.key] = uri
            if (enable) it[kernelLogUseFolder.key] = true
        }
    }

    internal suspend fun selectTheme(mode: ThemeMode) {
        ds.edit { prefs ->
            val previous = ThemeMode.fromId(prefs[theme.key])
            if (mode == ThemeMode.AMOLED && previous != ThemeMode.AMOLED) {
                // Keep the existing PerfMon and recording palettes when entering AMOLED.
                prefs[overlayTheme.key] = previous.id
                prefs[overlayDynamicColor.key] = OverlayPalette.from(prefs).dynamic
            }
            prefs[theme.key] = mode.id
        }
    }

    internal suspend fun selectAccent(accent: Accent) {
        ds.edit { prefs ->
            // Manual accents belong to the app. Keep the currently active overlay palette.
            prefs[overlayDynamicColor.key] = OverlayPalette.from(prefs).dynamic
            prefs[overlayKeepsDynamicColor.key] = true
            prefs[accentColor.key] = accent.id
            prefs[dynamicColor.key] = false
        }
    }

    internal suspend fun setDynamicColor(enabled: Boolean) {
        ds.edit { prefs ->
            prefs.remove(overlayKeepsDynamicColor.key)
            prefs[dynamicColor.key] = enabled
        }
    }

    suspend fun toggle(p: Pref<Boolean>) {
        ds.edit { it[p.key] = !(it[p.key] ?: p.default) }
    }

    suspend fun setPerfMonPosition(x: Int, y: Int) {
        ds.edit { prefs ->
            prefs[perfmonX.key] = x
            prefs[perfmonY.key] = y
        }
    }

    internal suspend fun setRecordingPosition(x: Int, y: Int) {
        ds.edit { prefs ->
            prefs[recordingX.key] = x
            prefs[recordingY.key] = y
        }
    }

    internal suspend fun resetPerfMonAppearance() {
        ds.edit {
            it.remove(perfmonOpacity.key)
            it.remove(perfmonWidthDp.key)
            it.remove(perfmonHeightDp.key)
            it.remove(refreshMs.key)
        }
    }

    internal suspend fun resetRecordingAppearance() {
        ds.edit {
            it.remove(recordingWidthDp.key)
            it.remove(recordingHeightDp.key)
            it.remove(recordingOpacity.key)
            it.remove(recordingFpsOnly.key)
        }
    }

    internal suspend fun disableBootAfterRestarts(strikes: Int, reason: String) {
        ds.edit {
            it[bootEnabled.key] = false
            it[bootInProgress.key] = false
            it[bootStrikes.key] = strikes
            it[bootDisabledReason.key] = reason
            it[bootAlertPending.key] = true
        }
    }

    suspend fun setBootEnabled(enabled: Boolean) {
        ds.edit { it.setBootSwitch(enabled, restoring = false) }
    }

    suspend fun setBootProtection(enabled: Boolean) {
        ds.edit {
            it[bootProtection.key] = enabled
            if (!enabled) {
                it[bootInProgress.key] = false
                it[bootStrikes.key] = 0
            }
        }
    }

    internal suspend fun export(): Map<String, String> = ds.data.first().let { prefs ->
        portablePreferences.associate { it.key.name to encodePreference(it, prefs) }
    }

    private fun <T> encodePreference(pref: Pref<T>, prefs: Preferences): String {
        val value = prefs[pref.key] ?: pref.default
        return "${preferenceTag(value)}:$value"
    }

    internal suspend fun restore(values: Map<Pref<*>, Any>) {
        if (values.isEmpty()) return
        ds.edit { prefs ->
            if (dynamicColor in values && overlayKeepsDynamicColor !in values) {
                prefs.remove(overlayKeepsDynamicColor.key)
            }
            for ((pref, value) in values) {
                if (pref == bootEnabled) {
                    prefs.setBootSwitch(value as Boolean, restoring = true)
                    continue
                }
                @Suppress("UNCHECKED_CAST") // Values are decoded using this key's declared type.
                prefs[pref.key as Preferences.Key<Any>] = value
            }
        }
    }

    companion object {
        private val all = ArrayList<Pref<*>>()
        private fun <T> pref(key: Preferences.Key<T>, d: T) = Pref(key, d).also { all += it }
        val ALL: List<Pref<*>> get() = all

        // Interface
        val theme = pref(stringPreferencesKey("theme"), ThemeMode.SYSTEM.id)
        val dynamicColor = pref(booleanPreferencesKey("dynamic_color"), true)
        internal val accentColor = pref(stringPreferencesKey("accent_color"), Accent.ORIGINAL.id)
        val startPage = pref(stringPreferencesKey("start_page"), "dashboard")
        val liveMonitorStartTab = pref(intPreferencesKey("live_monitor_tab"), 0)
        internal val floatingShortcut = pref(stringPreferencesKey("floating_shortcut"), "live_monitor")
        internal val automaticAppUpdates = pref(booleanPreferencesKey("automatic_app_updates"), true)
        internal val showAppUpdateButton = pref(booleanPreferencesKey("show_app_update_button"), true)
        val reduceAppMotion = pref(booleanPreferencesKey("reduce_app_motion"), false)
        val predictiveBackAnimations = pref(booleanPreferencesKey("predictive_back_animations"), true)
        internal val formatKernelTweakNames = pref(booleanPreferencesKey("format_kernel_tweak_names"), true)
        val navOnRight = pref(booleanPreferencesKey("nav_right"), false)
        val refreshMs = pref(longPreferencesKey("refresh_ms"), 1000L)
        internal val kernelLogUseFolder = pref(booleanPreferencesKey("kernel_log_use_folder"), false)
        internal val kernelLogFolder = pref(stringPreferencesKey("kernel_log_folder"), "")
        internal val displayRateBaseline = pref(stringPreferencesKey("display_rate_baseline"), "")

        // CPU temperature notification
        val tempNotification = pref(booleanPreferencesKey("temp_notification"), false)
        val fahrenheit = pref(booleanPreferencesKey("fahrenheit"), false)

        // Boot
        val bootDelaySec = pref(intPreferencesKey("boot_delay_sec"), 30)
        val bootEnabled = pref(booleanPreferencesKey("boot_enabled"), true)
        val bootProtection = pref(booleanPreferencesKey("boot_protection"), true)
        val bootStrikes = pref(intPreferencesKey("boot_strikes"), 0)
        val bootInProgress = pref(booleanPreferencesKey("boot_in_progress"), false)
        internal val bootAlertPending = pref(booleanPreferencesKey("boot_alert_pending"), false)
        val bootDisabledReason = pref(stringPreferencesKey("boot_disabled_reason"), "")

        // PerfMon floating window
        internal val overlayTheme = pref(stringPreferencesKey("overlay_theme"), ThemeMode.SYSTEM.id)
        internal val overlayDynamicColor = pref(booleanPreferencesKey("overlay_dynamic_color"), true)
        internal val overlayKeepsDynamicColor = pref(booleanPreferencesKey("overlay_keeps_dynamic_color"), false)
        val perfmonOpacity = pref(floatPreferencesKey("perfmon_opacity"), 0.8f)
        val perfmonWidthDp = pref(intPreferencesKey("perfmon_width"), 150)
        val perfmonHeightDp = pref(intPreferencesKey("perfmon_height"), 192)
        val perfmonCpus = pref(booleanPreferencesKey("perfmon_cpus"), true)
        val perfmonClusters = pref(booleanPreferencesKey("perfmon_clusters"), false)
        val perfmonFreq = pref(booleanPreferencesKey("perfmon_freq"), true)
        val perfmonLoad = pref(booleanPreferencesKey("perfmon_load"), true)
        val perfmonGpu = pref(booleanPreferencesKey("perfmon_gpu"), true)
        val perfmonBus = pref(booleanPreferencesKey("perfmon_bus"), false)
        val perfmonLlcc = pref(booleanPreferencesKey("perfmon_llcc"), false)
        val perfmonL3 = pref(booleanPreferencesKey("perfmon_l3"), false)
        val perfmonL3Secondary = pref(booleanPreferencesKey("perfmon_l3_secondary"), false)
        val perfmonIntBus = pref(booleanPreferencesKey("perfmon_int_bus"), false)
        val perfmonCci = pref(booleanPreferencesKey("perfmon_cci"), false)
        val perfmonUfs = pref(booleanPreferencesKey("perfmon_ufs"), false)
        val perfmonRam = pref(booleanPreferencesKey("perfmon_ram"), true)
        val perfmonFps = pref(booleanPreferencesKey("perfmon_fps"), true)
        val perfmonPower = pref(booleanPreferencesKey("perfmon_power"), true)
        val perfmonTemp = pref(booleanPreferencesKey("perfmon_temp"), true)
        val perfmonBatteryTemp = pref(booleanPreferencesKey("perfmon_battery_temp"), false)
        val perfmonX = pref(intPreferencesKey("perfmon_x"), 24)
        val perfmonY = pref(intPreferencesKey("perfmon_y"), 160)
        val recordingWidthDp = pref(intPreferencesKey("recording_overlay_width"), 156)
        val recordingHeightDp = pref(intPreferencesKey("recording_overlay_height"), 48)
        val recordingOpacity = pref(floatPreferencesKey("recording_overlay_opacity"), 1f)
        val recordingFpsOnly = pref(booleanPreferencesKey("recording_overlay_fps_only"), false)
        internal val recordingX = pref(intPreferencesKey("recording_overlay_x"), -1)
        internal val recordingY = pref(intPreferencesKey("recording_overlay_y"), -1)

        // Live monitor
        val monitorCpuGpuCompact = pref(booleanPreferencesKey("monitor_cpu_gpu_compact"), false)
        val monitorSensorsCompact = pref(booleanPreferencesKey("monitor_sensors_compact"), false)
        val monitorWakelocksCompact = pref(booleanPreferencesKey("monitor_wakelocks_compact"), false)
        val procSampleMs = pref(longPreferencesKey("proc_sample"), 2000L)
        val procMax = pref(intPreferencesKey("proc_max"), 25)
        val procColumnsLayout = pref(booleanPreferencesKey("proc_columns_layout"), false)
        val statsShowDeepSleep = pref(booleanPreferencesKey("stats_deep_sleep"), false)
        val statsShowRare = pref(booleanPreferencesKey("stats_rare"), false)

        // Flasher
        val flashShowLogs = pref(booleanPreferencesKey("flash_logs"), true)
        val flashShowHelp = pref(booleanPreferencesKey("flash_help"), true)
        val dailyKernelCheck = pref(booleanPreferencesKey("daily_check"), false)
        val flashAutoBackup = pref(booleanPreferencesKey("flash_auto_backup"), true)
        val flashDirectly = pref(booleanPreferencesKey("flash_directly"), false)

        // Per-app profiles
        val perAppService = pref(booleanPreferencesKey("per_app"), false)
        val perAppToasts = pref(booleanPreferencesKey("per_app_toasts"), false)

        // Battery monitor
        val batteryPeriod = pref(stringPreferencesKey("battery_period"), "SESSION")
        val batterySinceFullCharge = pref(booleanPreferencesKey("battery_since_full_charge"), false)
        val batteryService = pref(booleanPreferencesKey("battery_service"), false)
        val monitorBatteryExemption = pref(booleanPreferencesKey("monitor_battery_exemption"), false)
        val batteryPowerPromptShown = pref(booleanPreferencesKey("battery_power_prompt_shown"), false)
        val resetAtLevelEnabled = pref(booleanPreferencesKey("reset_at_level"), true)
        val resetLevel = pref(intPreferencesKey("reset_level"), 100)
        val resetOnPlug = pref(booleanPreferencesKey("reset_on_plug"), false)
        val resetOnReboot = pref(booleanPreferencesKey("reset_on_reboot"), false)
        val idleDrainAlert = pref(booleanPreferencesKey("idle_alert"), false)
        val idleDrainThreshold = pref(floatPreferencesKey("idle_threshold"), 5f)
        val batteryFahrenheit = pref(booleanPreferencesKey("battery_fahrenheit"), false)
        val batteryIcon = pref(booleanPreferencesKey("battery_icon"), false)
        val chargingWatts = pref(booleanPreferencesKey("charging_watts"), true)
    }
}
