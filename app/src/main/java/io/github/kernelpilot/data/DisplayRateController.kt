package io.github.kernelpilot.data

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings.System as SystemSettings
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val settingsCommand = "settings --user current"
private const val minKey = "min_refresh_rate"
private const val peakKey = "peak_refresh_rate"

internal data class DisplayRatePolicy(val min: String, val peak: String) {
    val minHz get() = min.toFloatOrNull()
    val peakHz get() = peak.toFloatOrNull()

    fun matches(other: DisplayRatePolicy) = minHz == other.minHz && peakHz == other.peakHz

    private fun Float?.configuredRate(highest: Float): Float? =
        if (this == Float.POSITIVE_INFINITY) highest else this?.takeIf { it.isFinite() && it > 0f }

    fun limitAt(highest: Float): Float? {
        val floor = minHz.configuredRate(highest) ?: 0f
        val ceiling = peakHz.configuredRate(highest) ?: return floor.takeIf { it >= highest }
        // AOSP caps the range at max(peak, min), so the developer-option floor can win.
        return maxOf(floor, ceiling)
    }

    fun forcedAt(highest: Float): Boolean =
        minHz.configuredRate(highest).matchesDisplayRate(limitAt(highest))

    companion object {
        fun forRate(rate: Float, force: Boolean) =
            DisplayRatePolicy(if (force) rate.toString() else "0.0", rate.toString())

        fun parse(values: List<String>): DisplayRatePolicy? {
            if (values.size != 2) return null
            val rates = values.map(String::trim)
            // AOSP uses Infinity to request the highest rate. Keep ROM-specific
            // numeric sentinels as entered so Restore can write them back exactly.
            if (rates.any { it != "null" && it.toFloatOrNull()?.let(Float::isNaN) != false }) return null
            return DisplayRatePolicy(rates[0], rates[1])
        }
    }
}

internal class DisplayRateController(
    private val root: Privileged,
    private val settings: Settings,
    private val context: Context,
) {
    private val lock = Mutex()
    private val discoveryLock = Mutex()
    private var profilePanelModes: List<DisplayPanelMode> = emptyList()
    private val lastPolicy = MutableStateFlow<DisplayRatePolicy?>(null)
    val policy = lastPolicy.asStateFlow()

    suspend fun refreshPolicy(hasRoot: Boolean) = lock.withLock {
        val privileged = if (hasRoot) readSystemPolicy()?.policy else null
        lastPolicy.value = privileged ?: withContext(Dispatchers.IO) {
            runCatching {
                DisplayRatePolicy.parse(listOf(minKey, peakKey).map { SystemSettings.getString(context.contentResolver, it) ?: "null" })
            }.getOrNull()
        }
    }

    suspend fun panelInfo(): DisplayPanelInfo = onLane(Lane.DISCOVERY) {
        val result = root.run(
            "dumpsys -t 3 display | grep -E 'mBaseDisplayInfo=.*displayId[= ]+0,|mPhysicalDisplayId=|" +
                "mSfDisplayModes=|mActiveSfDisplayMode=|^[[:space:]]*(DisplayMode[{]|mDefaultRefreshRate:)'",
            timeoutMs = 4_000,
        )
        if (result.ok) DisplayPanelModes.panelInfo(result.out) else DisplayPanelInfo()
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

    /** A foreground profile's temporary override, independent of the Kernel Tweaks Restore setting. */
    inner class ProfileOverride {
        private var original: SystemPolicy? = null
        val needsRestore get() = original != null

        suspend fun apply(rate: Float?, force: Boolean = true): Boolean {
            if (rate == null && original == null) return true
            val target = rate?.let { requested ->
                profileDisplay()?.modes?.firstOrNull { requested.matchesDisplayRate(it.rate) }
                    ?.let { DisplayRatePolicy.forRate(it.rate, force) }
            }
            return lock.withLock {
                if (target == null) {
                    val restored = withContext(NonCancellable) { restoreLocked() }
                    return@withLock restored && rate == null
                }
                val system = readSystemPolicy() ?: return@withLock false
                if (system.policy.matches(target)) {
                    lastPolicy.value = system.policy
                    return@withLock true
                }
                withContext(NonCancellable) {
                    if (original == null) original = system
                    if (write(system.command, system.policy, target) && read(system.command)?.matches(target) == true) {
                        lastPolicy.value = target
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
            lastPolicy.value = saved.policy
            return true
        }
    }

    private data class Baseline(val policy: DisplayRatePolicy, val preferredMode: String? = null) {
        fun encode(): String = "${policy.min} ${policy.peak}" +
            (preferredMode?.let { "|$it" } ?: "")
    }

    private suspend fun readBaseline(): Baseline? {
        val saved = settings.get(Settings.displayRateBaseline)
        val policy = DisplayRatePolicy.parse(saved.substringBefore('|').split(' ')) ?: return null
        val mode = saved.substringAfter('|', "").takeIf(String::isNotEmpty)?.let(::parsePreferredMode)
        return Baseline(policy, mode)
    }

    // Keep the original Android settings, including absent keys, for an explicit Restore.
    suspend fun apply(rate: Float?, force: Boolean): DisplayRatePolicy? = lock.withLock {
        if (rate != null && (!rate.isFinite() || rate <= 0f)) return@withLock null
        val system = readSystemPolicy() ?: return@withLock null
        val before = system.policy
        val baseline = readBaseline()
        val target = if (rate == null) baseline?.policy ?: return@withLock null else DisplayRatePolicy.forRate(rate, force)
        if (rate != null && target.matches(before)) {
            lastPolicy.value = before
            return@withLock before
        }
        val originalMode = baseline?.preferredMode
        val beforeMode = if (originalMode != null) readPreferredMode() ?: return@withLock null else null
        withContext(NonCancellable) {
            if (baseline == null) settings.set(Settings.displayRateBaseline, Baseline(before).encode())
            if (originalMode != null && originalMode != beforeMode && !setPreferredMode(originalMode)) {
                if (beforeMode != null) setPreferredMode(beforeMode)
                return@withContext null
            }
            if (!write(system.command, before, target) || read(system.command)?.matches(target) != true) {
                write(system.command, target, before)
                if (beforeMode != null && originalMode != beforeMode) setPreferredMode(beforeMode)
                null
            } else {
                if (rate == null) settings.set(Settings.displayRateBaseline, "")
                else if (baseline != null && originalMode != null) {
                    settings.set(Settings.displayRateBaseline, Baseline(baseline.policy).encode())
                }
                lastPolicy.value = target
                target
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

    private suspend fun readSystemPolicy(): SystemPolicy? = onLane(Lane.INTERACTIVE) {
        read(settingsCommand)?.let { return@onLane SystemPolicy(settingsCommand, it) }
        val currentUser = root.run("am get-current-user", timeoutMs = 3_000)
        val userId = currentUser.out.singleOrNull()?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        if (!currentUser.ok || userId == null) return@onLane null
        val command = "settings --user $userId"
        read(command)?.let { SystemPolicy(command, it) }
    }

    private suspend fun read(command: String): DisplayRatePolicy? = onLane(Lane.INTERACTIVE) {
        val result = root.run(
            "minimum=\$($command get system $minKey) && peak=\$($command get system $peakKey) && " +
                "printf 'min=%s\\npeak=%s\\n' \"\$minimum\" \"\$peak\"",
            timeoutMs = 3_000,
        )
        if (!result.ok) return@onLane null
        val min = result.out.singleOrNull { it.startsWith("min=") }?.substringAfter('=') ?: return@onLane null
        val peak = result.out.singleOrNull { it.startsWith("peak=") }?.substringAfter('=') ?: return@onLane null
        DisplayRatePolicy.parse(listOf(min, peak))
    }

    private suspend fun write(command: String, before: DisplayRatePolicy, target: DisplayRatePolicy): Boolean = onLane(Lane.INTERACTIVE) {
        val min = settingWrite(command, minKey, target.min)
        val peak = settingWrite(command, peakKey, target.peak)
        val script = if ((target.minHz ?: 0f) < (before.minHz ?: 0f)) "$min && $peak" else "$peak && $min"
        root.run(script).ok
    }

    private fun settingWrite(command: String, key: String, value: String): String =
        if (value == "null") "$command delete system $key" else "$command put system $key ${q(value)}"
}
