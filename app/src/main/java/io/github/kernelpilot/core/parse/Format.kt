package io.github.kernelpilot.core.parse

import java.util.Locale

/** Display formatting shared by every screen, so units read the same everywhere. */
object Format {
    fun mhzFromKhz(khz: Long?, exact: Boolean = false): String = when {
        khz == null || khz <= 0 -> "—"
        khz < 1000 -> "$khz kHz" // e.g. the emulator's dummy cpufreq driver
        exact -> "${khz.toBigDecimal().movePointLeft(3).stripTrailingZeros().toPlainString()} MHz"
        else -> "${khz / 1000} MHz"
    }

    fun gpuClock(khz: Long?, exact: Boolean = false): String =
        if (khz == 0L) "0 MHz" else mhzFromKhz(khz, exact)

    fun gpuLoad(load: Float?): String =
        if (load != null && load > 0f && load < 1f) "<1%" else percent(load)

    /** Compact number for dense grids: MHz, or kHz with unit when below 1 MHz. */
    fun shortFreq(khz: Long?): String = when {
        khz == null || khz <= 0 -> "—"
        khz < 1000 -> "$khz kHz"
        else -> "${khz / 1000}"
    }

    fun percent(v: Float?, decimals: Int = 0): String =
        if (v == null) "—" else String.format(Locale.US, "%.${decimals}f%%", v)

    /** "1 day 6h 35m 31s" style used by the reference app. */
    fun duration(ms: Long?, withMillis: Boolean = false, compact: Boolean = false): String {
        if (ms == null || ms < 0) return "—"
        var s = ms / 1000
        val days = s / 86_400; s %= 86_400
        val h = s / 3600; s %= 3600
        val m = s / 60; s %= 60
        val parts = ArrayList<String>()
        if (compact) {
            if (days > 0) parts += "${days}d"
            if (days > 0 || h > 0) parts += "${h}h"
            if (parts.isNotEmpty() || m > 0) {
                val minutes = if (parts.isEmpty()) m.toString() else m.toString().padStart(2, '0')
                parts += "${minutes}m"
            }
            val seconds = if (parts.isEmpty()) s.toString() else s.toString().padStart(2, '0')
            parts += "${seconds}s"
        } else {
            if (days > 0) parts += if (days == 1L) "1 day" else "$days days"
            if (h > 0) parts += "${h}h"
            if (m > 0) parts += "${m}m"
            if (s > 0 || parts.isEmpty()) parts += "${s}s"
        }
        if (withMillis) parts += "${ms % 1000}ms"
        return parts.joinToString(" ")
    }

    fun bytes(b: Long?): String {
        if (b == null || b < 0) return "—"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = b.toDouble(); var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return if (i <= 2) "${v.toLong()}${units[i]}" else String.format(Locale.US, "%.1f%s", v, units[i])
    }

    fun mib(bytes: Long?): String = if (bytes == null) "—" else "${bytes / 1_048_576} MiB"

    fun rate(bytesPerSec: Double?): String = if (bytesPerSec == null) "—" else bytes(bytesPerSec.toLong()) + "/s"

    fun temperature(celsius: Float?, fahrenheit: Boolean): String = when {
        celsius == null -> "—"
        fahrenheit -> String.format(Locale.US, "%.0f°F", celsius * 9 / 5 + 32)
        else -> String.format(Locale.US, "%.0f°C", celsius)
    }

}
