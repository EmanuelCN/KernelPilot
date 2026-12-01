package io.github.kernelpilot.monitor

import java.util.Calendar
import java.util.TimeZone

/**
 * Android's own battery history (`dumpsys batterystats --history`), which the framework keeps
 * whether or not KernelPilot's monitor runs. The full dump is tens of megabytes, so only the lines
 * that carry battery level, voltage and charge counter updates, screen and power changes, CPU
 * awake transitions and clock or boot markers are kept, on the device, by [FILTER].
 *
 * Two layouts are understood:
 * - Android 14+ ("Battery History [Format: 2]"): `  11-25 13:24:48.459 084 +screen plug=usb ...`
 * - Older releases: `  +1h02m03s123ms (2) 084 +screen ...`, anchored to wall time by `TIME:` lines.
 *
 * The result uses [BatterySample] so the graph and interval statistics treat it like the
 * monitor's own history. Its `uptime` is the integrated CPU-awake time from `+running`/`-running`.
 */
object AndroidBatteryHistory {
    const val FILTER = "grep -F -e volt= -e charge= -e screen -e plug= -e status= -e TIME: -e START -e SHUTDOWN -e RESET -e running"
    const val COMMAND = "dumpsys batterystats --history | $FILTER"

    data class Result(val samples: List<BatterySample>, val awakeKnown: Boolean)

    private val absolute = Regex("""^\s*(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d{3}) (.*)$""")
    private val relative = Regex("""^\s*(\+?(?:\d+d)?(?:\d+h)?(?:\d+m)?(?:\d+s)?\d+ms|0) \(\d+\) (.*)$""")
    private val clock = Regex("""TIME: (\d{4})-(\d\d)-(\d\d)-(\d\d)-(\d\d)-(\d\d)""")
    private val level = Regex("""^(\d{3})(?:\s|$)""")
    private val screenOn = Regex("""(?:^|\s)\+screen(?:\s|$)""")
    private val screenOff = Regex("""(?:^|\s)-screen(?:\s|$)""")
    private val runningOn = Regex("""(?:^|\s)\+running""")
    private val runningOff = Regex("""(?:^|\s)-running""")
    private val field = Regex("""(?:^|\s)(volt|charge|temp|plug|status)=([\w.-]+)""")
    private val durationSeparator = Regex("(\\d)(d|h|m|s)(?=\\d)")

    private fun offsetMs(token: String): Long? = if (token == "0") 0 else
        BatteryStatsParser.parseDuration(token.removePrefix("+").replace(durationSeparator, "$1$2 "))

    fun parse(lines: Sequence<String>, zone: TimeZone = TimeZone.getDefault(), now: Long = System.currentTimeMillis()): Result {
        val cal = Calendar.getInstance(zone)
        cal.timeInMillis = now
        var year = cal.get(Calendar.YEAR)
        var lastMonth = -1
        var anchor: Pair<Long, Long>? = null // relative offset ms -> wall ms
        val out = ArrayList<BatterySample>()
        var boot = 0
        var segmentBase = Long.MIN_VALUE
        var newSegment = true
        var lvl = -1; var screen = false; var powered = false; var charging = false
        var running = false; var awake = 0L; var lastT = Long.MIN_VALUE
        var charge: Long? = null; var volt: Int? = null; var temp: Float? = null
        var awakeKnown = false
        var last: BatterySample? = null

        fun emit(t: Long, force: Boolean) {
            if (lvl < 0) return
            if (segmentBase == Long.MIN_VALUE) segmentBase = t
            val level = lvl.toFloat()
            val p = last
            if (force || p == null || newSegment || p.level != level || p.screenOn != screen || p.powered != powered ||
                p.charging != charging || t - p.wall >= BatteryHistoryPolicy.HEARTBEAT_MS) {
                val sample = BatterySample(t, t - segmentBase, awake, boot, level, screen, powered, charging,
                    chargeUah = charge?.times(1000), voltageMv = volt, tempC = temp, segmentStart = newSegment)
                out += sample; last = sample; newSegment = false
            }
        }

        for (line in lines) {
            val t: Long
            val rest: String
            val abs = absolute.find(line)
            if (abs != null) {
                val (mo, d, h, mi, se, ms) = abs.destructured
                val month = mo.toInt()
                clock.find(abs.groupValues[7])?.let { year = it.groupValues[1].toInt() }
                    ?: run { if (lastMonth > 0 && month < lastMonth) year++ }
                lastMonth = month
                cal.clear(); cal.set(year, month - 1, d.toInt(), h.toInt(), mi.toInt(), se.toInt()); cal.set(Calendar.MILLISECOND, ms.toInt())
                t = cal.timeInMillis
                rest = abs.groupValues[7]
            } else {
                val rel = relative.find(line) ?: continue
                val offset = offsetMs(rel.groupValues[1]) ?: continue
                rest = rel.groupValues[2]
                clock.find(rest)?.let { m ->
                    val (y, mo, d, h, mi, se) = m.destructured
                    cal.clear(); cal.set(y.toInt(), mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), se.toInt())
                    anchor = offset to cal.timeInMillis
                }
                val a = anchor ?: continue
                t = a.second + offset - a.first
            }
            if (lastT != Long.MIN_VALUE && running && t > lastT) awake += t - lastT
            if (rest.startsWith("SHUTDOWN")) {
                if (lastT != Long.MIN_VALUE && last?.wall != lastT) emit(lastT, force = true)
                running = false; lastT = t; continue
            }
            if (rest.startsWith("START")) {
                // A reboot: nothing is known between the shutdown and this point, not even the level.
                boot++; segmentBase = Long.MIN_VALUE; newSegment = true; running = false; awake = 0; lastT = t; lvl = -1; continue
            }
            if (t < lastT - 60_000) { boot++; segmentBase = Long.MIN_VALUE; newSegment = true; awake = 0 } // clock went back
            lastT = t
            var changes = rest
            level.find(changes)?.let { lvl = it.groupValues[1].toInt(); changes = changes.substring(it.range.last + 1) }
            if (lvl < 0 || lvl > 100) continue
            for (f in field.findAll(changes)) {
                val v = f.groupValues[2]
                when (f.groupValues[1]) {
                    "volt" -> volt = v.toIntOrNull()?.takeIf { it in 2_000..20_000 }
                    "charge" -> charge = v.toLongOrNull()?.takeIf { it > 0 }
                    "temp" -> temp = v.toIntOrNull()?.div(10f)
                    "plug" -> powered = v != "none"
                    "status" -> charging = v == "charging"
                }
            }
            if (screenOn.containsMatchIn(changes)) screen = true
            if (screenOff.containsMatchIn(changes)) screen = false
            if (runningOn.containsMatchIn(changes)) { running = true; awakeKnown = true }
            if (runningOff.containsMatchIn(changes)) { running = false; awakeKnown = true }
            emit(t, force = false)
        }
        if (lastT != Long.MIN_VALUE && last?.wall != lastT) emit(lastT, force = true)
        return Result(out, awakeKnown)
    }

    /**
     * The monitor's own points extend Android's history backwards only, so no instant is counted
     * twice: wherever Android has history, its record is used.
     */
    fun merge(android: List<BatterySample>, own: List<BatterySample>): List<BatterySample> {
        val first = android.firstOrNull()?.wall ?: return own
        return own.filter { it.wall < first } + android
    }
}
