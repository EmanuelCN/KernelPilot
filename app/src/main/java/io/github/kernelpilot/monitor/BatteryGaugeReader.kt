package io.github.kernelpilot.monitor

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.core.shell.q
import java.io.Closeable
import java.io.File
import kotlin.math.abs

internal object NativeBattery {
    val loaded = try {
        System.loadLibrary("kernelpilot_battery")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    external fun openNode(path: String): Int
    external fun readNode(fd: Int): Long
    external fun closeNode(fd: Int)
    external fun advance(state: DoubleArray, charge: Long, full: Long, level: Float, onShare: Double,
        elapsedMs: Long, currentUa: Int, awakeMs: Long, lateShare: Double = -1.0): Int
}

private const val MISSING = -1L
private const val RETRY = -2L

/** Only these nodes describe remaining charge, in the same units as Android. */
internal enum class ChargePath(val node: String) {
    BATTERY("battery/charge_counter"), BMS("bms/charge_counter"),
    BATTERY_NOW("battery/charge_now"), BMS_NOW("bms/charge_now");

    val path = "/sys/class/power_supply/$node"
    val full = path.substringBeforeLast('/') + "/charge_full"
}

internal interface ChargeIo : Closeable {
    val rooted: Boolean
    fun android(): Long?
    suspend fun read(path: String, root: Boolean, keep: Boolean): Long
}

/** Access to the selected node is serialized by the sensor coroutine. */
internal class DeviceChargeIo(private val priv: Privileged, private val androidCharge: () -> Long?) : ChargeIo {
    override val rooted get() = priv.isRoot
    private var descriptor = -1
    private var descriptorPath: String? = null
    private var shellPath: String? = null
    private var shellCommand = ""

    override fun android() = androidCharge()

    override suspend fun read(path: String, root: Boolean, keep: Boolean): Long {
        if (keep && (root || path != descriptorPath)) close()
        if (root) {
            if (!priv.isRoot) return RETRY
            // A slow gauge must not exhaust the temperature monitor’s shell restart budget.
            if (shellPath != path) {
                val file = q(path)
                shellCommand = "kp_charge=; if [ ! -r $file ]; then echo -1; " +
                    "elif read -r kp_charge < $file || [ -n \"\$kp_charge\" ]; " +
                    "then echo \"\$kp_charge\"; else echo -2; fi"
                shellPath = path
            }
            val result = onLane(Lane.BATTERY) { priv.run(shellCommand, timeoutMs = 1_000) }
            return if (result.ok) result.out.singleOrNull()?.trim()?.toLongOrNull() ?: RETRY else RETRY
        }
        if (!NativeBattery.loaded) return MISSING
        val fd = if (keep && descriptor >= 0) descriptor else NativeBattery.openNode(path)
        if (fd < 0) return when (-fd) {
            1, 2, 13, 20 -> MISSING // EPERM, ENOENT, EACCES, ENOTDIR for this access tier
            else -> RETRY
        }
        val value = NativeBattery.readNode(fd)
        if (keep && value > 0) {
            descriptor = fd
            descriptorPath = path
        } else if (fd == descriptor) close()
        else NativeBattery.closeNode(fd)
        return if (value >= 0) value else RETRY
    }

    override fun close() {
        if (descriptor >= 0) NativeBattery.closeNode(descriptor)
        descriptor = -1
        descriptorPath = null
    }
}

// An absolute tolerance alone accepts a cell capacity paired with a pack
// counter near empty. Allow rounding and reserve offsets at low levels,
// keeping the bound strictly below a factor-of-two mismatch either way.
internal fun matchesCapacity(charge: Long, full: Long, level: Float): Boolean =
    level > 0 && full in 100_000..50_000_000 &&
        abs(100.0 * charge / full - level) <= minOf(6.0, maxOf(level * .25, minOf(1.5, level * .45)))

internal data class ChargeReading(
    val uah: Long?, val fullUah: Long?, val source: String, val calibratedUa: Int = 0,
)

/**
 * Remember capabilities, never live measurements. A negative discovery is valid
 * for the matching kernel and access tier. Busy reads get a bounded retry instead.
 */
internal class BatteryGaugeReader(
    private val io: ChargeIo,
    private val load: (Boolean) -> String?,
    private val save: (Boolean, String) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : Closeable {
    private var tier: Boolean? = null
    private var selected: ChargePath? = null
    private var useRoot = false
    private var full: Long? = null
    private var retryAt = Long.MAX_VALUE
    private var lowLevelProbe = false
    private var failures = 0
    private var lastCharge = 0L
    private var unchangedSince = 0f
    private var androidFailures = 0
    private var androidRetry = 0L
    private var cached: String? = null
    private var source = ANDROID

    private fun android(now: Long): ChargeReading {
        val value = if (now < androidRetry) null else io.android()?.takeIf { it in 1..50_000_000 }
        if (value != null) androidFailures = 0
        else if (now >= androidRetry && ++androidFailures >= 3) androidRetry = now + RETRY_MS
        return ChargeReading(value, null, ANDROID)
    }

    private fun remember() {
        val route = source
        if (cached != route) {
            cached = route
            save(tier == true, route)
        }
    }

    private fun reset() {
        io.close()
        selected = null
        source = ANDROID
        full = null
        useRoot = false
        failures = 0
    }

    private suspend fun select(path: ChargePath, root: Boolean, level: Float): ChargeReading? {
        val charge = io.read(path.path, root, true)
        if (charge == MISSING) return null
        if (charge <= 0) {
            retryAt = clock() + RETRY_MS
            return null
        }
        val rawFull = io.read(path.full, root, false)
        if (rawFull == RETRY) retryAt = clock() + RETRY_MS
        val capacity = rawFull.takeIf { it in 100_000..50_000_000 }
        // Some vendors expose a switch or another unit under charge_now.
        val consistent = capacity != null && matchesCapacity(charge, capacity, level)
        val plausible = level > 0 && 100.0 * charge / level in 100_000.0..50_000_000.0
        if (charge > 50_000_000 || !consistent && (!plausible || path.node.endsWith("/charge_now"))) {
            io.close()
            return null
        }
        selected = path
        source = (if (root) "root/" else "app/") + path.name
        lastCharge = charge
        unchangedSince = level
        useRoot = root
        full = capacity?.takeIf { consistent }
        retryAt = if (rawFull == RETRY) clock() + RETRY_MS else Long.MAX_VALUE
        remember()
        return ChargeReading(charge, full, source)
    }

    suspend fun read(level: Float): ChargeReading {
        val now = clock()
        val root = io.rooted
        if (tier != root || now >= retryAt || lowLevelProbe && level >= 10f) {
            val changed = tier != root
            reset()
            tier = root
            retryAt = Long.MAX_VALUE
            cached = load(root)
            lowLevelProbe = false
            if (changed && cached == ANDROID) return android(now)
            // Near empty even working counters can be zero or disagree with
            // the displayed level. Recheck the route and full capacity at 10%.
            lowLevelProbe = level < 10f
            if (lowLevelProbe) retryAt = now + RETRY_MS
            if (level <= 0f) return android(now)
            val preferred = ChargePath.entries.firstOrNull { it.name == cached?.substringAfter('/') }
            val privileged = cached?.startsWith("root/") == true
            if (preferred != null && (!privileged || root)) {
                select(preferred, privileged, level)?.let { return it }
            }
            for (asRoot in listOf(false, true)) {
                if (asRoot && !root) break
                for (path in ChargePath.entries) {
                    if (path == preferred && privileged == asRoot) continue
                    select(path, asRoot, level)?.let { return it }
                }
            }
            if (retryAt == Long.MAX_VALUE) remember()
        }
        val path = selected ?: return android(now)
        val charge = io.read(path.path, useRoot, true)
        if (charge in 1..50_000_000) {
            // Some kernels keep returning a readable, constant counter. Require
            // two whole level changes before replacing it with a working HAL.
            if (charge != lastCharge) {
                lastCharge = charge
                unchangedSince = level
            } else if (abs(level - unchangedSince) >= 2f) {
                val fallback = android(now)
                unchangedSince = level
                if (fallback.uah != null && fallback.uah != charge) {
                    reset()
                    if (level < 10f) {
                        lowLevelProbe = true
                        retryAt = now + RETRY_MS
                    } else remember()
                    return fallback
                }
            }
            failures = 0
            return ChargeReading(charge, full, source)
        }
        if (charge == MISSING || ++failures >= 3) {
            reset()
            retryAt = if (charge == MISSING) now else now + RETRY_MS
        }
        return android(now)
    }

    override fun close() {
        reset()
        tier = null
    }

    companion object {
        const val ANDROID = "android"
        private const val RETRY_MS = 15 * 60_000L

        fun device(ctx: Context, priv: Privileged): BatteryGaugeReader {
            val prefs = ctx.getSharedPreferences("battery_gauge_routes", Context.MODE_PRIVATE)
            val kernel = runCatching { File("/proc/version").bufferedReader().use { it.readLine() } }.getOrNull()
            val identity = listOf("v2", Build.FINGERPRINT, System.getProperty("os.version"), kernel, NativeBattery.loaded).joinToString("|")
            fun key(root: Boolean) = if (root) "privileged" else "ordinary"
            return BatteryGaugeReader(DeviceChargeIo(priv) { BatteryReader.chargeCounterUah(ctx) },
                load = { root -> prefs.getString(key(root), null)?.takeIf { it.startsWith("$identity:") }
                    ?.removePrefix("$identity:") },
                save = { root, route -> prefs.edit { putString(key(root), "$identity:$route") } })
        }
    }
}
