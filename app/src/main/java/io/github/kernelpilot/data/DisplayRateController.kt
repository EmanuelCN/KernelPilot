package io.github.kernelpilot.data

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings.Global as GlobalSettings
import android.provider.Settings.Secure as SecureSettings
import android.provider.Settings.System as SystemSettings
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val settingsCommand = "settings --user current"
private const val minKey = "min_refresh_rate"
private const val peakKey = "peak_refresh_rate"
private const val dfpsRead = "printf 'dfps=%s\\n' \"\$(getprop persist.vendor.dfps.level)\""

internal enum class OemSettingKey(val table: String, val key: String, val tag: String) {
    OPLUS_SECURE("secure", "oplus_customize_screen_refresh_rate", "oplus_sec"),
    OPLUS_SYSTEM("system", "oplus_customize_screen_refresh_rate", "oplus_sys"),
    ONEPLUS_GLOBAL("global", "oneplus_screen_refresh_rate", "oneplus"),
    MIUI_SECURE("secure", "miui_refresh_rate", "miui"),
    USER_SECURE("secure", "user_refresh_rate", "user_sec"),
    USER_SYSTEM("system", "user_refresh_rate", "user_sys"),
    SMART_FPS_SYSTEM("system", "is_smart_fps", "smart_fps"),
    SAMSUNG_MODE("secure", "refresh_rate_mode", "sam_mode"),
    SAMSUNG_COVER_MODE("secure", "refresh_rate_mode_cover", "sam_cover"),
    VIVO_GLOBAL("global", "vivo_screen_refresh_rate_mode", "vivo"),
    NUBIA_GLOBAL("global", "db_screen_rate", "nubia");

    val serializedKey: String get() = "$table:$key"

    companion object {
        fun fromSerialized(spec: String): OemSettingKey? =
            entries.firstOrNull { it.serializedKey == spec }
    }
}

internal data class OemDisplayHints(
    val isOplus: Boolean = false,
    val isXiaomi: Boolean = false,
    val isHyperOs: Boolean = false,
    val isSamsung: Boolean = false,
    val isVivo: Boolean = false,
    val sdkInt: Int = Build.VERSION_CODES.TIRAMISU,
    val defaultFpsSwitch: Boolean = false,
) {
    // MISettings defaults this switch to false. Only use the vendor path when we
    // can also snapshot the original level for Restore and temporary profiles.
    fun dfpsLevel(raw: String?): Int? = if (isXiaomi && !defaultFpsSwitch) {
        raw?.toIntOrNull()?.takeIf { it >= 24 }
    } else null

    companion object {
        fun fromProperties(props: Map<String, String>, sdkInt: Int = Build.VERSION_CODES.TIRAMISU): OemDisplayHints {
            val isHyperOs = !props["hyper"].isNullOrEmpty() || !props["hypercode"].isNullOrEmpty() ||
                props["miui"].equals("V816", ignoreCase = true)
            return OemDisplayHints(
                isOplus = listOf("oplus", "oppo", "realme", "oplusv").any { !props[it].isNullOrEmpty() },
                isXiaomi = isHyperOs || !props["miui"].isNullOrEmpty() || !props["miuicode"].isNullOrEmpty(),
                isHyperOs = isHyperOs,
                isSamsung = !props["oneui"].isNullOrEmpty(),
                isVivo = !props["vivo"].isNullOrEmpty(),
                sdkInt = sdkInt,
                defaultFpsSwitch = props["fpsswitch"] in setOf("1", "true", "y", "yes", "on"),
            )
        }
    }
}

internal object OemDisplayRates {
    fun oplusModeForRate(rate: Float): String = when {
        rate <= 65f -> "2"
        rate <= 95f -> "1"
        rate <= 125f -> "3"
        else -> "4"
    }

    fun oplusRateForMode(mode: String?): Float? = when (mode?.trim()) {
        "2" -> 60f
        "1" -> 90f
        "3" -> 120f
        "4" -> 144f
        else -> null
    }

    fun targetOverrides(
        rate: Float,
        force: Boolean,
        highest: Float?,
        current: Map<OemSettingKey, String>,
        hints: OemDisplayHints = OemDisplayHints(),
    ): Map<OemSettingKey, String> {
        val out = LinkedHashMap<OemSettingKey, String>()
        val hz = rate.roundToInt().coerceAtLeast(1).toString()
        val atHighest = highest != null && rate.matchesDisplayRate(highest)

        fun present(key: OemSettingKey): Boolean = current[key]?.let { it != "null" && it.isNotEmpty() } == true

        val oplusActive = present(OemSettingKey.OPLUS_SECURE) || present(OemSettingKey.OPLUS_SYSTEM) || hints.isOplus
        if (oplusActive) {
            val mode = oplusModeForRate(rate)
            out[OemSettingKey.OPLUS_SECURE] = mode
            if (present(OemSettingKey.OPLUS_SYSTEM)) out[OemSettingKey.OPLUS_SYSTEM] = mode
            if (present(OemSettingKey.USER_SYSTEM)) out[OemSettingKey.USER_SYSTEM] = hz
        } else if (present(OemSettingKey.ONEPLUS_GLOBAL)) {
            out[OemSettingKey.ONEPLUS_GLOBAL] = when {
                rate <= 65f -> "1"
                force -> "0"
                else -> "2"
            }
        }

        val xiaomiActive = present(OemSettingKey.MIUI_SECURE) || present(OemSettingKey.USER_SECURE) ||
            present(OemSettingKey.SMART_FPS_SYSTEM) || hints.isXiaomi || hints.isHyperOs
        if (xiaomiActive) {
            // HyperOS (DisplayFrameSettingHandler / Mirim) and MIUI PowerKeeper treat an absent
            // is_smart_fps as 1 (adaptive max Hz) and must see it updated before user_refresh_rate.
            out[OemSettingKey.SMART_FPS_SYSTEM] = if (!force && atHighest) "1" else "0"
            val legacyMiuiUserRate = !hints.isHyperOs && hints.sdkInt < Build.VERSION_CODES.TIRAMISU
            if (!legacyMiuiUserRate || present(OemSettingKey.USER_SECURE)) {
                out[OemSettingKey.USER_SECURE] = hz
            }
            if (legacyMiuiUserRate || present(OemSettingKey.USER_SYSTEM)) {
                out[OemSettingKey.USER_SYSTEM] = hz
            }
            out[OemSettingKey.MIUI_SECURE] = hz
        }

        val samsungActive = present(OemSettingKey.SAMSUNG_MODE) || present(OemSettingKey.SAMSUNG_COVER_MODE) || hints.isSamsung
        if (samsungActive) {
            val mode = when {
                rate <= 65f -> "0"
                force && current[OemSettingKey.SAMSUNG_MODE] == "2" -> "2"
                else -> "1"
            }
            if (present(OemSettingKey.SAMSUNG_MODE) || hints.isSamsung) out[OemSettingKey.SAMSUNG_MODE] = mode
            if (present(OemSettingKey.SAMSUNG_COVER_MODE)) out[OemSettingKey.SAMSUNG_COVER_MODE] = mode
        }

        val vivoActive = present(OemSettingKey.VIVO_GLOBAL) || hints.isVivo
        if (vivoActive) {
            out[OemSettingKey.VIVO_GLOBAL] = if (!force && atHighest) "1" else hz
        }

        if (present(OemSettingKey.NUBIA_GLOBAL)) {
            out[OemSettingKey.NUBIA_GLOBAL] = hz
        }

        if (present(OemSettingKey.USER_SYSTEM) && OemSettingKey.USER_SYSTEM !in out) {
            out[OemSettingKey.USER_SYSTEM] = hz
        }

        return out
    }

    fun inferredRate(oem: Map<OemSettingKey, String>): Float? {
        oplusRateForMode(oem[OemSettingKey.OPLUS_SECURE])?.let { return it }
        oplusRateForMode(oem[OemSettingKey.OPLUS_SYSTEM])?.let { return it }
        if (oem[OemSettingKey.ONEPLUS_GLOBAL] == "1") return 60f
        if (oem[OemSettingKey.SAMSUNG_MODE] == "0") return 60f
        for (key in listOf(
            OemSettingKey.MIUI_SECURE,
            OemSettingKey.USER_SECURE,
            OemSettingKey.USER_SYSTEM,
            OemSettingKey.VIVO_GLOBAL,
            OemSettingKey.NUBIA_GLOBAL,
        )) {
            val hz = oem[key]?.toFloatOrNull()?.takeIf { it.isFinite() && it >= 24f }
            if (hz != null) return hz
        }
        return null
    }

    fun buildWriteCommands(command: String, before: DisplayRatePolicy, target: DisplayRatePolicy): List<String> {
        val commands = ArrayList<String>()
        val written = HashSet<OemSettingKey>()

        fun emitOem(key: OemSettingKey, forceWrite: Boolean = false): Boolean {
            val value = target.oem[key] ?: return false
            if (!written.add(key)) return false
            if (!forceWrite && (before.oem[key] ?: "null") == value) return false
            commands += settingWrite(command, key.table, key.key, value)
            return true
        }

        // Xiaomi HyperOS/MIUI (MISettings order): toggle is_smart_fps first and allow its
        // observers (Mirim, DisplayFrameSettingHandler, PowerKeeper) to settle before updating
        // user_refresh_rate, AOSP min/peak, and finally miui_refresh_rate.
        val xiaomiWrite = OemSettingKey.SMART_FPS_SYSTEM in target.oem || OemSettingKey.MIUI_SECURE in target.oem
        val smartFpsChanged = emitOem(OemSettingKey.SMART_FPS_SYSTEM)
        if (smartFpsChanged && xiaomiWrite) {
            commands += "(sleep 0.05 2>/dev/null || true)"
        }
        var userRateChanged = false
        if (xiaomiWrite) {
            if (emitOem(OemSettingKey.USER_SECURE)) userRateChanged = true
            if (emitOem(OemSettingKey.USER_SYSTEM)) userRateChanged = true
        }

        val min = settingWrite(command, "system", minKey, target.min)
        val peak = settingWrite(command, "system", peakKey, target.peak)
        if ((target.minHz ?: 0f) < (before.minHz ?: 0f)) {
            commands += min
            commands += peak
        } else {
            commands += peak
            commands += min
        }

        for (key in target.oem.keys) {
            if (key == OemSettingKey.MIUI_SECURE) continue
            emitOem(key)
        }
        // Commit miui_refresh_rate last so DisplayModeDirectorImpl receives the final ceiling after
        // is_smart_fps and user_refresh_rate have been updated.
        val reassertMiui = (smartFpsChanged || userRateChanged) && target.oem[OemSettingKey.MIUI_SECURE]?.let { it != "null" } == true
        emitOem(OemSettingKey.MIUI_SECURE, forceWrite = reassertMiui)
        return commands
    }

    private fun settingWrite(command: String, table: String, key: String, value: String): String =
        if (value == "null") "$command delete $table $key" else "$command put $table $key ${q(value)}"

    fun encode(values: Map<OemSettingKey, String>): String =
        values.entries.joinToString(",") { (k, v) -> "${k.serializedKey}=$v" }

    fun decode(raw: String): Map<OemSettingKey, String>? {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<OemSettingKey, String>()
        for (entry in raw.split(',')) {
            val eq = entry.indexOf('=')
            if (eq <= 0 || eq == entry.lastIndex) return null
            val key = OemSettingKey.fromSerialized(entry.substring(0, eq)) ?: return null
            val value = entry.substring(eq + 1).trim()
            if (value.isEmpty() || value.any { it == '|' || it == ',' || it.isWhitespace() }) return null
            out[key] = value
        }
        return out
    }
}

internal data class DisplayRatePolicy(
    val min: String,
    val peak: String,
    val oem: Map<OemSettingKey, String> = emptyMap(),
    val dfps: Int? = null,
) {
    val minHz get() = min.toFloatOrNull()
    val peakHz get() = peak.toFloatOrNull()

    fun matches(other: DisplayRatePolicy): Boolean =
        minHz == other.minHz && peakHz == other.peakHz &&
            (other.dfps == null || dfps == other.dfps) &&
            other.oem.all { (key, expected) -> (oem[key] ?: "null") == expected }

    fun target(rate: Float, force: Boolean, highest: Float?, hints: OemDisplayHints): DisplayRatePolicy {
        val overrides = OemDisplayRates.targetOverrides(rate, force, highest, oem, hints)
        return forRate(rate, force, overrides).copy(dfps = dfps?.let { rate.roundToInt() })
    }

    fun acceptsPanelRate(active: Float?): Boolean {
        val level = dfps ?: return true
        val hz = active?.roundToInt() ?: return false
        return if (minHz.matchesDisplayRate(peakHz)) hz == level else hz <= level
    }

    private fun Float?.configuredRate(highest: Float): Float? =
        if (this == Float.POSITIVE_INFINITY) highest else this?.takeIf { it.isFinite() && it > 0f }

    fun limitAt(highest: Float): Float? {
        val floor = minHz.configuredRate(highest)
        val ceiling = peakHz.configuredRate(highest)
        // Stock Xiaomi Settings can leave the Android peak at 120 when selecting 60.
        if (dfps != null) return ceiling?.takeIf { it.roundToInt() == dfps } ?: dfps.toFloat()
        if (floor == null && ceiling == null) return OemDisplayRates.inferredRate(oem)
        val effectiveFloor = floor ?: 0f
        if (ceiling == null) return effectiveFloor.takeIf { it >= highest }
        // AOSP caps the range at max(peak, min), so the developer-option floor can win.
        return maxOf(effectiveFloor, ceiling)
    }

    fun forcedAt(highest: Float): Boolean =
        minHz.configuredRate(highest).matchesDisplayRate(limitAt(highest))

    companion object {
        fun forRate(
            rate: Float,
            force: Boolean,
            oem: Map<OemSettingKey, String> = emptyMap(),
        ) = DisplayRatePolicy(if (force) rate.toString() else "0.0", rate.toString(), oem)

        fun parse(values: List<String>, oem: Map<OemSettingKey, String> = emptyMap()): DisplayRatePolicy? {
            if (values.size != 2) return null
            val rates = values.map(String::trim)
            // AOSP uses Infinity to request the highest rate. Keep ROM-specific
            // numeric sentinels as entered so Restore can write them back exactly.
            if (rates.any { it != "null" && it.toFloatOrNull()?.let(Float::isNaN) != false }) return null
            return DisplayRatePolicy(rates[0], rates[1], oem)
        }
    }
}

/** Read only the requested UI fields back through the shell, with one query per settings table.
 * Keep write snapshots on individual gets so an incomplete list cannot affect a restore. */
internal fun settingsQuery(command: String, table: String, fields: Map<String, String>): String {
    val filter = fields.entries.joinToString(";") { (key, alias) -> "s/^$key=/$alias=/p" }
    return "{ $command list $table && echo __kp_ok; } | sed -n " + q("$filter;/^__kp_ok$/p")
}

internal class DisplayRateController(
    private val root: Privileged,
    private val settings: Settings,
    private val context: Context,
) {
    private val lock = Mutex()
    private val discoveryLock = Mutex()
    @Volatile private var profilePanelModes: List<DisplayPanelMode> = emptyList()
    private val lastPolicy = MutableStateFlow<DisplayRatePolicy?>(null)
    val policy = lastPolicy.asStateFlow()

    @Volatile private var cachedHints: OemDisplayHints? = null

    suspend fun refreshPolicy(hasRoot: Boolean) = lock.withLock {
        val privileged = if (hasRoot) readMenuPolicy() ?: readSystemPolicy()?.policy else null
        lastPolicy.value = privileged ?: withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val min = SystemSettings.getString(resolver, minKey) ?: "null"
                val peak = SystemSettings.getString(resolver, peakKey) ?: "null"
                val oem = LinkedHashMap<OemSettingKey, String>()
                for (entry in OemSettingKey.entries) {
                    val value = when (entry.table) {
                        "secure" -> SecureSettings.getString(resolver, entry.key)
                        "global" -> GlobalSettings.getString(resolver, entry.key)
                        else -> SystemSettings.getString(resolver, entry.key)
                    }
                    if (!value.isNullOrBlank()) oem[entry] = value.trim()
                }
                DisplayRatePolicy.parse(listOf(min, peak), oem)
            }.getOrNull()
        }
    }

    suspend fun panelInfo(): DisplayPanelInfo = onLane(Lane.DISCOVERY) {
        val result = root.run(
            "dumpsys -t 3 display | grep -E 'mBaseDisplayInfo=.*displayId[= ]+0,|mPhysicalDisplayId=|" +
                "mSfDisplayModes=|mActiveSfDisplayMode=|^[[:space:]]*(DisplayMode[{]|mDefaultRefreshRate:)'",
            timeoutMs = 4_000,
        )
        if (result.ok) {
            DisplayPanelModes.panelInfo(result.out).also { info ->
                if (info.modes.isNotEmpty()) profilePanelModes = info.modes
            }
        } else DisplayPanelInfo()
    }

    private data class SystemPolicy(val command: String, val policy: DisplayRatePolicy)

    suspend fun profileDisplay(): DisplayRates? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val display = context.getSystemService(DisplayManager::class.java)?.refreshRates() ?: return null
        val panel = discoveryLock.withLock {
            if (profilePanelModes.isEmpty() && root.isRoot) profilePanelModes = panelInfo().modes
            profilePanelModes
        }
        return display.copy(modes = DisplayPanelModes.profileChoices(display.active, panel + display.modes))
    }

    private suspend fun oemHints(): OemDisplayHints {
        cachedHints?.let { return it }
        return onLane(Lane.DISCOVERY) {
            val result = root.run(
                "printf 'oplus=%s\\noppo=%s\\nrealme=%s\\noplusv=%s\\nmiui=%s\\nmiuicode=%s\\nhyper=%s\\nhypercode=%s\\noneui=%s\\nvivo=%s\\n' " +
                    "\"\$(getprop ro.build.version.oplusrom)\" " +
                    "\"\$(getprop ro.build.version.opporom)\" " +
                    "\"\$(getprop ro.build.version.realmeui)\" " +
                    "\"\$(getprop ro.oplus.version)\" " +
                    "\"\$(getprop ro.miui.ui.version.name)\" " +
                    "\"\$(getprop ro.miui.ui.version.code)\" " +
                    "\"\$(getprop ro.mi.os.version.name)\" " +
                    "\"\$(getprop ro.mi.os.version.code)\" " +
                    "\"\$(getprop ro.build.version.oneui)\" " +
                    "\"\$(getprop ro.vivo.os.version)\"; " +
                    "printf 'fpsswitch=%s\\n' \"\$(getprop ro.vendor.fps.switch.default)\"",
                timeoutMs = 3_000,
            )
            val props = if (result.ok) {
                result.out.mapNotNull { line ->
                    val eq = line.indexOf('=')
                    if (eq > 0) line.substring(0, eq) to line.substring(eq + 1).trim() else null
                }.toMap()
            } else emptyMap()
            val hints = OemDisplayHints.fromProperties(props, Build.VERSION.SDK_INT)
            if (result.ok) cachedHints = hints
            hints
        }
    }

    private fun currentDisplayRates(): DisplayRates? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            context.getSystemService(DisplayManager::class.java)?.refreshRates()
        } else null

    private fun sameResolutionModeFor(rate: Float, display: DisplayRates?): DisplayPanelMode? {
        val active = display?.active ?: return null
        val candidates = (profilePanelModes + display.modes).filter { it.sameResolution(active) }
        return candidates.firstOrNull { rate.matchesDisplayRate(it.rate) }
    }

    /** A foreground profile's temporary override, independent of the Kernel Tweaks Restore setting. */
    inner class ProfileOverride {
        private var original: SystemPolicy? = null
        val needsRestore get() = original != null

        suspend fun apply(rate: Float?, force: Boolean = true): Boolean {
            if (rate == null && original == null) return true
            val display = rate?.let { profileDisplay() }
            val chosen = rate?.let { requested ->
                display?.modes?.firstOrNull { requested.matchesDisplayRate(it.rate) }
            }
            val highest = display?.modes?.maxOfOrNull { it.rate }
            return lock.withLock {
                if (chosen == null) {
                    val restored = withContext(NonCancellable) { restoreLocked() }
                    return@withLock restored && rate == null
                }
                val system = readSystemPolicy() ?: return@withLock false
                val hints = oemHints()
                val target = system.policy.target(chosen.rate, force, highest, hints)
                if (system.policy.matches(target) && panelMatches(target)) {
                    lastPolicy.value = system.policy
                    return@withLock true
                }
                withContext(NonCancellable) {
                    if (original == null) {
                        val savedOem = target.oem.keys.associateWith { key -> system.policy.oem[key] ?: "null" }
                        original = system.copy(policy = system.policy.copy(oem = savedOem))
                    }
                    val confirmed = writeAndVerify(system.command, system.policy, target)
                    if (confirmed != null) {
                        lastPolicy.value = confirmed
                        true
                    } else {
                        restoreLocked()
                        false
                    }
                }
            }
        }

        private suspend fun restoreLocked(): Boolean {
            val saved = original ?: return true
            val before = read(saved.command) ?: return false
            if (!before.matches(saved.policy) &&
                (!write(saved.command, before, saved.policy) || read(saved.command)?.matches(saved.policy) != true)
            ) return false
            original = null
            lastPolicy.value = read(saved.command) ?: saved.policy
            return true
        }
    }

    internal data class Baseline(
        val policy: DisplayRatePolicy,
        val preferredMode: String? = null,
    ) {
        fun encode(): String {
            val base = "${policy.min} ${policy.peak}"
            val oem = OemDisplayRates.encode(policy.oem)
            return when {
                policy.dfps != null -> "$base|${preferredMode.orEmpty()}|$oem|${policy.dfps}"
                oem.isNotEmpty() -> "$base|${preferredMode.orEmpty()}|$oem"
                preferredMode != null -> "$base|$preferredMode"
                else -> base
            }
        }

        companion object {
            fun decode(saved: String, parseMode: (String) -> String?): Baseline? {
                if (saved.isEmpty()) return null
                val parts = saved.split('|', limit = 4)
                val dfps = parts.getOrNull(3)?.let { it.toIntOrNull()?.takeIf { hz -> hz >= 24 } ?: return null }
                val oem = if (parts.size >= 3) OemDisplayRates.decode(parts[2]) ?: return null else emptyMap()
                val policy = DisplayRatePolicy.parse(parts[0].split(' '), oem) ?: return null
                val mode = parts.getOrNull(1)?.takeIf(String::isNotEmpty)?.let(parseMode)
                return Baseline(policy.copy(dfps = dfps), mode)
            }
        }
    }

    private suspend fun readBaseline(): Baseline? =
        Baseline.decode(settings.get(Settings.displayRateBaseline), ::parsePreferredMode)

    // Keep the original Android and OEM settings, including absent keys, for an explicit Restore.
    suspend fun apply(rate: Float?, force: Boolean): DisplayRatePolicy? = lock.withLock {
        if (rate != null && (!rate.isFinite() || rate <= 0f)) return@withLock null
        val system = readSystemPolicy() ?: return@withLock null
        val before = system.policy
        val baseline = readBaseline()
        val display = currentDisplayRates()
        val highest = (profilePanelModes + display?.modes.orEmpty()).maxOfOrNull { it.rate }
        val target = if (rate == null) {
            baseline?.policy ?: return@withLock null
        } else {
            before.target(rate, force, highest, oemHints())
        }

        // On Android 13+, enforcing a same-resolution mode via DisplayManager prevents OEM
        // display directors (such as ColorOS) from overriding min/peak settings at low brightness
        // or per-app allowlists. Resolution-changing modes still require explicit preferMode().
        val autoPreferredTarget = if (rate != null && force && target.dfps == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sameResolutionModeFor(rate, display)?.let { "${it.width} ${it.height} ${it.rate}" }
        } else null

        val originalMode = baseline?.preferredMode
        val needsModeRead = originalMode != null || autoPreferredTarget != null
        val beforeMode = if (needsModeRead) readPreferredMode() else null
        if (originalMode != null && beforeMode == null) return@withLock null

        val desiredMode = when {
            rate == null -> originalMode
            autoPreferredTarget != null && beforeMode != null -> autoPreferredTarget
            originalMode != null -> originalMode
            else -> null
        }

        if (rate != null && before.matches(target) && (desiredMode == null || desiredMode == beforeMode) && panelMatches(target)) {
            lastPolicy.value = before
            return@withLock before
        }

        val baselineOem = baseline?.policy?.oem.orEmpty().toMutableMap()
        if (rate != null) {
            for (key in target.oem.keys) {
                if (key !in baselineOem) baselineOem[key] = before.oem[key] ?: "null"
            }
        }
        val nextBaselinePolicy = (baseline?.policy ?: before).copy(
            oem = baselineOem, dfps = baseline?.policy?.dfps ?: before.dfps,
        )

        withContext(NonCancellable) {
            if (baseline?.policy != nextBaselinePolicy) {
                settings.set(Settings.displayRateBaseline, Baseline(nextBaselinePolicy, originalMode).encode())
            }
            if (originalMode != null && desiredMode == originalMode && originalMode != beforeMode && !setPreferredMode(originalMode)) {
                if (beforeMode != null) setPreferredMode(beforeMode)
                return@withContext null
            }
            val verified = writeAndVerify(system.command, before, target, restoring = rate == null)
            if (verified == null) {
                val rollback = before.copy(oem = target.oem.keys.associateWith { key -> before.oem[key] ?: "null" })
                write(system.command, target, rollback)
                if (beforeMode != null && desiredMode == originalMode && originalMode != beforeMode) setPreferredMode(beforeMode)
                null
            } else {
                var savedPreferredMode = originalMode
                if (autoPreferredTarget != null && beforeMode != null && autoPreferredTarget != beforeMode) {
                    if (setPreferredMode(autoPreferredTarget)) {
                        savedPreferredMode = originalMode ?: beforeMode
                    }
                } else if (rate != null && !force && originalMode != null) {
                    savedPreferredMode = null
                }

                if (rate == null) {
                    settings.set(Settings.displayRateBaseline, "")
                } else {
                    settings.set(Settings.displayRateBaseline, Baseline(nextBaselinePolicy, savedPreferredMode).encode())
                }
                val confirmed = if (target.dfps != null) verified else read(system.command) ?: target
                lastPolicy.value = confirmed
                confirmed
            }
        }
    }

    /** The caller explicitly authorizes Android's persistent preferred-mode setting. */
    suspend fun preferMode(mode: DisplayPanelMode): Boolean = lock.withLock {
        if (mode.width <= 0 || mode.height <= 0 || !mode.rate.isFinite() || mode.rate <= 0f) return@withLock false
        val target = "${mode.width} ${mode.height} ${mode.rate}"
        val before = readPreferredMode() ?: return@withLock false
        if (target == before) return@withLock true
        val saved = readBaseline()
        val policy = saved?.policy ?: readSystemPolicy()?.policy ?: return@withLock false
        val original = saved?.preferredMode ?: before
        withContext(NonCancellable) {
            settings.set(Settings.displayRateBaseline, Baseline(policy, original).encode())
            if (setPreferredMode(target)) true else {
                if (setPreferredMode(before)) settings.set(Settings.displayRateBaseline, saved?.encode().orEmpty())
                false
            }
        }
    }

    private suspend fun readPreferredMode(): String? = onLane(Lane.INTERACTIVE) {
        val prefix = "User preferred display mode:"
        val result = root.run("cmd display get-user-preferred-display-mode 0", timeoutMs = 3_000)
        if (!result.ok) return@onLane null
        val mode = result.out.singleOrNull { it.trimStart().startsWith(prefix) }?.substringAfter(prefix)?.trim()
        mode?.let(::parsePreferredMode)
    }

    private suspend fun setPreferredMode(mode: String): Boolean = onLane(Lane.INTERACTIVE) {
        val command = if (mode == "null") "clear-user-preferred-display-mode 0"
            else "set-user-preferred-display-mode $mode 0"
        root.run("cmd display $command", timeoutMs = 3_000).ok && readPreferredMode() == mode
    }

    private fun parsePreferredMode(value: String): String? {
        if (value == "null") return value
        val parts = value.split(' ')
        if (parts.size != 3) return null
        val width = parts[0].toIntOrNull() ?: return null
        val height = parts[1].toIntOrNull() ?: return null
        val hz = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        if ((width <= 0 || height <= 0) && hz <= 0f) return null
        return "$width $height $hz"
    }

    private suspend fun readMenuPolicy(): DisplayRatePolicy? = onLane(Lane.INTERACTIVE) {
        val tables = OemSettingKey.entries.groupBy { it.table }
        val script = tables.entries.joinToString("; ") { (table, keys) ->
            val fields = keys.associateTo(linkedMapOf()) { it.key to it.tag }
            if (table == "system") {
                fields[minKey] = "min"
                fields[peakKey] = "peak"
            }
            settingsQuery(settingsCommand, table, fields)
        }
        val result = root.run("$script; $dfpsRead", timeoutMs = 3_500)
        if (!result.ok || result.out.count { it == "__kp_ok" } != tables.size) return@onLane null
        parsePolicy(result.out, missing = "null")
    }

    private suspend fun readSystemPolicy(): SystemPolicy? = onLane(Lane.INTERACTIVE) {
        read(settingsCommand)?.let { return@onLane SystemPolicy(settingsCommand, it) }
        val currentUser = root.run("am get-current-user", timeoutMs = 3_000)
        val userId = currentUser.out.singleOrNull()?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        if (!currentUser.ok || userId == null) return@onLane null
        val command = "settings --user $userId"
        read(command)?.let { SystemPolicy(command, it) }
    }

    private suspend fun read(command: String): DisplayRatePolicy? = onLane(Lane.INTERACTIVE) {
        val oemReads = OemSettingKey.entries.joinToString("; ") { entry ->
            "v_${entry.tag}=\$($command get ${entry.table} ${entry.key} 2>/dev/null || echo null); " +
                "printf '${entry.tag}=%s\\n' \"\$v_${entry.tag}\""
        }
        val result = root.run(
            "minimum=\$($command get system $minKey) && peak=\$($command get system $peakKey) && " +
                "printf 'min=%s\\npeak=%s\\n' \"\$minimum\" \"\$peak\" && { $oemReads; $dfpsRead; }",
            timeoutMs = 3_500,
        )
        if (!result.ok) return@onLane null
        parsePolicy(result.out)
    }

    private suspend fun parsePolicy(lines: List<String>, missing: String? = null): DisplayRatePolicy? {
        val values = lines.mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq > 0) line.substring(0, eq) to line.substring(eq + 1).trim() else null
        }.toMap()
        val min = values["min"] ?: missing ?: return null
        val peak = values["peak"] ?: missing ?: return null
        val oem = LinkedHashMap<OemSettingKey, String>()
        for (entry in OemSettingKey.entries) {
            val raw = values[entry.tag]
            if (!raw.isNullOrEmpty() && raw != "null") oem[entry] = raw
        }
        val dfps = values["dfps"]?.takeIf { it.isNotEmpty() }?.let { oemHints().dfpsLevel(it) }
        return DisplayRatePolicy.parse(listOf(min, peak), oem)?.copy(dfps = dfps)
    }

    private suspend fun panelMatches(target: DisplayRatePolicy): Boolean {
        if (target.dfps == null) return true
        val result = onLane(Lane.INTERACTIVE) {
            root.run(
                "dumpsys -t 2 display | grep -E 'mBaseDisplayInfo=.*displayId[= ]+0,|mPhysicalDisplayId=|mActiveSfDisplayMode='",
                timeoutMs = 3_000,
            )
        }
        return result.ok && target.acceptsPanelRate(DisplayPanelModes.activeRate(result.out))
    }

    private suspend fun writeAndVerify(
        command: String, before: DisplayRatePolicy, target: DisplayRatePolicy, restoring: Boolean = false,
    ): DisplayRatePolicy? {
        if (!write(command, before, target)) return null
        suspend fun confirmed(): DisplayRatePolicy? {
            val actual = read(command) ?: return null
            // An adaptive baseline only specifies the configured level, not an instantaneous mode.
            return actual.takeIf { it.matches(target) && (restoring || panelMatches(target)) }
        }
        confirmed()?.let { return it }
        if (target.dfps == null) return null
        // The vendor service updates the property and SurfaceFlinger asynchronously.
        delay(300)
        return confirmed()
    }

    private suspend fun write(command: String, before: DisplayRatePolicy, target: DisplayRatePolicy): Boolean = onLane(Lane.INTERACTIVE) {
        val commands = OemDisplayRates.buildWriteCommands(command, before, target)
        val script = commands.joinToString(" && ")
        val hz = target.dfps ?: return@onLane root.run(script).ok
        if (before.dfps == null) return@onLane false
        val helper = "CLASSPATH=${q(context.packageCodePath)} /system/bin/app_process /system/bin ${XiaomiDisplayFeature::class.java.name} $hz"
        root.run("$script && $helper").ok
    }
}
