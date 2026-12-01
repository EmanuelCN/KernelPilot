package io.github.kernelpilot.monitor

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.abs

/** Live battery reading from the sticky broadcast and BatteryManager (no root needed). */
data class BatteryNow(
    val level: Float, val status: Int, val plugged: Int, val tempC: Float?, val voltageMv: Int?,
    /** Positive while charging, negative while discharging, in µA. */
    val currentUa: Int?,
) {
    val currentMa get() = currentUa?.div(1000)
    val watts: Double? get() = voltageMv?.takeIf { it > 0 }?.let { mv ->
        currentUa?.let { ua -> mv * ua.toDouble() / 1_000_000_000 }
    }
    internal val notificationWatts: Double? get() = watts?.takeIf {
        when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> it >= 0
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> it <= 0
            BatteryManager.BATTERY_STATUS_FULL -> false
            else -> !powered && it <= 0
        }
    }?.let(::abs)
    val charging get() = status == BatteryManager.BATTERY_STATUS_CHARGING
    val full get() = status == BatteryManager.BATTERY_STATUS_FULL
    val powered get() = plugged > 0 || charging || full

    internal fun discharging(powered: Boolean = this.powered): Boolean? = when (status) {
        BatteryManager.BATTERY_STATUS_DISCHARGING -> true
        BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> false
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (!powered) true else currentUa?.let { it < 0 }
        else -> if (powered) null else true
    }
}

object BatteryReader {
    fun batteryIntent(ctx: Context): Intent? = ContextCompat.registerReceiver(ctx, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED)

    internal fun normalizedStatus(status: Int, plugged: Int): Int = when {
        // The two broadcast fields can disagree on vendor ROMs. An explicitly
        // disconnected device cannot charge, regardless of the current's polarity.
        plugged == 0 && (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) ->
            BatteryManager.BATTERY_STATUS_DISCHARGING
        else -> status
    }

    internal fun currentUa(raw: Int?, status: Int, plugged: Int): Int? {
        val current = raw?.takeUnless { it == Int.MIN_VALUE } ?: return null
        return when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING ->
                // Some gauges report charge current as negative. Use the magnitude once
                // both a power source and active charging have been reported.
                if (plugged > 0) abs(current) else current.takeIf { it >= 0 }
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> {
                // Some fuel gauges report a positive discharge current. While unplugged,
                // the battery status establishes direction and the gauge supplies magnitude.
                if (plugged == 0) -abs(current) else current.takeIf { it <= 0 }
            }
            else -> null
        }
    }

    internal fun voltageMv(raw: Int): Int? = when (raw) {
        in 2_000..20_000 -> raw
        in 2_000_000..20_000_000 -> raw / 1000 // Some vendor broadcasts pass through sysfs microvolts.
        else -> null
    }

    internal fun state(sticky: Intent): BatteryNow? {
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (scale <= 0 || level !in 0..scale) return null
        val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        val status = normalizedStatus(sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN), plugged)
        val temp = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { it / 10f }
        return BatteryNow(level * 100f / scale, status, plugged, temp,
            voltageMv(sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)), null)
    }

    /** BATTERY_PROPERTY_CURRENT_NOW as the HAL reports it; the unit is not trusted (see [CurrentScale]). */
    internal fun rawCurrent(ctx: Context): Int? = try {
        ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeUnless { it == Int.MIN_VALUE }
    } catch (e: RuntimeException) {
        Log.w("BatteryMonitor", "Battery current is temporarily unavailable", e)
        null
    }

    /** Signed battery current in µA in the gauge's charge units, normalized by [CurrentScale]. */
    internal fun readCurrent(ctx: Context, battery: BatteryNow): Int? {
        val raw = rawCurrent(ctx) ?: return null
        val factor = CurrentScale.learned(ctx) ?: CurrentScale.provisional(raw, battery.status, battery.plugged)
        return currentUa(CurrentScale.apply(raw, factor), battery.status, battery.plugged)
    }

    /** Fuel-gauge charge counter in µAh, or null where the gauge does not report one. */
    internal fun chargeCounterUah(ctx: Context): Long? = try {
        ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            ?.takeIf { it > 0 && it != Int.MIN_VALUE }?.toLong()
    } catch (e: RuntimeException) {
        null
    }

    fun read(ctx: Context, sticky: Intent? = null, includeCurrent: Boolean = true): BatteryNow? {
        val battery = state(sticky ?: batteryIntent(ctx) ?: return null) ?: return null
        val current = if (includeCurrent) readCurrent(ctx, battery) else null
        return battery.copy(plugged = battery.plugged.coerceAtLeast(0), currentUa = current)
    }
}
