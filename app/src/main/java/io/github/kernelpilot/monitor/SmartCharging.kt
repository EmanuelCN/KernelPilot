package io.github.kernelpilot.monitor

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.kernelpilot.R
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

@Serializable
internal data class ChargeOptions(
    val limit: Boolean = false,
    val stop: Int = 80,
    val resume: Int = 75,
    val thermal: Boolean = false,
    val cutoff: Int = 40,
    val screen: Boolean = false,
    val manual: Boolean = false,
    val fullOnce: Boolean = false,
    val onBoot: Boolean = false,
) {
    val enabled get() = limit || thermal || screen || manual

    fun valid(control: ChargingControl) = stop in 50..100 && resume in 5 until stop && cutoff in 30..45 &&
        (!control.levels || !thermal) && (control.manual || (!manual && !screen))

    fun disabled() = copy(limit = false, thermal = false, screen = false, manual = false, fullOnce = false, onBoot = false)
}

@Serializable
internal data class ChargeClaim(val original: List<Int>, val requested: List<Int>, val verified: Boolean = false)

internal enum class ChargeStatus(val label: Int) {
    OFF(R.string.charge_off), PENDING(R.string.charge_pending), WAITING(R.string.charge_waiting),
    WATCHING(R.string.charge_watching), LIMIT(R.string.charge_paused_limit), HOT(R.string.charge_paused_heat),
    MANUAL(R.string.charge_paused_manual), SCREEN(R.string.charge_paused_screen), LEVELS(R.string.charge_levels_active),
    FULL_ONCE(R.string.charge_full_active), NO_TEMPERATURE(R.string.charge_no_temperature),
    NO_ACCESS(R.string.charge_no_access), CONFLICT(R.string.charge_conflict), FAILED(R.string.charge_failed),
    RESTORE(R.string.charge_restore_failed), DISCONNECT(R.string.charge_disconnect),
}

@Serializable
internal data class ChargeState(
    val options: ChargeOptions = ChargeOptions(),
    val path: String = "",
    val boot: String = "",
    val claim: ChargeClaim? = null,
    val limited: Boolean = false,
    val hot: Boolean = false,
    val status: ChargeStatus = ChargeStatus.OFF,
) {
    val needsService get() = options.enabled || claim != null
    val control get() = ChargingControl.find(path)
    val statusLabel get() = when {
        status == ChargeStatus.MANUAL && control?.bypass == true -> R.string.charge_bypass_active
        status == ChargeStatus.SCREEN && control?.bypass == true -> R.string.charge_bypass_screen
        else -> status.label
    }

    fun edit(support: ChargingSupport, change: (ChargeOptions) -> ChargeOptions): ChargeState {
        val node = support.control ?: return this
        if (needsService && (path != node.path || boot != support.boot)) return this
        val requested = change(options)
        val updated = if (requested.limit || requested.thermal || requested.screen) requested
            else requested.copy(fullOnce = false, onBoot = false)
        if (!updated.valid(node) || updated == options) return this
        return copy(path = node.path, boot = support.boot, options = updated,
            limited = limited && updated.limit && !updated.fullOnce && updated.stop <= options.stop,
            hot = hot && updated.thermal,
            status = if (updated.enabled || claim != null) ChargeStatus.PENDING else ChargeStatus.OFF)
    }

    fun disable(reason: ChargeStatus = ChargeStatus.OFF) = copy(
        options = options.disabled(), limited = false, hot = false, status = reason,
    )

    fun forBoot(id: String): ChargeState {
        if (boot == id) return this
        val next = if (options.onBoot) options.copy(manual = false, fullOnce = false) else options.disabled()
        return ChargeState(next, path, id)
    }
}

// This device's controller and recovery journal must never travel in a settings backup.
// A single multiprocess DataStore transaction covers the policy and the exact hardware claim.
internal val chargePreference = Pref(stringPreferencesKey("local_charging_control"), "")

internal fun decodeCharging(raw: String?): ChargeState =
    if (raw.isNullOrEmpty()) ChargeState() else AppJson.decodeFromString(ChargeState.serializer(), raw)

internal fun Preferences.charging() = decodeCharging(this[chargePreference.key])

internal suspend fun Settings.updateCharging(change: (ChargeState) -> ChargeState) {
    update(chargePreference) { raw ->
        val old = decodeCharging(raw)
        val next = change(old)
        if (next == old) raw else AppJson.encodeToString(ChargeState.serializer(), next)
    }
}

internal data class ChargeSample(
    val plugged: Boolean,
    val level: Float,
    val temperature: Float?,
    val screenOn: Boolean,
    val elapsed: Long,
)

internal data class ChargeDecision(val state: ChargeState, val target: List<Int>? = null)

internal class ChargePolicy {
    private var coolSince: Long? = null

    fun decide(state: ChargeState, node: ChargingControl, sample: ChargeSample): ChargeDecision {
        val options = state.options
        if (!sample.plugged || !options.enabled) {
            coolSince = null
            val next = options.copy(manual = false, fullOnce = false)
            // Unplugging releases the hardware but cannot confirm the battery has cooled.
            return ChargeDecision(state.copy(options = next, limited = state.limited && next.limit && sample.level > next.resume,
                hot = state.hot && next.thermal,
                status = if (next.enabled) ChargeStatus.WAITING else ChargeStatus.OFF))
        }

        // Latches are independent. Neither releasing bypass nor cooling down clears a level hold.
        val limited = options.limit && !options.fullOnce && !node.levels &&
            (sample.level >= options.stop || state.limited && sample.level > options.resume)
        val temperature = sample.temperature?.takeIf { it.isFinite() }
        val cooling = options.thermal && state.hot && temperature != null && temperature <= options.cutoff - 2
        if (!cooling) coolSince = null else if (coolSince == null) coolSince = sample.elapsed
        val hot = options.thermal && when {
            temperature != null && temperature >= options.cutoff -> true
            cooling -> sample.elapsed - checkNotNull(coolSince) < 10_000L
            else -> state.hot
        }
        val status = when {
            hot -> ChargeStatus.HOT
            options.fullOnce -> ChargeStatus.FULL_ONCE
            limited -> ChargeStatus.LIMIT
            options.manual -> ChargeStatus.MANUAL
            options.screen && sample.screenOn -> ChargeStatus.SCREEN
            node.levels && options.limit -> ChargeStatus.LEVELS
            options.thermal && temperature == null -> ChargeStatus.NO_TEMPERATURE
            else -> ChargeStatus.WATCHING
        }
        val target = when (status) {
            ChargeStatus.HOT, ChargeStatus.LIMIT, ChargeStatus.MANUAL, ChargeStatus.SCREEN -> listOf(node.pause)
            ChargeStatus.LEVELS -> listOf(options.resume, options.stop)
            else -> null
        }
        return ChargeDecision(state.copy(limited = limited, hot = hot, status = status), target)
    }
}

/**
 * The monitor is the sole writer. Persist intent before touching sysfs, then verify every change.
 * A concurrent UI edit wins the compare-and-set and the next observation reconciles its claim.
 */
internal class ChargeController(
    private val hardware: ChargingHardware,
    private val save: suspend (ChargeState, ChargeState) -> Boolean,
) {
    private val policy = ChargePolicy()
    private var checkedAt: Long? = null
    private var retryAt: TimeSource.Monotonic.ValueTimeMark? = null
    private var disconnectedAt: Long? = null

    suspend fun reconcile(saved: ChargeState, reading: ChargeSample?, bootEnabled: Boolean = true) {
        if (!saved.needsService) return
        val now = reading?.elapsed ?: 0L
        if (saved.status == ChargeStatus.RESTORE && retryAt?.hasNotPassedNow() == true) return
        if (saved.status == ChargeStatus.RESTORE || saved.status == ChargeStatus.PENDING) checkedAt = null
        retryAt = null
        val id = hardware.bootId()
        if (id == null) {
            val error = if (saved.claim != null) ChargeStatus.RESTORE else ChargeStatus.NO_ACCESS
            if (saved.status != error) save(saved, saved.copy(status = error))
            return
        }
        val state = saved.forBoot(id)
        if (saved.boot != id && state.options.onBoot && (!bootEnabled || !hardware.bootAllowed())) {
            save(saved, state.disable())
            return
        }
        if (!state.needsService) {
            save(saved, state)
            return
        }
        val node = state.control
        if (node == null || !state.options.valid(node)) {
            save(saved, state.disable(ChargeStatus.FAILED))
            return
        }
        val claim = state.claim
        var disconnected = false
        val decision = when {
            !state.options.enabled -> ChargeDecision(state.disable())
            reading == null -> return
            else -> {
                // Android can still report offline on the settings emission just after we
                // release input_suspend for a one-time full charge.
                val checkPresence = !node.levels && (claim != null || state.options.fullOnce)
                val connected = reading.plugged || checkPresence && hardware.present() == true
                disconnected = !connected && claim != null && !node.levels
                if (disconnected) {
                    // Some drivers clear even the physical presence signal while paused.
                    // Release on disconnect, but stop a repeated suspend/reconnect cycle.
                    val repeated = disconnectedAt?.let { now - it in 0..15_000L } == true
                    if (repeated) ChargeDecision(state.disable(ChargeStatus.DISCONNECT))
                    else policy.decide(state, node, reading)
                } else policy.decide(state, node, reading.copy(plugged = connected))
            }
        }
        val next = decision.state
        val target = decision.target
        if (claim == null && target == null) {
            if (next != saved) save(saved, next)
            return
        }

        // Recheck immediately on adoption and on release, periodically while a hold is steady.
        if (claim?.verified == true && claim.requested == target && checkedAt?.let { now - it in 0..59_999 } == true) {
            if (next != saved) save(saved, next)
            return
        }
        val current = hardware.read(node)
        if (current == null) {
            val error = state.copy(status = if (claim == null) ChargeStatus.NO_ACCESS else ChargeStatus.RESTORE)
            if (saved != error) save(saved, error)
            return
        }
        checkedAt = now
        if (claim != null) {
            if (current == claim.requested && current == target) {
                val verified = next.copy(claim = claim.copy(verified = true))
                if (verified != saved) save(saved, verified)
                return
            }
            // An unconfirmed write can leave just the first Pixel threshold changed.
            val partial = !claim.verified && node.valid(claim.original) && node.valid(claim.requested) &&
                current.indices.all { current[it] == claim.original[it] || current[it] == claim.requested[it] }
            if (current != claim.requested && !partial && (current != claim.original || target != null)) {
                save(saved, next.copy(claim = null).disable(ChargeStatus.CONFLICT))
                return
            }
            var before = saved
            if (current != claim.original) {
                // A restart between two restore writes must also recognize a partially restored pair.
                before = next.copy(claim = claim.copy(verified = false), status = ChargeStatus.PENDING)
                if (!save(saved, before)) return
                if (!hardware.change(node, current, claim.original)) {
                    // Restoration also runs without a battery sample or sample timestamp.
                    retryAt = TimeSource.Monotonic.markNow() + 1.minutes
                    save(before, before.disable(ChargeStatus.RESTORE))
                    return
                }
            }
            // A changed threshold pair is installed on the next settings emission.
            val released = next.copy(claim = null, status = if (target == null) next.status else ChargeStatus.PENDING)
            // Count completed releases, not retries of a single unreadable disconnect.
            if (save(before, released) && disconnected) disconnectedAt = now
            return
        }

        if (target == null) return
        // Never take ownership of an OEM hold, including a lower Battery Defender limit.
        if (current == target || node.levels && current[1] < 100) {
            save(saved, next.disable(ChargeStatus.CONFLICT))
            return
        }
        val pending = next.copy(claim = ChargeClaim(current, target), status = ChargeStatus.PENDING)
        if (!save(saved, pending)) return
        if (hardware.change(node, current, target)) {
            save(pending, next.copy(claim = ChargeClaim(current, target, verified = true)))
        } else {
            // A failed readback is ambiguous. Retain the journal until restoration is confirmed.
            val actual = hardware.read(node)
            val restored = actual == current || actual != null &&
                actual.indices.all { actual[it] == current[it] || actual[it] == target[it] } &&
                hardware.change(node, actual, current)
            save(pending, if (restored) next.disable(ChargeStatus.FAILED)
                else pending.disable(ChargeStatus.RESTORE))
        }
    }
}
