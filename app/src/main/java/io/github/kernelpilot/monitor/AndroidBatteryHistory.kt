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
    // One pass over each event. Most rows contain only an awake transition or one gauge field.
    private val change = Regex("""(?:^|\s)([+-]screen(?=\s|$)|[+-]running|(?:volt|charge|temp|plug|status)=[\w.-]+)""")
    private val duration = Regex("""(\d+)(ms|[dhms])""")

    // The relative prefix has already validated the order, units and optional leading plus.
    private fun offsetMs(token: String): Long? {
        if (token == "0") return 0
        var offset = 0L
        for (part in duration.findAll(token)) {
            val scale = when (part.groupValues[2]) {
                "d" -> 86_400_000L
                "h" -> 3_600_000L
                "m" -> 60_000L
                "s" -> 1000L
                else -> 1L
            }
            val value = part.groupValues[1].toLongOrNull() ?: return null
            if (value > (Long.MAX_VALUE - offset) / scale) return null
            offset += value * scale
        }
        return offset
    }

    fun parse(lines: Sequence<String>, zone: TimeZone = TimeZone.getDefault(), now: Long = System.currentTimeMillis()): Result =
        Parser(zone, now).apply { lines.forEach(::accept) }.finish()

    /** The root shell delivers one line at a time, in order, while Android is still exporting history. */
    internal class Parser(zone: TimeZone = TimeZone.getDefault(), now: Long = System.currentTimeMillis()) {
        private val cal = Calendar.getInstance(zone).apply { timeInMillis = now }
        private val date = absolute.toPattern().matcher("")
        private val fields = change.toPattern().matcher("")
        private var year = cal.get(Calendar.YEAR)
        private var lastMonth = -1
        private var anchor: Pair<Long, Long>? = null
        private val out = ArrayList<BatterySample>()
        private var boot = 0
        private var segmentBase = Long.MIN_VALUE
        private var newSegment = true
        private var lvl = -1
        private var screen = false
        private var powered = false
        private var charging = false
        private var running: Boolean? = null
        private var awake = 0L
        private var lastT = Long.MIN_VALUE
        private var charge: Long? = null
        private var volt: Int? = null
        private var temp: Float? = null
        private var awakeKnown = false
        private var last: BatterySample? = null
        private var boundary = 0L

        private fun emit(t: Long, force: Boolean) {
            if (lvl < 0) return
            if (segmentBase == Long.MIN_VALUE) segmentBase = t
            val level = lvl.toFloat()
            val p = last
            val changed = p == null || newSegment || p.level != level || p.screenOn != screen ||
                p.powered != powered || p.charging != charging
            if (changed) boundary = t
            if (force || changed || BatteryHistoryPolicy.chargeChanged(p, charge?.times(1000), t, boundary) ||
                t - p.wall >= BatteryHistoryPolicy.HEARTBEAT_MS) {
                val sample = BatterySample(t, t - segmentBase, awake, boot, level, screen, powered, charging,
                    chargeUah = charge?.times(1000), voltageMv = volt, tempC = temp, segmentStart = newSegment)
                out += sample; last = sample; newSegment = false
            }
        }

        fun accept(line: String) {
            val t: Long
            val rest: String
            if (date.reset(line).matches()) {
                val month = date.group(1)!!.toInt()
                rest = date.group(7)!!
                (if ("TIME:" in rest) clock.find(rest) else null)?.let { year = it.groupValues[1].toInt() }
                    ?: run { if (lastMonth > 0 && month < lastMonth) year++ }
                lastMonth = month
                cal.clear()
                cal.set(year, month - 1, date.group(2)!!.toInt(), date.group(3)!!.toInt(),
                    date.group(4)!!.toInt(), date.group(5)!!.toInt())
                cal.set(Calendar.MILLISECOND, date.group(6)!!.toInt())
                t = cal.timeInMillis
            } else {
                val rel = relative.find(line) ?: return
                val offset = offsetMs(rel.groupValues[1]) ?: return
                rest = rel.groupValues[2]
                if ("TIME:" in rest) clock.find(rest)?.let { m ->
                    val (y, mo, d, h, mi, se) = m.destructured
                    cal.clear(); cal.set(y.toInt(), mo.toInt() - 1, d.toInt(), h.toInt(), mi.toInt(), se.toInt())
                    anchor = offset to cal.timeInMillis
                }
                val a = anchor ?: return
                t = a.second + offset - a.first
            }
            // Some dumps omit running events. Until the first one, an
            // explicit screen-on interval is still evidence of awake time.
            if (lastT != Long.MIN_VALUE && (running ?: screen) && t > lastT) awake += t - lastT
            if (rest.startsWith("SHUTDOWN")) {
                if (lastT != Long.MIN_VALUE && last?.wall != lastT) emit(lastT, force = true)
                running = false; lastT = t; return
            }
            if (rest.startsWith("START")) {
                // A reboot: nothing is known between the shutdown and this point, not even the level.
                boot++
                segmentBase = Long.MIN_VALUE
                newSegment = true
                running = null
                awake = 0
                lastT = t
                lvl = -1
                screen = false
                powered = false
                charging = false
                charge = null
                volt = null
                temp = null
                return
            }
            if (t < lastT - 60_000) { boot++; segmentBase = Long.MIN_VALUE; newSegment = true; awake = 0 } // clock went back
            lastT = t
            var changes = rest
            level.find(changes)?.let { lvl = it.groupValues[1].toInt(); changes = changes.substring(it.range.last + 1) }
            if (lvl < 0 || lvl > 100) return
            fields.reset(changes)
            while (fields.find()) {
                val token = fields.group(1)!!
                when (token.substringBefore('=')) {
                    "volt" -> volt = token.substringAfter('=').toIntOrNull()?.takeIf { it in 2_000..20_000 }
                    "charge" -> charge = token.substringAfter('=').toLongOrNull()?.takeIf { it in 1..50_000 }
                    "temp" -> temp = token.substringAfter('=').toIntOrNull()?.div(10f)
                    "plug" -> powered = token != "plug=none"
                    "status" -> charging = token == "status=charging"
                    "+screen" -> screen = true
                    "-screen" -> screen = false
                    "+running" -> { running = true; awakeKnown = true }
                    "-running" -> { running = false; awakeKnown = true }
                }
            }
            emit(t, force = false)
        }

        fun finish(): Result {
            if (lastT != Long.MIN_VALUE && last?.wall != lastT) emit(lastT, force = true)
            return Result(out, awakeKnown)
        }
    }

    /**
     * The monitor's own points extend Android's history backwards only, so no instant is counted
     * twice: wherever Android has history, its record is used.
     */
    fun merge(android: List<BatterySample>, own: List<BatterySample>): List<BatterySample> {
        val first = android.firstOrNull()?.wall ?: return own
        if (own.isEmpty()) return android
        return own.filter { it.wall < first } + android
    }
}
