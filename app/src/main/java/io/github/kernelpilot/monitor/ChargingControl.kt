package io.github.kernelpilot.monitor

import io.github.kernelpilot.boot.skipBoot
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val SUPPLY = "/sys/class/power_supply"
private const val BATTERY = "$SUPPLY/battery"
private const val QCOM = "/sys/class/qcom-battery"
private val presencePaths = listOf("usb", "dc", "wireless", "ac").map { "$SUPPLY/$it/present" }

internal enum class ChargingKind { BYPASS, PAUSE, SLATE, INPUT, LEVELS }

/** Only a known control may be reopened from saved state. A pause does not imply pass-through power. */
internal data class ChargingControl(
    val path: String,
    val kind: ChargingKind = ChargingKind.PAUSE,
    val pause: Int = 1,
) {
    val levels get() = kind == ChargingKind.LEVELS
    // Sony holds battery current at zero while keeping the charger input available.
    val bypass get() = kind == ChargingKind.BYPASS || path == SONY
    val manual get() = bypass || kind == ChargingKind.SLATE
    val paths = if (levels) listOf("$path/charge_start_level", "$path/charge_stop_level") else listOf(path)

    fun valid(values: List<Int>): Boolean = if (levels) {
        values.size == 2 && values[0] in 0 until values[1] && values[1] <= 100
    } else values.size == 1 && values[0] in 0..1

    companion object {
        const val SONY = "/sys/class/battchg_ext/lrc_charge_disable"

        // Prefer a dedicated bypass or charge-current vote over cutting off charger input.
        val known = listOf(
            ChargingControl("$QCOM/bypass_charging_enable", ChargingKind.BYPASS),
            ChargingControl("$BATTERY/bypass_charging_enable", ChargingKind.BYPASS),
            ChargingControl(SONY),
            ChargingControl("/sys/devices/platform/google,charger", ChargingKind.LEVELS),
            ChargingControl("/sys/devices/platform/soc/soc:google,charger", ChargingKind.LEVELS),
            ChargingControl(BATTERY, ChargingKind.LEVELS),
            ChargingControl("$BATTERY/op_disable_charge"),
            ChargingControl("$BATTERY/charge_disable"),
            ChargingControl("$SUPPLY/charger/charge_disable"),
            ChargingControl("$QCOM/charge_disable"),
            ChargingControl("/sys/class/oplus_chg/battery/mmi_charging_enable", pause = 0),
            ChargingControl("$BATTERY/mmi_charging_enable", pause = 0),
            ChargingControl("$BATTERY/batt_slate_mode", ChargingKind.SLATE),
            ChargingControl("$BATTERY/charging_enabled", pause = 0),
            ChargingControl("$BATTERY/charging_enable", pause = 0),
            ChargingControl("/sys/devices/platform/lge-unified-nodes/charging_enable", ChargingKind.INPUT, pause = 0),
            ChargingControl("$BATTERY/input_suspend", ChargingKind.INPUT),
            ChargingControl("$QCOM/input_suspend", ChargingKind.INPUT),
            ChargingControl("$SUPPLY/usb/input_suspend", ChargingKind.INPUT),
        )

        fun find(path: String) = known.firstOrNull { it.path == path }
    }
}

internal enum class ChargingAccess { AVAILABLE, NO_ROOT, NO_BOOT_ID, READ_ONLY, UNAVAILABLE }
internal data class ChargingSupport(
    val access: ChargingAccess,
    val control: ChargingControl? = null,
    val boot: String = "",
)

/** Reuse the menu layout across visits. The monitor always reads live values before writing. */
internal class ChargingDiscovery(private val detect: suspend (String?) -> ChargingSupport) {
    private val lock = Mutex()
    @Volatile private var last: ChargingSupport? = null

    fun cached(preferred: String?) = last?.takeIf { preferred == null || it.control?.path == preferred }

    suspend fun refresh(preferred: String?, prefetch: Boolean = false): ChargingSupport = lock.withLock {
        if (prefetch) cached(preferred)?.let { return it }
        detect(preferred).also { result -> last = result.takeIf { it.control != null } }
    }

    suspend fun invalidate() = lock.withLock { last = null }
}

internal class ChargingHardware(private val io: KernelIo) {
    private var boot: String? = null

    suspend fun bootAllowed() = !skipBoot(io.priv)

    suspend fun bootId(): String? {
        if (!io.priv.ensure()) return null
        return boot ?: io.fresh { io.read("/proc/sys/kernel/random/boot_id") }
            ?.takeIf { it.matches(Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) }
            ?.also { boot = it }
    }

    suspend fun detect(preferred: String? = null): ChargingSupport {
        if (!io.priv.ensure()) return ChargingSupport(ChargingAccess.NO_ROOT)
        val id = bootId() ?: return ChargingSupport(ChargingAccess.NO_BOOT_ID)
        val candidates = ChargingControl.known.filter { preferred == null || it.path == preferred }
        val values = io.fresh { io.readMany(candidates.flatMap { it.paths }, bounded = true) }
        var access = ChargingAccess.UNAVAILABLE
        for (control in candidates) {
            if (!control.valid(control.paths.mapNotNull { values[it]?.toIntOrNull() })) continue
            if (control.paths.all { io.writableFile(it) }) return ChargingSupport(ChargingAccess.AVAILABLE, control, id)
            access = ChargingAccess.READ_ONLY
        }
        return ChargingSupport(access, boot = id)
    }

    suspend fun present(): Boolean? {
        // input_suspend can clear ONLINE and Android's plugged flag while the cable is still present.
        val values = io.fresh { io.readMany(presencePaths, bounded = true) }.values
        return when {
            "1" in values -> true
            "0" in values -> false
            else -> null
        }
    }

    suspend fun read(control: ChargingControl): List<Int>? {
        val raw = io.fresh { io.readMany(control.paths, bounded = true) }
        return control.paths.mapNotNull { raw[it]?.toIntOrNull() }.takeIf(control::valid)
    }

    suspend fun change(control: ChargingControl, from: List<Int>, to: List<Int>): Boolean {
        if (!control.valid(from) || !control.valid(to)) return false
        // Pixel checks start < stop on each write and may reject unchanged values.
        val order = if (control.levels && to[0] >= from[1]) listOf(1, 0) else control.paths.indices
        val expected = from.toMutableList()
        for (index in order) {
            if (from[index] == to[index]) continue
            val path = control.paths[index]
            if (!io.writableFile(path) || read(control) != expected) return false
            val result = io.writeVerified(path, to[index].toString()) {
                // Compare numeric values just as discovery does, including padded percentages.
                io.readMany(listOf(path), bounded = true)[path]?.toIntOrNull()?.toString()
            }
            if (result !is WriteOutcome.Applied) return false
            expected[index] = to[index]
        }
        return read(control) == to
    }
}
