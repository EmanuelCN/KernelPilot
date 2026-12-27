package io.github.kernelpilot.profiles

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import io.github.kernelpilot.R
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.DisplayRateController
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.data.settingsQuery
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.NodePolicy
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.Validation
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.kernel.migrateSaved
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings as AndroidSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Reads and writes the Android-level "special parameters" through the root shell. */
object SpecialSettings {
    /** Groups of Android settings a profile can change; each is captured and restored as a unit. */
    enum class Field { WIFI, SAVER, LOCATION, RESOLUTION, DENSITY, ORIENTATION, BRIGHTNESS, REFRESH_RATE }

    fun fields(p: SpecialParams): Set<Field> = buildSet {
        if (p.wifi != null) add(Field.WIFI); if (p.batterySaver != null) add(Field.SAVER); if (p.locationMode != null) add(Field.LOCATION)
        if (p.resolution != null) add(Field.RESOLUTION); if (p.density != null) add(Field.DENSITY)
        if (p.orientation != null) add(Field.ORIENTATION); if (p.brightnessPercent != null) add(Field.BRIGHTNESS)
        if (p.refreshRateHz != null) add(Field.REFRESH_RATE)
    }

    /** Raw current values, one "key=value" line each; wm prints its physical and override lines. */
    suspend fun snapshot(priv: Privileged): Map<String, String> {
        val r = priv.run(
            "echo wifi=\$(settings get global wifi_on); echo saver=\$(settings get global low_power); " +
                "echo loc=\$(settings get secure location_mode); wm size | sed 's/^/size=/'; wm density | sed 's/^/density=/'; " +
                "echo rot_auto=\$(settings get system accelerometer_rotation); echo rot=\$(settings get system user_rotation); " +
                "echo bri_auto=\$(settings get system screen_brightness_mode); echo bri=\$(settings get system screen_brightness)",
            timeoutMs = 15_000,
        )
        return parseSnapshot(r.out)
    }

    private fun parseSnapshot(lines: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (l in lines) {
            val k = l.substringBefore('=', ""); if (k.isEmpty()) continue
            val v = l.substringAfter('=').trim()
            // wm: "Physical size: 1080x2400" and, when set, "Override size: 720x1600".
            if (k == "size" || k == "density") { if (v.startsWith("Override", true)) out["${k}_override"] = v.substringAfter(':').trim() else out[k] = v.substringAfter(':').trim() }
            else out[k] = v
        }
        return out
    }

    /** Current values for the profile editor. */
    suspend fun read(priv: Privileged): SpecialParams {
        val reads = listOf(
            settingsQuery("settings", "global", mapOf("wifi_on" to "wifi", "low_power" to "saver")),
            settingsQuery("settings", "secure", mapOf("location_mode" to "loc")),
            settingsQuery("settings", "system", mapOf("user_rotation" to "rot", "screen_brightness" to "bri")),
        )
        val result = priv.run(reads.joinToString("; ") +
            "; wm size | sed 's/^/size=/'; wm density | sed 's/^/density=/'", timeoutMs = 15_000)
        val s = if (result.ok && result.out.count { it == "__kp_ok" } == reads.size) parseSnapshot(result.out)
            else snapshot(priv)
        return SpecialParams(
            wifi = s["wifi"]?.toIntOrNull()?.let { it != 0 },
            batterySaver = s["saver"]?.toIntOrNull()?.let { it == 1 },
            locationMode = s["loc"]?.toIntOrNull(),
            resolution = (s["size_override"] ?: s["size"])?.takeIf { it.matches(Regex("\\d+x\\d+")) },
            density = (s["density_override"] ?: s["density"])?.toIntOrNull(),
            orientation = s["rot"]?.toIntOrNull(),
            brightnessPercent = s["bri"]?.toIntOrNull()?.let { (it * 100 + 127) / 255 },
        )
    }

    private fun power(on: Boolean, sdk: Int) = if (sdk >= 29) "cmd power set-mode ${if (on) 1 else 0}" else "settings put global low_power ${if (on) 1 else 0}"
    private fun location(mode: Int, sdk: Int) = if (sdk >= 30) "cmd location set-location-enabled ${mode != 0}" else "settings put secure location_mode $mode"

    /** Builds commands only from typed, range-checked values. */
    fun commands(p: SpecialParams, sdk: Int = Build.VERSION.SDK_INT): List<String> = buildList {
        p.wifi?.let { add("svc wifi ${if (it) "enable" else "disable"}") }
        p.batterySaver?.let { add(power(it, sdk)) }
        p.locationMode?.takeIf { it in 0..3 }?.let { add(location(it, sdk)) }
        p.resolution?.let { r -> if (r == "reset") add("wm size reset") else if (r.matches(Regex("^\\d{3,5}x\\d{3,5}$"))) add("wm size $r") }
        p.density?.let { d -> if (d == 0) add("wm density reset") else if (d in 72..1000) add("wm density $d") }
        p.orientation?.takeIf { it in 0..3 }?.let { add("settings put system accelerometer_rotation 0"); add("settings put system user_rotation $it") }
        p.brightnessPercent?.takeIf { it in 0..100 }?.let {
            add("settings put system screen_brightness_mode 0"); add("settings put system screen_brightness ${it * 255 / 100}")
        }
    }

    /**
     * Commands that put each of [fields] back exactly as [snap] found it, modes included (auto
     * rotation, adaptive brightness, no resolution override). A field whose original could not be
     * read is left out, and then the profile must not change it either.
     */
    fun restoreCommands(snap: Map<String, String>, fields: Set<Field>, sdk: Int = Build.VERSION.SDK_INT): Map<Field, List<String>> {
        fun int(k: String) = snap[k]?.toIntOrNull()
        val out = LinkedHashMap<Field, List<String>>()
        for (f in fields) when (f) {
            Field.WIFI -> int("wifi")?.let { out[f] = listOf("svc wifi ${if (it != 0) "enable" else "disable"}") }
            Field.SAVER -> int("saver")?.let { out[f] = listOf(power(it == 1, sdk)) }
            Field.LOCATION -> int("loc")?.takeIf { it in 0..3 }?.let { out[f] = listOf(location(it, sdk)) }
            Field.RESOLUTION -> if (snap.containsKey("size")) out[f] = listOf(snap["size_override"]?.takeIf { it.matches(Regex("^\\d{3,5}x\\d{3,5}$")) }?.let { "wm size $it" } ?: "wm size reset")
            Field.DENSITY -> if (snap.containsKey("density")) out[f] = listOf(snap["density_override"]?.toIntOrNull()?.takeIf { it in 72..1000 }?.let { "wm density $it" } ?: "wm density reset")
            Field.ORIENTATION -> { val r = int("rot"); val a = int("rot_auto")
                if (r != null && a != null) out[f] = listOf("settings put system user_rotation $r", "settings put system accelerometer_rotation $a") }
            Field.BRIGHTNESS -> { val b = int("bri"); val m = int("bri_auto")
                if (b != null && m != null) out[f] = listOf("settings put system screen_brightness $b", "settings put system screen_brightness_mode $m") }
            Field.REFRESH_RATE -> Unit // DisplayRateController captures and verifies the paired settings.
        }
        return out
    }

    /** [p] with every field outside [keep] cleared. */
    fun only(p: SpecialParams, keep: Set<Field>) = SpecialParams(
        wifi = p.wifi.takeIf { Field.WIFI in keep }, batterySaver = p.batterySaver.takeIf { Field.SAVER in keep },
        locationMode = p.locationMode.takeIf { Field.LOCATION in keep }, resolution = p.resolution.takeIf { Field.RESOLUTION in keep },
        density = p.density.takeIf { Field.DENSITY in keep }, orientation = p.orientation.takeIf { Field.ORIENTATION in keep },
        brightnessPercent = p.brightnessPercent.takeIf { Field.BRIGHTNESS in keep },
        refreshRateHz = p.refreshRateHz.takeIf { Field.REFRESH_RATE in keep },
        forceRefreshRate = p.forceRefreshRate.takeIf { Field.REFRESH_RATE in keep } ?: true,
    )

    suspend fun apply(priv: Privileged, p: SpecialParams, sdk: Int = Build.VERSION.SDK_INT): Boolean {
        val cmds = commands(p, sdk)
        if (cmds.isEmpty()) return true
        return priv.run(cmds.joinToString("; "), timeoutMs = 15_000).ok
    }
}

/**
 * Applies per-app profiles and restores what was there before. The baseline holds the original
 * value of every kernel setting and every Android setting group any active profile has changed,
 * captured right before its first change, so:
 * - switching A -> B first restores what A changed and B does not, then records originals only
 *   for what B changes for the first time (originals already held are kept);
 * - leaving profiled apps restores exactly the baseline; settings no profile touched are never
 *   written (auto rotation and adaptive brightness are not turned off by a kernel-only profile);
 * - a baseline entry is dropped only after its restore succeeded, so failures are retried.
 */
internal class ProfileApplier(
    private val tunables: TunableRepository,
    private val priv: Privileged,
    private val discover: suspend () -> List<TunableSpec>,
    private val sdk: Int = Build.VERSION.SDK_INT,
    private val resolve: (suspend (Set<String>) -> List<TunableSpec>)? = null,
    private val refreshRate: DisplayRateController.ProfileOverride? = null,
) {
    private var specs: Map<String, TunableSpec>? = null
    private var specsAt = 0L
    private val baseKernel = LinkedHashMap<String, Pair<TunableSpec, String>>()
    private val baseSpecial = LinkedHashMap<SpecialSettings.Field, List<String>>()
    var active: String? = null
        private set

    /** Tunable ids and Android setting groups waiting to be restored. */
    val pending: Pair<Set<String>, Set<SpecialSettings.Field>>
        get() = baseKernel.keys.toSet() to
            if (refreshRate?.needsRestore == true) baseSpecial.keys + SpecialSettings.Field.REFRESH_RATE
            else baseSpecial.keys.toSet()

    private suspend fun specs(): Map<String, TunableSpec> {
        val now = System.currentTimeMillis()
        if (specs == null || now - specsAt > 5 * 60_000) { specs = discover().associateBy { it.id }; specsAt = now }
        return specs!!
    }

    val needsRestore get() = baseKernel.isNotEmpty() || baseSpecial.isNotEmpty() || refreshRate?.needsRestore == true

    suspend fun apply(p: AppProfile): Boolean {
        val all = when {
            p.kernel.isEmpty() -> emptyMap()
            resolve != null -> resolve.invoke(p.kernel.keys).associateBy { it.id }
            else -> specs()
        }
        val selected = p.kernel.keys.mapNotNull(all::get).filter {
            it.allowBoot && !it.readOnly && !it.deferred && NodePolicy.allowsBoot(it.path)
        }
        val applied = withThermalOverride(XiaomiThermalProfiles.tunableId in p.kernel) { applyKernel(p, selected) }
        val wanted = SpecialSettings.fields(p.special) - SpecialSettings.Field.REFRESH_RATE
        restoreSpecial(baseSpecial.keys - wanted)
        val current = if (wanted.isEmpty()) emptyMap()
            else SpecialSettings.restoreCommands(SpecialSettings.snapshot(priv), wanted, sdk)
        var specialApplied = true
        for (field in wanted) {
            val before = current[field]
            if (before != null) baseSpecial.putIfAbsent(field, before)
            val commands = SpecialSettings.commands(SpecialSettings.only(p.special, setOf(field)), sdk)
            if (field !in baseSpecial || commands.isEmpty() ||
                commands.sorted() != before?.sorted() && !runSettings(commands)) {
                specialApplied = false
                restoreSpecial(setOf(field))
            }
        }
        val rateApplied = refreshRate?.apply(p.special.refreshRateHz, p.special.forceRefreshRate)
            ?: (p.special.refreshRateHz == null)
        active = p.name
        return applied && specialApplied && rateApplied && baseSpecial.keys.all { it in wanted }
    }

    private suspend fun <T> withThermalOverride(entering: Boolean, block: suspend () -> T): T =
        if (entering || XiaomiThermalProfiles.tunableId in baseKernel) tunables.thermalTransition(baseKernel, block)
        else block()

    private suspend fun applyKernel(p: AppProfile, selected: List<TunableSpec>): Boolean {
        val entries = tunables.load(selected).mapNotNull { t ->
            val id = t.spec.id
            val baseline = t.value ?: return@mapNotNull null
            val saved = p.kernel.getValue(id)
            val target = if (p.imported) saved else t.spec.migrateSaved(saved)
            val validation = if (p.imported) tunables.validatePortable(t, target) else tunables.validate(t, target)
            if (t.availability != Availability.WRITABLE || validation != Validation.Ok ||
                Block.isSchedulerId(id) && t.choices.size < 2) return@mapNotNull null
            baseKernel.putIfAbsent(id, XiaomiThermalProfiles.restoreSpec(t.spec) to baseline)
            t.spec to target
        }
        val leaving = baseKernel.keys - entries.map { it.first.id }.toSet()
        val failed = mutableSetOf<String>()
        // Order new limits and restored limits together when a profile overrides only one side.
        val portableIds = if (p.imported) entries.mapTo(HashSet()) { it.first.id } else emptySet()
        tunables.applyAll(entries + leaving.map(baseKernel::getValue), perApp = true, portableIds = portableIds) { spec, outcome ->
            if (spec.id in leaving && outcome is WriteOutcome.Applied) baseKernel.remove(spec.id)
            if (outcome !is WriteOutcome.Applied) failed += spec.id
        }
        // A failed overlapping override must not leave the outgoing profile's value in place.
        restoreKernel(failed - leaving)
        return failed.isEmpty() && entries.size == p.kernel.size
    }

    suspend fun restore() {
        withThermalOverride(entering = false) { restoreKernel(baseKernel.keys.toSet()) }
        restoreSpecial(baseSpecial.keys.toSet())
        refreshRate?.apply(null)
        active = null
    }

    private suspend fun restoreKernel(ids: Set<String>) {
        if (ids.isEmpty()) return
        tunables.applyAll(ids.mapNotNull(baseKernel::get), perApp = true) { s, out ->
            if (out is WriteOutcome.Applied) baseKernel.remove(s.id)
        }
    }

    private suspend fun runSettings(commands: List<String>) =
        priv.run(commands.joinToString(" && "), timeoutMs = 15_000).ok

    private suspend fun restoreSpecial(fields: Set<SpecialSettings.Field>) {
        for (f in SpecialSettings.Field.entries.filter { it in fields }) {
            val cmds = baseSpecial[f] ?: continue
            if (runSettings(cmds)) baseSpecial.remove(f)
        }
    }
}

/**
 * Detects the foreground app from window-state events and applies its assigned profile.
 * Only the package name of the foreground window is used; nothing is stored or logged.
 */
@OptIn(FlowPreview::class)
class PerAppService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val applier by lazy {
        ProfileApplier(graph.tunables, graph.priv, { graph.discoverAll() },
            resolve = ::resolveControls, refreshRate = graph.displayRates.ProfileOverride())
    }
    private var legacy: Map<String, TunableSpec>? = null
    private val foreground = MutableStateFlow<String?>(null)
    private var observer: Job? = null
    private var activeProfile: AppProfile? = null
    /** Packages whose windows never switch profiles: system UI, this app and keyboards (cached, refreshed on IME changes). */
    @Volatile private var ignored: Set<String> = emptySet()
    private val imeObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { ignored = loadIgnored() }
    }

    override fun onServiceConnected() {
        initGraph(this)
        ignored = loadIgnored()
        contentResolver.registerContentObserver(AndroidSettings.Secure.getUriFor(AndroidSettings.Secure.ENABLED_INPUT_METHODS), false, imeObserver)
        observer = scope.launch {
            combine(foreground.debounce(400), graph.settings.flow(Settings.perAppService), graph.profiles.state) { pkg, enabled, config ->
                config.assignments[pkg]?.takeIf { enabled }?.let { name ->
                    config.profiles.firstOrNull { it.name == name && !it.reviewRequired }
                }
            }.collect { profile ->
                // Finish each transition before reacting to the newest foreground app.
                withContext(NonCancellable) { switchTo(profile) }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in ignored) foreground.value = pkg
    }

    private fun loadIgnored(): Set<String> {
        val imes = runCatching { getSystemService(InputMethodManager::class.java).enabledInputMethodList.map { it.packageName } }.getOrDefault(emptyList())
        return setOf("com.android.systemui", "android") + imes
    }

    private suspend fun resolveControls(ids: Set<String>): List<TunableSpec> {
        val groups = ids.map { ProfileControls.forId(it) ?: ProfileControls.BUS }.distinct()
        val specs = groups.flatMap { it.specs(graph) }
        val missing = ids - specs.mapTo(HashSet()) { it.id }
        val oldIds = missing.filter { ProfileControls.forId(it) !in listOf(ProfileControls.THERMAL, ProfileControls.IO) }
        if (oldIds.isEmpty()) return specs
        val fallback = legacy ?: graph.discoverAll().associateBy { it.id }.also { legacy = it }
        return specs + oldIds.mapNotNull(fallback::get)
    }

    private suspend fun switchTo(profile: AppProfile?) {
        if (profile != null && profile != activeProfile) {
            val applied = graph.priv.ensure() && applier.apply(profile)
            activeProfile = profile
            if (graph.settings.get(Settings.perAppToasts))
                toast(getString(if (applied) R.string.profile_applied else R.string.profile_partially_applied, profile.name))
        } else if (profile == null && (activeProfile != null || applier.needsRestore)) {
            applier.restore()
            activeProfile = null
            if (graph.settings.get(Settings.perAppToasts))
                toast(getString(if (applier.needsRestore) R.string.profile_restore_pending else R.string.profile_restored))
        }
    }

    private suspend fun toast(msg: String) = withContext(Dispatchers.Main) { Toast.makeText(this@PerAppService, msg, Toast.LENGTH_SHORT).show() }

    companion object {
        fun isAllowed(context: Context): Boolean {
            val resolver = context.contentResolver
            if (AndroidSettings.Secure.getInt(resolver, AndroidSettings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false
            val expected = ComponentName(context, PerAppService::class.java)
            return AndroidSettings.Secure.getString(resolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?.split(':')?.any { ComponentName.unflattenFromString(it) == expected } == true
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        runCatching { contentResolver.unregisterContentObserver(imeObserver) }
        observer?.cancel()
        scope.launch {
            observer?.join()
            applier.restore()
        }.invokeOnCompletion { scope.cancel() }
        super.onDestroy()
    }
}
