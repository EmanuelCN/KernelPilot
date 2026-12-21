package io.github.kernelpilot.data

import io.github.kernelpilot.ui.nav.startPages
import io.github.kernelpilot.ui.nav.floatingShortcuts
import kotlinx.serialization.json.JsonPrimitive

internal val portablePreferences: List<Pref<*>>
    get() = Settings.ALL - setOf(Settings.bootAlertPending, Settings.bootInProgress, Settings.bootStrikes, Settings.bootDisabledReason,
        Settings.batteryPowerPromptShown, Settings.monitorBatteryExemption, Settings.kernelLogUseFolder,
        Settings.kernelLogFolder, Settings.displayRateBaseline)

internal fun preferenceTag(value: Any?) = when (value) {
    is Boolean -> "b"
    is Int -> "i"
    is Long -> "l"
    is Float -> "f"
    is String -> "s"
    else -> error("Unsupported preference type")
}

internal fun decodePreference(pref: Pref<*>, tagged: String): Any? {
    val tag = preferenceTag(pref.default)
    if (!tagged.startsWith("$tag:")) return null
    val raw = tagged.substring(2)
    val value: Any? = when (tag) {
        "b" -> raw.toBooleanStrictOrNull()
        "i" -> raw.toIntOrNull()
        "l" -> raw.toLongOrNull()
        "f" -> raw.toFloatOrNull()?.takeIf(Float::isFinite)
        else -> raw.takeIf { it.length <= 256 && it.none(Char::isISOControl) }
    }
    val valid = when (pref) {
        Settings.accentColor -> Accent.entries.any { it.id == value }
        Settings.theme -> ThemeMode.entries.any { it.id == value }
        Settings.overlayTheme -> ThemeMode.entries.any { it != ThemeMode.AMOLED && it.id == value }
        Settings.startPage -> value in startPages.keys
        Settings.floatingShortcut -> floatingShortcuts.any { it.id == value }
        // 4, 6 and 8 are legacy aliases handled by MonitorPage.
        Settings.liveMonitorStartTab -> value is Int && value in 0..12
        Settings.refreshMs, Settings.procSampleMs -> value is Long && value in 500L..10_000L
        Settings.procMax -> value is Int && value in 5..200
        Settings.bootDelaySec -> value is Int && value in 0..300
        Settings.perfmonOpacity, Settings.recordingOpacity -> value is Float && value in 0f..1f
        Settings.perfmonWidthDp -> value is Int && value in 80..360
        Settings.perfmonHeightDp -> value is Int && value in 120..600
        Settings.recordingWidthDp -> value is Int && value in RecordingOverlayAppearance.widthRange
        Settings.recordingHeightDp -> value is Int && value in RecordingOverlayAppearance.heightRange
        Settings.perfmonX, Settings.perfmonY -> value is Int && value in -32768..32768
        Settings.recordingX, Settings.recordingY -> value is Int && value in -1..32768
        Settings.batteryPeriod -> value in setOf("SESSION", "DAY", "WEEK")
        Settings.resetLevel -> value is Int && value in 0..100
        Settings.idleDrainThreshold -> value is Float && value in 0f..100f
        else -> true
    }
    return value.takeIf { valid }
}

internal fun validBackupValue(value: String) = value.length <= 4096 && value.isNotBlank() &&
    value.none { it == '\r' || it == '\n' || it == '\u0000' }

internal val tunableId = Regex("""[A-Za-z0-9_./:+@-]{1,512}""")
internal val packageId = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*""")

internal fun backupLabel(value: String, max: Int = 128) =
    value.length <= max && value.isNotBlank() && value.none(Char::isISOControl)

internal fun JsonPrimitive?.backupString(): String? = this?.takeIf { it.isString }?.content
