package io.github.kernelpilot.core.parse

import kotlin.math.abs

/** Pure parsers for kernel text formats. All are unit-tested; none touch I/O. */
object Parse {
    private val cpuRangeSeparator = Regex("\\s*-\\s*")
    private val cpuListSeparators = Regex("[,\\s]+")

    /** "[mq-deadline] kyber none" or "lzo [lz4] zstd" -> (current, options). */
    fun bracketChoice(raw: String?): Pair<String?, List<String>> {
        if (raw.isNullOrBlank()) return null to emptyList()
        val tokens = raw.trim().split(Regex("\\s+"))
        var current: String? = null
        val options = tokens.map { t ->
            if (t.startsWith("[") && t.endsWith("]")) t.substring(1, t.length - 1).also { current = it } else t
        }
        // A single unbracketed option (e.g. "none" on old loop devices) is the current value.
        return (current ?: options.singleOrNull()) to options
    }

    /** Whitespace separated integers ("300000 403200 ..."), ignoring junk tokens. */
    fun longs(raw: String?): List<Long> =
        raw?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toLongOrNull() } ?: emptyList()

    fun words(raw: String?): List<String> = raw?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: emptyList()

    /** Kernel CPU lists use comma-separated ranges or space-separated CPU IDs. */
    fun cpuList(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.trim().replace(cpuRangeSeparator, "-").split(cpuListSeparators).flatMap { part ->
            val p = part.trim()
            if (p.isEmpty()) emptyList()
            else if ('-' in p) {
                val (a, b) = p.split('-', limit = 2).map { it.trim().toIntOrNull() }
                if (a != null && b != null && a <= b) (a..b).toList() else emptyList()
            } else listOfNotNull(p.toIntOrNull())
        }.distinct().sorted()
    }

    fun toCpuList(cpus: Collection<Int>): String {
        val s = cpus.distinct().sorted()
        if (s.isEmpty()) return ""
        val parts = ArrayList<String>()
        var start = s[0]; var prev = s[0]
        for (c in s.drop(1)) {
            if (c == prev + 1) { prev = c; continue }
            parts += if (start == prev) "$start" else "$start-$prev"
            start = c; prev = c
        }
        parts += if (start == prev) "$start" else "$start-$prev"
        return parts.joinToString(",")
    }

    /** cpufreq stats/time_in_state: "freqKHz ticks" per line; ticks are USER_HZ (10 ms). */
    fun timeInState(raw: String?): List<Pair<Long, Long>> =
        raw?.lineSequence()?.mapNotNull { line ->
            val p = line.trim().split(Regex("\\s+"))
            if (p.size >= 2) {
                val f = p[0].toLongOrNull(); val t = p[1].toLongOrNull()
                if (f != null && t != null) f to t else null
            } else null
        }?.toList() ?: emptyList()

    /** Use the same estimate on the dashboard and before and after a memory flush. */
    fun availableMemoryKb(values: Map<String, Long>): Long? =
        values["MemAvailable"] ?: values["MemFree"]?.let { it + (values["Cached"] ?: 0) }

    /** /proc/meminfo -> map of key to kB. */
    fun meminfo(raw: String?): Map<String, Long> {
        if (raw == null) return emptyMap()
        val values = LinkedHashMap<String, Long>()
        for (line in raw.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            var start = colon + 1
            while (start < line.length && line[start].isWhitespace()) start++
            var limit = line.length
            while (limit > start && line[limit - 1].isWhitespace()) limit--
            val end = line.indexOf(' ', start).takeIf { it in start until limit } ?: limit
            val value = decimal(line, start, end) ?: continue
            values[line.substring(0, colon).trim()] = value
        }
        return values
    }

    /** One /proc/stat "cpuN" line split into (total, idle) jiffies. idle includes iowait. */
    data class CpuTimes(val total: Long, val idle: Long)

    fun procStat(raw: String?, aggregateOnly: Boolean = false): Map<String, CpuTimes> {
        if (raw == null) return emptyMap()
        val values = LinkedHashMap<String, CpuTimes>()
        for (line in raw.lineSequence()) {
            if (!line.startsWith("cpu")) continue
            var end = 3
            while (end < line.length && !line[end].kernelSeparator()) end++
            if (aggregateOnly && end != 3) continue
            val key = if (end == 3) "cpu" else line.substring(0, end)
            var count = 0
            var total = 0L
            var idle = 0L
            val limit = line.trimEnd().length
            while (count < 8 && end < limit) {
                while (end < limit && line[end].kernelSeparator()) end++
                val start = end
                while (end < limit && !line[end].kernelSeparator()) end++
                val value = decimal(line, start, end) ?: continue
                total += value
                if (count == 3 || count == 4) idle += value
                count++
            }
            if (count >= 4) values[key] = CpuTimes(total, idle)
        }
        return values
    }

    private fun Char.kernelSeparator() = this == ' ' || this in '\t'..'\r'

    internal fun decimal(text: String, from: Int, end: Int): Long? {
        if (from >= end) return null
        val negative = text[from] == '-'
        var index = if (negative || text[from] == '+') from + 1 else from
        if (index == end) return null
        val limit = if (negative) Long.MIN_VALUE else -Long.MAX_VALUE
        var value = 0L
        while (index < end) {
            val digit = text[index++].digitToIntOrNull() ?: return null
            if (value < limit / 10) return null
            value *= 10
            if (value < limit + digit) return null
            value -= digit
        }
        return if (negative) value else -value
    }

    /** Load in percent between two samples; null when counters went backwards (hotplug or reset). */
    fun load(prev: CpuTimes?, cur: CpuTimes?): Float? {
        if (prev == null || cur == null) return null
        val dt = cur.total - prev.total
        val di = cur.idle - prev.idle
        if (dt <= 0 || di < 0) return null
        return ((dt - di).toFloat() / dt * 100f).coerceIn(0f, 100f)
    }

    /**
     * Thermal zone temperatures are millidegrees Celsius by ABI, but some vendor zones report
     * whole or deci-degrees. Values outside a plausible range are rejected (null).
     */
    fun temperatureC(raw: String?): Float? {
        val v = raw?.trim()?.toLongOrNull() ?: return null
        val c = when {
            abs(v) >= 1000 -> v / 1000f
            abs(v) >= 200 -> v / 10f
            else -> v.toFloat()
        }
        return c.takeIf { it > -60f && it < 200f }
    }

    /** `getprop` output: "[key]: [value]". */
    fun getprop(raw: String?): List<Pair<String, String>> {
        val re = Regex("^\\[(.+?)]: \\[(.*)]$")
        return raw?.lineSequence()?.mapNotNull { re.find(it.trim())?.destructured?.let { (k, v) -> k to v } }?.toList()
            ?: emptyList()
    }

    /** KGSL gpu_busy_percentage is "37 %"; gpubusy is "busy total". */
    fun kgslBusyPercent(raw: String?): Float? = raw?.trim()?.removeSuffix("%")?.trim()?.toFloatOrNull()

    fun gpubusy(raw: String?): Float? {
        val n = longs(raw)
        if (n.size < 2 || n[1] <= 0) return null
        return (n[0].toFloat() / n[1] * 100f).coerceIn(0f, 100f)
    }

    /**
     * MediaTek GED gpu_utilization prints "loading idle block" or "loading". Frequency nodes
     * print "<opp> <kHz>". Returns the first number for utilisation.
     */
    fun firstNumber(raw: String?): Float? = raw?.let { Regex("-?\\d+(\\.\\d+)?").find(it)?.value?.toFloatOrNull() }

    fun lastNumber(raw: String?): Long? = raw?.let { Regex("\\d+").findAll(it).lastOrNull()?.value?.toLongOrNull() }

    /** /sys/block/X/stat fields (sectors read = 2, sectors written = 6, io_ticks ms = 9). */
    data class BlockStat(val sectorsRead: Long, val sectorsWritten: Long, val ioTicksMs: Long)

    fun blockStat(raw: String?): BlockStat? {
        val n = longs(raw)
        if (n.size < 10) return null
        return BlockStat(n[2], n[6], n[9])
    }

    private val diskStatFields = Regex("\\s+")
    private val wholeDisk = Regex("sd[a-z]+|mmcblk\\d+|nvme\\d+n\\d+|vd[a-z]+")

    fun isMonitoredDisk(name: String) = wholeDisk.matches(name)

    /** /proc/diskstats prefixes the same counters as sysfs with major, minor and device name. */
    fun diskStats(raw: String?): Map<String, BlockStat> = buildMap {
        raw.orEmpty().lineSequence().forEach { line ->
            val fields = line.trim().split(diskStatFields, limit = 4)
            if (fields.size == 4 && isMonitoredDisk(fields[2])) {
                blockStat(fields[3])?.let { put(fields[2], it) }
            }
        }
    }

    /** /proc/swaps reports size and used KiB separately for each active swap device. */
    data class SwapDevice(val path: String, val sizeKb: Long, val usedKb: Long, val kind: Kind) {
        enum class Kind { ZRAM, VBSWAP, SWAP }
    }

    private val swapZram = Regex("""zram\d+""")
    private val swapVb = Regex("""vbswap\d*""")

    fun swapDevices(raw: String?): List<SwapDevice> = raw.orEmpty().lineSequence().drop(1).mapNotNull { line ->
        val fields = line.trim().split(Regex("""\s+"""))
        val size = fields.getOrNull(2)?.toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val used = fields.getOrNull(3)?.toLongOrNull()?.takeIf { it in 0..size } ?: return@mapNotNull null
        val path = fields[0]
        val device = path.substringAfterLast('/')
        val kind = when {
            swapZram.matches(device) && fields[1] == "partition" -> SwapDevice.Kind.ZRAM
            swapVb.matches(device) && fields[1] == "partition" -> SwapDevice.Kind.VBSWAP
            else -> SwapDevice.Kind.SWAP
        }
        SwapDevice(path, size, used, kind)
    }.distinctBy { it.path }.toList()

    internal fun zramAlgorithms(samples: List<String?>): String? {
        val active = linkedSetOf<String>()
        for (sample in samples) {
            // Don't label aggregate savings with only a subset of the active devices.
            active += bracketChoice(sample).first?.takeIf { it.isNotBlank() } ?: return null
        }
        return active.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    internal data class ZramStats(val residentBytes: Long, val compressionSavingsPercent: Float?)

    // mm_stat starts with orig_data_size, compr_data_size and mem_used_total.
    // Sum bytes before computing savings so small devices don't skew the result.
    internal fun zramStats(samples: List<String?>): ZramStats? {
        if (samples.isEmpty()) return null
        var original = 0L
        var compressed = 0L
        var resident = 0L
        var complete = true
        for (sample in samples) {
            val fields = sample?.trim()?.split(diskStatFields, limit = 4) ?: return null
            resident += fields.getOrNull(2)?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val raw = fields[0].toLongOrNull()
            val stored = fields[1].toLongOrNull()
            if (raw == null || stored == null || stored !in 0..raw) {
                complete = false
            } else {
                original += raw
                compressed += stored
            }
        }
        val savings = if (complete && original > 0) (original - compressed) * 100f / original else null
        return ZramStats(resident, savings)
    }

    fun swapSpace(raw: String?, device: String): Pair<Long, Long>? =
        raw?.lineSequence()?.map(::words)?.firstNotNullOfOrNull { fields ->
            if (fields.size < 4 || fields[0].substringAfterLast('/') != device) return@firstNotNullOfOrNull null
            val total = fields[2].toLongOrNull() ?: return@firstNotNullOfOrNull null
            val used = fields[3].toLongOrNull() ?: return@firstNotNullOfOrNull null
            if (used in 0..total) total to (total - used) else null
        }

    /** /dev/kmsg record "prio,seq,usec,flags;message" -> (seq, usec, message). Continuation lines start with a space. */
    data class KmsgRecord(val seq: Long, val timeUs: Long, val priority: Int, val message: String)

    fun kmsg(line: String): KmsgRecord? {
        val semi = line.indexOf(';')
        if (semi <= 0) return null
        val head = line.substring(0, semi).split(',')
        if (head.size < 3) return null
        val prio = head[0].toIntOrNull() ?: return null
        val seq = head[1].toLongOrNull() ?: return null
        val usec = head[2].toLongOrNull() ?: return null
        return KmsgRecord(seq, usec, prio and 7, line.substring(semi + 1))
    }

    /** Parses a size like "512M", "2G", "1048576" into bytes. */
    fun sizeBytes(raw: String): Long? {
        val t = raw.trim().uppercase()
        val m = Regex("^(\\d+)([KMG]?)B?$").find(t) ?: return null
        val n = m.groupValues[1].toLongOrNull() ?: return null
        return when (m.groupValues[2]) {
            "K" -> n * 1024; "M" -> n * 1024 * 1024; "G" -> n * 1024 * 1024 * 1024; else -> n
        }
    }
}
