package io.github.kernelpilot.monitor

import android.content.SharedPreferences
import androidx.core.content.edit

/** A recent, direction-specific reading for display only. Accounting uses live samples. */
internal data class BatteryNotificationPower(
    val status: Int,
    val plugged: Int,
    val currentUa: Int,
    val voltageMv: Int?,
    val sampledAt: Long,
) {
    fun applyTo(battery: BatteryNow, now: Long): BatteryNow =
        if (battery.status == status && battery.plugged == plugged && now - sampledAt in 0..MAX_AGE_MS) {
            battery.copy(currentUa = currentUa, voltageMv = voltageMv ?: battery.voltageMv)
        } else battery

    fun shouldPersist(previous: BatteryNotificationPower?): Boolean =
        previous == null || status != previous.status || plugged != previous.plugged ||
            sampledAt - previous.sampledAt >= BatteryTracker.PERSIST_MS

    fun persist(prefs: SharedPreferences, boot: Int) = prefs.edit {
        putInt("boot", boot)
        putInt("status", status)
        putInt("plugged", plugged)
        putInt("current_ua", currentUa)
        putInt("voltage_mv", voltageMv ?: 0)
        putLong("elapsed", sampledAt)
    }

    companion object {
        // Cover a screen-off interval and one delayed read without retaining old power indefinitely.
        private const val MAX_AGE_MS = 2 * BatteryTracker.PERSIST_MS

        fun restore(prefs: SharedPreferences, boot: Int, now: Long): BatteryNotificationPower? {
            if (boot < 0 || prefs.getInt("boot", -1) != boot) return null
            val sampledAt = prefs.getLong("elapsed", -1)
            if (sampledAt < 0 || now - sampledAt !in 0..MAX_AGE_MS) return null
            val status = prefs.getInt("status", -1)
            val plugged = prefs.getInt("plugged", -1)
            val current = prefs.getInt("current_ua", Int.MIN_VALUE)
            if (BatteryReader.currentUa(current, status, plugged) != current) return null
            return BatteryNotificationPower(status, plugged, current, prefs.getInt("voltage_mv", 0).takeIf { it > 0 }, sampledAt)
        }
    }
}
