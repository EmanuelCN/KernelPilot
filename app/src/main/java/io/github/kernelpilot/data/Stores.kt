package io.github.kernelpilot.data

import androidx.core.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

val AppJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

/**
 * A small crash-safe JSON document. AtomicFile keeps the previous copy until the new one is
 * fully written, so a reboot mid-write never leaves a half-written boot configuration.
 */
class JsonStore<T>(private val file: File, private val serializer: KSerializer<T>, private val default: T) {
    private val mutex = Mutex()
    private val diskMutex = Mutex()
    private val atomic = AtomicFile(file)
    private val _state = MutableStateFlow(load())
    val state: StateFlow<T> = _state.asStateFlow()
    val value: T get() = _state.value

    private fun load(): T = runCatching {
        if (!file.exists()) default else AppJson.decodeFromString(serializer, atomic.readFully().decodeToString())
    }.getOrDefault(default)

    /** Disk writes so far; lets tests check that in-memory updates stay in memory. */
    @Volatile var writes = 0; private set
    private var revision = 0L
    private var saved = 0L

    /**
     * Applies [transform]. With [persist] the result is written durably (AtomicFile syncs it);
     * without, it is kept in memory until [flush]. An unchanged value is never rewritten.
     */
    suspend fun update(persist: Boolean = true, transform: (T) -> T): T {
        val next = mutex.withLock {
            val updated = transform(_state.value)
            if (updated != _state.value) {
                _state.value = updated
                revision++
            }
            updated
        }
        if (persist) flush()
        return next
    }

    /** The serial disk writer snapshots state without holding up in-memory accounting. */
    suspend fun flush() = diskMutex.withLock {
        val snapshot = mutex.withLock { if (saved == revision) null else revision to _state.value }
            ?: return@withLock
        write(snapshot.second)
        mutex.withLock { saved = snapshot.first }
    }

    private suspend fun write(v: T) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val out = atomic.startWrite()
        try {
            out.write(AppJson.encodeToString(serializer, v).encodeToByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out); throw e
        }
        writes++
    }

    fun exportJson(): String = AppJson.encodeToString(serializer, _state.value)

    /** Replace a document from schema-validated JSON. */
    suspend fun importJson(json: String) {
        val decoded = AppJson.decodeFromString(serializer, json)
        restore { decoded }
    }

    /** Publish restored configuration only after the atomic disk write succeeds. */
    internal suspend fun restore(transform: (T) -> T) = withContext(NonCancellable) {
        diskMutex.withLock {
            mutex.withLock {
                val next = transform(_state.value)
                if (next != _state.value || saved != revision) {
                    write(next)
                    revision++
                    saved = revision
                    _state.value = next
                }
            }
        }
    }

}

/** Saved apply-on-boot values keyed by semantic tunable id. Values are data, never commands. */
@Serializable
data class BootConfig(
    val values: Map<String, String> = emptyMap(),
    // Exact imported values are subject to portable validation again when replayed.
    val imported: Map<String, String> = emptyMap(),
) {
    fun withValue(id: String, value: String?) = copy(
        values = if (value == null) values - id else values + (id to value),
        imported = imported - id,
    )
}

@Serializable
data class CustomTunable(
    val path: String,
    val label: String = path.substringAfterLast('/'),
    val savedValue: String? = null,
    val imported: Boolean = false,
    // Pin an explicitly armed alias to the node the user reviewed on this device.
    val bootPath: String? = null,
)

@Serializable
data class CustomTunables(val items: List<CustomTunable> = emptyList())

@Serializable
data class SavedProp(val value: String, val onBoot: Boolean)

@Serializable
data class PropConfig(
    val props: Map<String, SavedProp> = emptyMap(),
    val edits: Map<String, PropEdit> = emptyMap(),
    val editSession: String? = null,
    val pending: Map<String, SavedProp> = emptyMap(),
)

@Serializable
data class PropEdit(val value: String?, val original: String?)

/** Named governor setups: tunable id -> value (governor first, then its parameters). */
@Serializable
data class GovernorProfiles(
    val profiles: Map<String, Map<String, String>> = emptyMap(),
    val imported: Set<String> = emptySet(),
)

/** Android-level settings a per-app profile may change. Null means "leave as is". */
@Serializable
data class SpecialParams(
    val wifi: Boolean? = null,
    val batterySaver: Boolean? = null,
    /** Settings.Secure.LOCATION_MODE value: 0 off, 1 sensors only, 2 battery saving, 3 high accuracy. */
    val locationMode: Int? = null,
    /** "1080x2400" style override or "reset". */
    val resolution: String? = null,
    val density: Int? = null,
    /** 0..3 rotation (portrait, landscape, reverse portrait, reverse landscape). */
    val orientation: Int? = null,
    /** Brightness in percent of the panel range. */
    val brightnessPercent: Int? = null,
    /** Refresh rate limit to request while an assigned app is in the foreground. */
    val refreshRateHz: Float? = null,
    /** Raise the minimum to the selected rate as well. Older profiles used a fixed rate. */
    val forceRefreshRate: Boolean = true,
)

@Serializable
data class AppProfile(
    val name: String,
    val kernel: Map<String, String> = emptyMap(),
    val special: SpecialParams = SpecialParams(),
    val imported: Boolean = false,
    val reviewRequired: Boolean = false,
)

@Serializable
data class ProfilesConfig(
    val profiles: List<AppProfile> = emptyList(),
    /** package name -> profile name */
    val assignments: Map<String, String> = emptyMap(),
)

@Serializable
data class QuickTiles(
    val configured: Map<Int, ScriptTileConfig> = emptyMap(),
    // Read assignments written by releases which only had three manifest components.
    val scripts: List<String?> = emptyList(),
    val pending: Set<Int> = emptySet(),
    val bootScripts: Set<String> = emptySet(),
    val activeToggles: Set<Int> = emptySet(),
    val toggleBootSession: String? = null,
) {
    fun migrated(): QuickTiles {
        if (scripts.isEmpty() && pending.isEmpty()) return this
        val legacy = scripts.take(CAPACITY).mapIndexedNotNull { slot, script ->
            script?.let { slot to ScriptTileConfig(it, it.removeSuffix(".sh"), reviewRequired = slot in pending) }
        }
        return copy(configured = legacy.toMap() + configured, scripts = emptyList(), pending = emptySet())
    }

    fun activeIn(bootSession: String): Set<Int> =
        if (toggleBootSession == bootSession) activeToggles else emptySet()

    companion object {
        const val CAPACITY = 32
        val slots = 0 until CAPACITY
    }
}

@Serializable
data class ScriptTileConfig(
    val script: String,
    val name: String,
    val icon: ScriptTileIcon = ScriptTileIcon.TERMINAL,
    val reviewRequired: Boolean = false,
    // When set, script is the on action and offScript is the off action.
    val offScript: String? = null,
) {
    val filenames: List<String> get() = listOfNotNull(script, offScript)

    fun scriptFor(active: Boolean): String = if (active) offScript ?: script else script

    companion object {
        const val MAX_NAME_LENGTH = 64
        fun validName(name: String) = name.isNotBlank() && name.length <= MAX_NAME_LENGTH && name.none(Char::isISOControl)
    }
}

@Serializable
enum class ScriptTileIcon { TERMINAL, BOLT, CHIP, GAME, BATTERY, ROCKET }

@Serializable
data class KernelSource(
    val name: String,
    val version: String,
    val url: String,
    val sha256: String? = null,
    /** "ak3" for AnyKernel3 zips or "image" for raw images. */
    val type: String = "ak3",
    /** Target partition for "image" (boot, init_boot, vendor_boot, dtbo). */
    val partition: String? = null,
    val changelogUrl: String? = null,
    val date: String? = null,
)

@Serializable
data class KernelSourceConfig(
    val kernel: KernelSource? = null,
    val lastCheck: Long = 0,
    val updateAvailable: Boolean = false,
    // Null means the install still uses the legacy sidecar. Empty means no update URL.
    val configUrl: String? = null,
)

/** Baseline for one uninterrupted discharge and gauge deltas since the last level change. */
@Serializable
data class DischargeWindow(
    val startLevel: Float,
    val initialOn: Float,
    val initialOff: Float,
    val levelSince: Long,
    val lastChargeUah: Long?,
    val onUah: Long = 0,
    val offUah: Long = 0,
    val screenEdge: Long? = null,
    val lastOnShare: Float = 0f,
)

/** Battery monitor accumulation since the last reset. */
@Serializable
data class BatterySession(
    val startElapsed: Long = 0,
    val startWall: Long = 0,
    val screenOnMs: Long = 0,
    val screenOffMs: Long = 0,
    val screenOnDrain: Float = 0f,
    val screenOffDrain: Float = 0f,
    val deepSleepMs: Long = 0,
    /** State at the last checkpoint. */
    val lastElapsed: Long = 0,
    val lastUptime: Long = 0,
    val lastLevel: Float = -1f,
    val lastScreenOn: Boolean = true,
    val lastPowered: Boolean? = null,
    val bootCount: Int = -1,
    // Older sessions counted only drain time in the original duration fields.
    val screenOnDrainMs: Long = screenOnMs,
    val screenOffDrainMs: Long = screenOffMs,
    val lastDischarging: Boolean? = lastPowered?.not(),
    val discharge: DischargeWindow? = null,
) {
    // One release included plugged-in time in screenOffMs and deepSleepMs.
    // Exclude all potentially powered sleep when importing its old totals.
    val dischargeDeepSleepMs: Long
        get() = (deepSleepMs - (screenOffMs - screenOffDrainMs).coerceAtLeast(0L))
            .coerceIn(0L, screenOffDrainMs)
}
