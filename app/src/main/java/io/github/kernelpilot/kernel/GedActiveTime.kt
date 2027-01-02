package io.github.kernelpilot.kernel

/**
 * GED opp_logs reports cumulative active milliseconds at each operating point.
 * Last TS is the time of the driver's last update in ms. The starred row marks
 * the current frequency and can move independently of the accumulated work.
 */
internal class GedActiveTime private constructor(
    private val timestamp: Long,
    private val frequencies: IntArray,
    private val active: LongArray,
) {
    fun percentSince(last: GedActiveTime): Float? {
        if (timestamp <= last.timestamp || !frequencies.contentEquals(last.frequencies)) return null
        val elapsed = timestamp - last.timestamp
        var busy = 0L
        for (i in active.indices) {
            val delta = active[i] - last.active[i]
            if (delta !in 0..(elapsed - busy)) return null
            busy += delta
        }
        return (busy.toDouble() * 100 / elapsed).toFloat()
    }

    companion object {
        private val header = Regex("""GPU\s+Freq\(MHz\)\s+Time\(ms\)""")
        private val row = Regex("""\*?\s*(\d+)\s+(\d+)""")

        fun parse(raw: String?): GedActiveTime? {
            val lines = raw?.trim()?.lines() ?: return null
            if (lines.size < 3 || !lines[0].startsWith("Last TS:") || !header.matches(lines[1].trim())) return null
            val time = lines[0].substringAfter(':').trim().toLongOrNull()?.takeIf { it > 0 } ?: return null
            val frequencies = IntArray(lines.size - 2)
            val active = LongArray(frequencies.size)
            for (i in frequencies.indices) {
                val fields = row.matchEntire(lines[i + 2].trim())?.groupValues ?: return null
                frequencies[i] = fields[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
                active[i] = fields[2].toLongOrNull() ?: return null
            }
            return GedActiveTime(time, frequencies, active)
        }
    }
}
