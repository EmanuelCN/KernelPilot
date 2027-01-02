package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.q
import kotlinx.serialization.Serializable

/** Which driver interface backs the GPU controls. Detection is by node presence, never by SoC name. */
enum class GpuAdapter(val label: String) {
    KGSL("Qualcomm KGSL"),
    PIXEL_MALI("Mali (Pixel/Tensor)"),
    PIXEL_POWERVR("PowerVR (Pixel/Tensor)"),
    EXYNOS("Samsung GPU"),
    MALI("Arm Mali"),
    XCLIPSE("Samsung Xclipse"),
    SAMSUNG_GED("Samsung MediaTek GED"),
    DEVFREQ("devfreq"),
    MEDIATEK_GED("MediaTek GED"),
}

/** Nodes for live GPU monitoring; every field is optional. Frequencies are normalised with [freqToKhz]. */
@Serializable
data class GpuNodes(
    val adapter: GpuAdapter,
    val name: String,
    val curFreq: String?,
    val maxLimit: String?,
    val minLimit: String?,
    val available: String?,
    val busy: String?,
    val busyFormat: BusyFormat,
    val governor: String?,
    val governors: String?,
    val extraDir: String?,
    /** Second source for frequency (MediaTek GED/gpufreqv2) when devfreq stays pinned. */
    val altFreq: String? = null,
    val frequencyFallbacks: List<String> = emptyList(),
    val busyFallbacks: List<String> = emptyList(),
    val frequencyIssue: ReadIssue? = null,
    val utilizationIssue: ReadIssue? = null,
    val hardwareFrequencies: List<Long> = emptyList(),
    val availableRaw: List<Long> = emptyList(),
    val gpuOpps: Map<Int, Long> = emptyMap(),
    val stackOpps: Map<Int, Long> = emptyMap(),
    val kgslLevelsHz: List<Long> = emptyList(),
    val thermalLimit: String? = null,
    val gmuConstraints: String? = null,
    val maliControls: List<String> = emptyList(),
) {
    val frequencyPaths: List<String> get() = when (adapter) {
        GpuAdapter.MEDIATEK_GED, GpuAdapter.DEVFREQ, GpuAdapter.KGSL ->
            (listOfNotNull(altFreq) + frequencyFallbacks + listOfNotNull(curFreq)).distinct()
        else -> (listOfNotNull(curFreq, altFreq) + frequencyFallbacks).distinct()
    }
    val utilizationPaths = listOfNotNull(busy) + busyFallbacks
    val hasRequestedFloor get() = adapter == GpuAdapter.KGSL &&
        (minLimit?.endsWith("/min_clock_mhz") == true || minLimit?.endsWith("/min_pwrlevel") == true)
}

enum class BusyFormat { PERCENT, BUSY_TOTAL, FIRST_NUMBER }

/**
 * GPU discovery. Order matters: vendor drivers that expose richer nodes win over the generic
 * devfreq device that may describe the same GPU (never shown twice).
 *
 * Sources:
 * - KGSL (msm-3.18 .. msm-5.15 graphics-kernel kgsl_pwrctrl.c): gpuclk/max_gpuclk Hz,
 *   *_clock_mhz MHz, gpu_busy_percentage "N %", gpubusy "busy total", devfreq/ governor.
 * - Pixel (google-modules/gpu pixel_gpu_sysfs.c): attributes on the Mali device; kHz;
 *   utilization, cur_freq, scaling_max_freq/scaling_min_freq, governor/available_governors.
 * - Samsung Exynos: /sys/kernel/gpu/gpu_clock, gpu_max_clock, gpu_min_clock, gpu_freq_table,
 *   gpu_busy, gpu_governor, gpu_available_governor (Mali and Xclipse vendor kernels).
 * - Generic devfreq (/sys/class/devfreq/<dev>): cur_freq/min_freq/max_freq Hz,
 *   available_frequencies, governor, available_governors.
 * - MediaTek: GED /sys/kernel/ged/hal/gpu_utilization, current_freqency (kHz), and
 *   /proc/gpufreqv2/gpufreq_status on newer Dimensity.
 */
object Gpu {
    private val gpuDevfreqName = Regex("(kgsl|mali|gpu|sgpu|g3d|pvr|rgx|img|bifrost|valhall)", RegexOption.IGNORE_CASE)

    suspend fun discover(io: KernelIo): GpuNodes? = io.batch {
        val nodes = kgsl(io) ?: devfreq(io) ?: return@batch null
        val available = nodes.available?.let { io.read(it) }
        if (nodes.adapter == GpuAdapter.EXYNOS && nodes.minLimit == "/sys/kernel/gpu/gpu_min_clock" &&
            nodes.maxLimit == "/sys/kernel/gpu/gpu_max_clock") {
            SamsungGed.discover(io, nodes, available)?.let { return@batch it }
        }
        val raw = ExynosGpu.frequencies(nodes.available, available)
        val standard = raw.mapNotNull { freqToSample(nodes.available.orEmpty(), it.toString()) }
        if (nodes.adapter != GpuAdapter.MEDIATEK_GED)
            return@batch nodes.copy(hardwareFrequencies = standard.distinct().sorted(), availableRaw = raw)
        val tables = io.readMany(listOf(MediaTek.OPP, MediaTek.STACK_OPP, MediaTek.LEGACY_OPP))
        fun opps(path: String) = MediaTek.workingOpps(tables[path]).mapKeys { it.key.toInt() }
        val gpu = opps(MediaTek.OPP).ifEmpty { opps(MediaTek.LEGACY_OPP) }
        val stack = opps(MediaTek.STACK_OPP)
        nodes.copy(hardwareFrequencies = gpu.values.toList().ifEmpty { standard }.distinct().sorted(),
            availableRaw = raw, gpuOpps = gpu, stackOpps = stack)
    }

    private suspend fun kgsl(io: KernelIo): GpuNodes? {
        val d = "/sys/class/kgsl/kgsl-3d0"
        if (!io.exists(d)) return null
        val df = "$d/devfreq"
        val clocks = listOf("$d/gpuclk", "$df/cur_freq", "$d/clock_mhz", "/sys/kernel/gpu/gpu_clock")
        val paths = clocks + listOf("$df/governor", "$d/gpu_busy_percentage",
            "$df/max_freq", "$df/min_freq", "$d/min_clock_mhz", "$d/max_pwrlevel", "$d/min_pwrlevel",
            "$d/max_gpuclk", "$d/max_clock_mhz", "$d/gpu_available_frequencies", "$df/available_frequencies")
        val values = io.readMany(paths)
        val classClocks = if (kgslClockKhz("$df/cur_freq", values["$df/cur_freq"]) == null) {
            val base = "/sys/class/devfreq"
            val entries = io.list(base)
            val named = entries.filter { kgslDevfreqDevice(it) }
            val numbered = entries.filter { it.matches(Regex("devfreq[0-9]+")) }
            val names = io.readMany(numbered.map { "$base/$it/name" })
            val candidates = (named + numbered.filter { kgslDevfreqDevice(names["$base/$it/name"].orEmpty()) })
                .map { "$base/$it/cur_freq" }
            io.readMany(candidates)
        } else emptyMap()
        val readings = (clocks.associateWith { values[it] } + classClocks)
            .filter { (path, value) -> kgslClockKhz(path, value) != null }.keys
        val primary = readings.firstOrNull()
        val writable = io.writable(paths.filter { values[it] != null })
        fun supported(vararg candidates: String) = candidates.firstOrNull { it in writable }
            ?: candidates.firstOrNull { values[it] != null }
        val levels = Parse.longs(values["$d/gpu_available_frequencies"])
        val hasLevels = levels.isNotEmpty()
        val max = supported("$df/max_freq", "$d/max_pwrlevel").takeUnless { it?.endsWith("/max_pwrlevel") == true && !hasLevels }
        val min = supported("$d/min_clock_mhz", "$df/min_freq", "$d/min_pwrlevel")
            .takeUnless { it?.endsWith("/min_pwrlevel") == true && !hasLevels }
        val busyPct = values["$d/gpu_busy_percentage"] != null
        // Gen8 creates this attribute under the GMU platform device. Kernels with multiple
        // matching devices need an explicit binding to associate a ceiling with kgsl-3d0.
        val constraints = if (values["$d/min_clock_mhz"] != null) {
            io.scan(listOf("/sys/bus/platform/devices/*/dcvs/gpu_maxclk_constraints"))
                .filter { it.readable }.singleOrNull()?.path
        } else null
        return GpuNodes(
            GpuAdapter.KGSL, "kgsl-3d0",
            curFreq = primary ?: "$d/gpuclk",
            frequencyFallbacks = readings.filter { it != primary },
            maxLimit = max, minLimit = min,
            available = if (hasLevels) "$d/gpu_available_frequencies" else "$df/available_frequencies",
            busy = if (busyPct) "$d/gpu_busy_percentage" else "$d/gpubusy",
            busyFormat = if (busyPct) BusyFormat.PERCENT else BusyFormat.BUSY_TOTAL,
            governor = "$df/governor".takeIf { values[it] != null },
            governors = "$df/available_governors".takeIf { values["$df/governor"] != null },
            extraDir = d,
            kgslLevelsHz = levels,
            thermalLimit = listOf("$d/max_gpuclk", "$d/max_clock_mhz").firstOrNull { values[it] != null },
            gmuConstraints = constraints,
        )
    }

    private fun kgslClockKhz(path: String, raw: String?): Long? =
        if (raw?.trim()?.toLongOrNull() == 0L) 0L else freqToSample(path, raw)

    internal suspend fun readKgslClock(
        io: KernelIo, nodes: GpuNodes, primaryRaw: String?,
        readFallbacks: suspend (Collection<String>) -> Map<String, String?> = { io.readMany(it) },
    ): Long? {
        // A readable zero is a valid current-clock sample. Only unreadable or malformed
        // samples fall back to another getter, which may report a stale nonzero rate.
        nodes.curFreq?.let { kgslClockKhz(it, primaryRaw) }?.let { return it }
        val fallback = readFallbacks(nodes.frequencyFallbacks)
        return nodes.frequencyFallbacks.firstNotNullOfOrNull { kgslClockKhz(it, fallback[it]) }
    }

    private fun kgslDevfreqDevice(name: String): Boolean =
        name.substringAfterLast(',').substringAfterLast('.').substringAfterLast(':') == "kgsl-3d0"

    internal const val STATUS = "/proc/gpufreqv2/gpufreq_status"
    internal const val LEGACY = "/proc/gpufreq/gpufreq_var_dump"
    private val gedFrequencies = MediaTek.hal.map { "$it/current_freqency" }
    private val gedUtilization = MediaTek.hal.map { "$it/gpu_utilization" }
    private val gedTotals = MediaTek.hal.map { "$it/gpu_sum_loading" }
    private val gedOppLogs = MediaTek.hal.map { "$it/opp_logs" }
    private const val GED_LOADING = "/sys/module/ged/parameters/gpu_loading"
    private const val MALI_ACTIVE = "/proc/mtk_mali/gpu_utilization"
    private val gedLoads = gedUtilization + gedTotals + GED_LOADING

    private val powerVrPlatformGlobs = listOf(
        "/sys/devices/platform/*.gpu*/devfreq/*/available_frequencies",
        "/sys/devices/platform/sswrp_gpu*/*.gpu*/devfreq/*/available_frequencies",
    )

    private suspend fun devfreq(io: KernelIo): GpuNodes? {
        val base = "/sys/class/devfreq"
        val classDirs = io.list(base).filter(gpuDevfreqName::containsMatchIn).map { "$base/$it" }
        val vendorClocks = listOf(STATUS, LEGACY) + gedFrequencies
        val gedPaths = gedLoads + vendorClocks
        suspend fun hasGed(readings: Map<String, String?>): Boolean =
            gedPaths.any { readings[it] != null } || io.exists("/sys/kernel/ged/hal") || io.exists("/proc/gpufreqv2")
        ExynosGpu.discover(io, classDirs) { hasGed(io.readMany(gedPaths)) }?.let { nodes ->
            // Samsung's clock and limit interface can coexist with MediaTek load telemetry.
            if (nodes.adapter != GpuAdapter.EXYNOS && nodes.adapter != GpuAdapter.MALI) return nodes
            val loads = io.readMany(gedLoads)
            return if (gedLoads.any { loads[it] != null } || io.exists(MALI_ACTIVE))
                withMediaTekLoad(io, nodes, loads) else nodes
        }
        val dirs = if (classDirs.isNotEmpty()) classDirs else io.scan(powerVrPlatformGlobs)
            .map { it.path.substringBeforeLast('/') }
            .distinct()
        val settings = dirs.flatMap { d ->
            listOf(
                "$d/cur_freq", "$d/target_freq", "$d/trans_stat", "$d/available_frequencies",
                "$d/load", "$d/utilization",
                "$d/device/cur_freq", "$d/device/available_frequencies",
                "$d/vote_manager/thermal_max_freq", "$d/vote_manager/soft_max_freq",
                "$d/capacity_headroom", "$d/device/power_state/current",
            )
        }
        val found = io.readMany(gedPaths + settings + "/sys/kernel/gpu/gpu_busy")
        val d = dirs.firstOrNull { freqToSample("$it/cur_freq", found["$it/cur_freq"]) != null }
            ?: dirs.firstOrNull { freqToSample("$it/device/cur_freq", found["$it/device/cur_freq"]) != null }
            ?: dirs.firstOrNull { freqToSample("$it/target_freq", found["$it/target_freq"]) != null }
            ?: dirs.firstOrNull { found["$it/available_frequencies"] != null || found["$it/device/available_frequencies"] != null }
            ?: dirs.firstOrNull()
        val mtk = hasGed(found) || io.exists(MALI_ACTIVE)
        if (!mtk && d == null) return null

        val isPixelPowerVr = !mtk && d != null && (
            found["$d/vote_manager/thermal_max_freq"] != null ||
                found["$d/vote_manager/soft_max_freq"] != null ||
                found["$d/capacity_headroom"] != null ||
                found["$d/device/power_state/current"] != null ||
                io.exists("$d/vote_manager") ||
                io.deviceTreeCompatible("$d/device/of_node/compatible").any {
                    it == "img,gpu" || it.startsWith("google,") && it.endsWith("-gpu")
                }
            )

        val current = d?.let { "$it/cur_freq" }
        val devfreqFallbacks = d?.let { listOf("$it/device/cur_freq", "$it/target_freq", "$it/trans_stat") }.orEmpty()
        // Verified vendor clock readouts take priority when readable. Some devfreq shims always return 0.
        val clockCandidates = if (isPixelPowerVr) {
            (listOfNotNull(current) + devfreqFallbacks).distinct()
        } else {
            (vendorClocks + listOfNotNull(current) + devfreqFallbacks).distinct()
        }
        val usableClocks = clockCandidates.filter { found[it] != null }
        val loadCandidates = listOfNotNull(d?.let { "$it/utilization" }, d?.let { "$it/load" }, "/sys/kernel/gpu/gpu_busy", LEGACY)
        val usableLoad = loadCandidates.filter { found[it] != null && (it != LEGACY || legacyLoad.containsMatchIn(found[it].orEmpty())) }
        fun failure(paths: List<String>) = paths.mapNotNull(io::readIssue).firstOrNull { it == ReadIssue.PERMISSION }
        val adapter = when {
            mtk -> GpuAdapter.MEDIATEK_GED
            isPixelPowerVr -> GpuAdapter.PIXEL_POWERVR
            else -> GpuAdapter.DEVFREQ
        }
        val primary = when {
            isPixelPowerVr -> usableClocks.firstOrNull() ?: current
            else -> current?.takeIf { it in usableClocks }
        }
        val alt = if (isPixelPowerVr) null else usableClocks.firstOrNull { it != primary }
        val fallbacks = if (isPixelPowerVr) {
            usableClocks.filter { it != primary }
        } else {
            usableClocks.filter { it != primary && it != alt }
        }
        val available = d?.let {
            if (found["$it/available_frequencies"] != null) "$it/available_frequencies"
            else if (found["$it/device/available_frequencies"] != null) "$it/device/available_frequencies"
            else "$it/available_frequencies"
        }
        val thermalLimit = d?.let { "$it/vote_manager/thermal_max_freq" }?.takeIf { found[it] != null }
        val nodes = GpuNodes(
            adapter, d?.substringAfterLast('/') ?: "GPU",
            curFreq = primary, maxLimit = d?.let { "$it/max_freq" }, minLimit = d?.let { "$it/min_freq" },
            available = available,
            busy = usableLoad.firstOrNull(), busyFormat = BusyFormat.FIRST_NUMBER,
            governor = d?.let { "$it/governor" }, governors = d?.let { "$it/available_governors" },
            extraDir = d.takeIf { isPixelPowerVr },
            altFreq = alt,
            frequencyFallbacks = fallbacks,
            busyFallbacks = usableLoad.drop(1),
            frequencyIssue = failure(clockCandidates), utilizationIssue = failure(loadCandidates),
            thermalLimit = thermalLimit,
        )
        return if (mtk) withMediaTekLoad(io, nodes, found, d) else nodes
    }

    private suspend fun withMediaTekLoad(
        io: KernelIo, nodes: GpuNodes, found: Map<String, String?>, df: String? = null,
    ): GpuNodes {
        val paths = buildList {
            addAll(gedUtilization.filter { found[it] != null })
            // The aliases can refer to the same counters. Track only one pair per sample.
            gedTotals.firstOrNull { found[it] != null }?.let(::add)
            addAll(nodes.utilizationPaths)
            if (nodes.adapter == GpuAdapter.MEDIATEK_GED) {
                // GED can own clocks and controls while Mali exports load on the parent device.
                val devices = listOfNotNull(df?.let { "$it/device" }, "/sys/class/misc/mali0/device")
                val percentages = devices.flatMap { listOf("$it/utilization", "$it/load") }
                val pairs = (listOfNotNull(df) + devices).map { "$it/busy_time" to "$it/total_time" }
                val values = io.readMany(percentages + pairs.flatMap { it.toList() })
                addAll(percentages.filter { values[it] != null })
                for ((busy, total) in pairs) {
                    if (values[busy] != null && values[total] != null) { add(busy); add(total) }
                }
            }
            if (found[GED_LOADING] != null) add(GED_LOADING)
            // OPP logs walk the whole table and Mali's proc reader advances kbase's DVFS baseline.
            val deferred = io.scan(gedOppLogs + MALI_ACTIVE).filter { it.readable }.map { it.path }
            gedOppLogs.firstOrNull { it in deferred }?.let(::add)
            if (MALI_ACTIVE in deferred) add(MALI_ACTIVE)
        }
        val issue = nodes.utilizationIssue ?: gedLoads.mapNotNull(io::readIssue).firstOrNull { it == ReadIssue.PERMISSION }
        return nodes.copy(busy = paths.firstOrNull(), busyFallbacks = paths.drop(1), utilizationIssue = issue)
    }

    private val busyPercent = Regex("""([0-9]+(?:\.[0-9]+)?)\s*%?""")
    private val gedBusy = Regex("""(\d+)\s+\d+\s+\d+(?:\s+\d+)?""")
    private val maliActive = Regex("""^ACTIVE=(\d+)(?:\s|$)""")
    private val gedCounters = Regex("""(\d+)\s+(\d+)""")
    private val gpuOpp = Regex("""(?m)^\[GPU\s+OPP\]\s+Index:\s*\d+,\s*Freq:\s*(\d+)\b""")
    private val legacyOpp = Regex("""\bg_cur_(?:opp|gpu)_freq\s*[:=]\s*(\d+)\b""")
    private val stackOpp = Regex("""(?m)^\[STACK\s+OPP]\s+Index:\s*-?\d+,\s*Freq:\s*(\d+)\b""")
    private val effectiveCeiling = Regex("""(?m)^\[PPM Ceiling]\s+LimitIndex:\s*(\d+)""")
    private val effectiveFloor = Regex("""(?m)^\[PPM Floor]\s+LimitIndex:\s*(\d+)""")
    private val legacyCeiling = Regex("""(?m)^g_max_limited_idx\s*=\s*(\d+)""")

    internal fun stackClock(raw: String?) =
        raw?.let(stackOpp::find)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }

    internal fun hasStackDomain(nodes: GpuNodes, status: String?): Boolean =
        nodes.stackOpps.isNotEmpty() || status?.let(stackOpp::containsMatchIn) == true

    internal fun effectiveLimits(nodes: GpuNodes, modern: String?, legacy: String?): Pair<Long?, Long?> {
        val table = if (hasStackDomain(nodes, modern)) nodes.stackOpps else nodes.gpuOpps
        val ceiling = modern?.let(effectiveCeiling::find) ?: legacy?.let(legacyCeiling::find)
        val floor = modern?.let(effectiveFloor::find)
        return table[ceiling?.groupValues?.get(1)?.toIntOrNull()] to table[floor?.groupValues?.get(1)?.toIntOrNull()]
    }

    internal data class MonitorLimits(
        val maxKhz: Long? = null, val minKhz: Long? = null,
        val stackMaxKhz: Long? = null, val stackMinKhz: Long? = null,
        val thermalMaxKhz: Long? = null,
    )

    internal fun monitorLimits(nodes: GpuNodes, values: Map<String, String?>): MonitorLimits {
        if (nodes.adapter == GpuAdapter.MEDIATEK_GED) {
            val status = values[STATUS]
            val split = hasStackDomain(nodes, status)
            val (max, min) = effectiveLimits(nodes, status, values[LEGACY].takeUnless { split })
            // Dual-clock PPM indices are in the stack domain. Keep them off the GPU core axis.
            return if (split) MonitorLimits(stackMaxKhz = max, stackMinKhz = min) else MonitorLimits(max, min)
        }
        fun limit(path: String?) = path?.let {
            if (nodes.adapter == GpuAdapter.KGSL) kgslLimitHz(nodes, it, values[it])?.div(1000)
            else freqToSample(it, values[it])
        }
        val gmu = values[nodes.gmuConstraints]?.lineSequence()?.associate {
            it.substringBefore(':').trim() to it.substringAfter(':', "").trim()
        }.orEmpty()
        fun gmuLimit(name: String) = gmu[name]?.toLongOrNull()?.takeIf { it > 0 }?.div(1000)
        val thermal = gmuLimit("thermal_gpuclk") ?: limit(nodes.thermalLimit)
        val max = listOfNotNull(limit(nodes.maxLimit), thermal, gmuLimit("aggregated_max_gpuclk")).minOrNull()
        val min = limit(nodes.minLimit)
        return if (nodes.adapter == GpuAdapter.SAMSUNG_GED) MonitorLimits(max, SamsungGed.effectiveFloor(min, max))
        else MonitorLimits(max, min, thermalMaxKhz = thermal)
    }

    internal fun isGedClock(path: String) = path in gedFrequencies
    private val legacyLoad = Regex("""(?m)^\s*gpu_loading\s*[:=]\s*(\d+)\b""")
    private val gedClock = Regex("""\d+\s+(\d+)""")

    fun parseBusy(n: GpuNodes, raw: String?): Float? = parseBusy(n, n.busy, raw)

    /** Only the sampling session owns counter history. Discovery metadata can outlive a reboot. */
    internal class LoadReader(private val nodes: GpuNodes) {
        private val counter = nodes.utilizationPaths.firstOrNull { it in gedTotals }
        private val oppLog = nodes.utilizationPaths.firstOrNull { it in gedOppLogs }
        private val mali = MALI_ACTIVE in nodes.utilizationPaths
        private val primary = nodes.busy?.takeIf { it in gedUtilization }
        private val passive = nodes.utilizationPaths.filterNot { it == MALI_ACTIVE || it == oppLog }
        val paths = when {
            primary != null -> listOfNotNull(primary, counter)
            passive.isNotEmpty() -> passive
            else -> listOfNotNull(nodes.busy)
        }
        private val alternatives = nodes.utilizationPaths.filterNot { it in paths || it == MALI_ACTIVE }
        private val mediaTek = primary != null || counter != null || oppLog != null || mali || GED_LOADING in paths
        private var previous: Pair<ULong, ULong>? = null
        private var previousOpp: GedActiveTime? = null
        private var lastZero = false
        val hasBaseline get() = previous != null || previousOpp != null

        // GED accumulates percent * time and elapsed time, not busy time and total time.
        private fun interval(raw: String?): Float? {
            val fields = raw?.trim()?.let(gedCounters::matchEntire)?.groupValues
            val load = fields?.get(1)?.toULongOrNull()
            val time = fields?.get(2)?.toULongOrNull()
            val last = previous
            previous = if (load != null && time != null) load to time else null
            if (last == null || load == null || time == null || time <= last.second || load < last.first) return null
            val percent = (load - last.first).toDouble() / (time - last.second).toDouble()
            return percent.takeIf { it <= 100.0 }?.toFloat()
        }

        suspend fun read(
            values: Map<String, String?>, fallback: suspend (Collection<String>) -> Map<String, String?>,
        ): Float? {
            if (!mediaTek) return readBusy(nodes, values)

            // GED's snapshot can land between frames. Keep the time-weighted counters
            // warm even on a successful read so the next zero covers exactly one interval.
            val average = counter?.let { interval(values[it]) }
            val snapshot = readBusy(nodes, values)
            val repeatedZero = lastZero && snapshot == 0f
            lastZero = snapshot == 0f
            val direct = when {
                primary != null && snapshot != null && snapshot > 0f -> snapshot
                average != null -> average
                !repeatedZero -> snapshot
                else -> null
            }
            if (direct != null) {
                previousOpp = null
                return direct
            }

            // An isolated zero may be genuine idle. If zeros persist without a usable
            // interval, check independent driver readings before accepting another zero.
            val extra = if (alternatives.isEmpty()) values else fallback(alternatives)
            if (oppLog != null) {
                val last = previousOpp
                val current = GedActiveTime.parse(extra[oppLog])
                previousOpp = current
                if (current != null && last != null) current.percentSince(last)?.let { return it }
            }
            val other = readBusy(nodes, extra, skipZero = repeatedZero)
            if (other != null && other > 0f) return other
            if (mali && MALI_ACTIVE !in paths) {
                parseBusy(nodes, MALI_ACTIVE, fallback(listOf(MALI_ACTIVE))[MALI_ACTIVE])?.let { return it }
            }
            return other ?: snapshot
        }
    }

    /** A devfreq time pair is one sample. Neither counter alone is a percentage. */
    internal fun readBusy(n: GpuNodes, values: Map<String, String?>, skipZero: Boolean = false): Float? {
        for ((index, path) in n.utilizationPaths.withIndex()) {
            val load = if (path.endsWith("/busy_time")) {
                val busy = values[path]?.toLongOrNull() ?: continue
                val next = n.utilizationPaths.getOrNull(index + 1)?.takeIf { it.endsWith("/total_time") } ?: continue
                val total = values[next]?.toLongOrNull() ?: continue
                if (total <= 0 || busy !in 0..total) continue
                (busy.toDouble() * 100 / total).toFloat()
            } else parseBusy(n, path, values[path]) ?: continue
            if (!skipZero || load > 0f) return load
        }
        return null
    }

    fun parseBusy(n: GpuNodes, path: String?, raw: String?): Float? {
        val text = raw?.trim() ?: return null
        return when {
            path?.endsWith("/busy_time") == true || path?.endsWith("/total_time") == true -> null
            path in gedTotals || path in gedOppLogs -> null
            path == MALI_ACTIVE -> maliActive.find(text)?.groupValues?.get(1)?.toFloatOrNull()
            path in gedUtilization -> (gedBusy.matchEntire(text) ?: busyPercent.matchEntire(text))
                ?.groupValues?.get(1)?.toFloatOrNull()
            path == LEGACY -> legacyLoad.find(text)?.groupValues?.get(1)?.toFloatOrNull()
            n.busyFormat == BusyFormat.BUSY_TOTAL -> Parse.gpubusy(text)
            n.busyFormat == BusyFormat.PERCENT || n.adapter in setOf(GpuAdapter.DEVFREQ, GpuAdapter.MEDIATEK_GED) ->
                busyPercent.matchEntire(text)?.groupValues?.get(1)?.toFloatOrNull()
            else -> Parse.firstNumber(text)
        }?.takeIf { it in 0f..100f }
    }

    private val activeTransStat = Regex("""(?m)^\s*\*\s*(\d+)\s*:""")

    fun freqToSample(path: String, raw: String?): Long? {
        val text = raw?.trim() ?: return null
        val amount = when {
            path == STATUS -> gpuOpp.find(text)?.groupValues?.get(1)
            path == LEGACY -> legacyOpp.find(text)?.groupValues?.get(1)
            path in gedFrequencies -> gedClock.matchEntire(text)?.groupValues?.get(1)
            path.endsWith("/trans_stat") -> activeTransStat.find(text)?.groupValues?.get(1)
            else -> text
        }?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return when (path) {
            STATUS, LEGACY -> amount
            in gedFrequencies -> freqToKhz(amount)
            else -> when {
                path.endsWith("/device/cur_freq") || path.endsWith("/device/available_frequencies") -> freqToKhz(amount)
                path.contains("/devfreq/") ->
                    if (amount < 10_000_000L && ExynosGpu.isGpuDevice(path)) freqToKhz(amount) else amount / 1000
                path.endsWith("_mhz") -> amount * 1000
                path.endsWith("/gpuclk") || path.endsWith("/gpu_available_frequencies") -> amount / 1000
                else -> freqToKhz(amount)
            }
        }.takeIf { it > 0 }
    }

    /**
     * Resolves a live GPU clock in kHz for non-KGSL adapters. Tries all readable sources for a
     * positive clock first. Pixel and Samsung GPUs can report a literal zero while powered off.
     */
    internal fun readClockKhz(nodes: GpuNodes, paths: List<String>, values: Map<String, String?>): Long? {
        paths.firstNotNullOfOrNull { freqToSample(it, values[it]) }?.let { return it }
        if (nodes.adapter == GpuAdapter.PIXEL_POWERVR || nodes.adapter == GpuAdapter.PIXEL_MALI ||
            nodes.adapter == GpuAdapter.EXYNOS || nodes.adapter == GpuAdapter.XCLIPSE || nodes.adapter == GpuAdapter.MALI) {
            if (paths.any { (it.endsWith("/cur_freq") || it.endsWith("/clock") || it.endsWith("/gpu_clock")) &&
                values[it]?.trim()?.toLongOrNull() == 0L }) {
                return 0L
            }
        }
        return null
    }

    /** Compatibility with callers that have raw clock samples without their paths. */
    fun parseFreqKhz(raw: String?, alt: String?): Long? =
        freqToSample(STATUS, alt) ?: freqToSample(gedFrequencies.first(), alt) ?: freqToSample("", raw)

    fun availableKhz(raw: String?): List<Long> = Parse.longs(raw).filter { it > 0 }.map(::freqToKhz).distinct().sorted()

    /** Prefer the vendor floor when it has a verified driver contract. */
    suspend fun controlSpecs(io: KernelIo, nodes: GpuNodes?): List<TunableSpec> = io.batch {
        val includeVendorGpu = nodes == null || nodes.adapter == GpuAdapter.MEDIATEK_GED || nodes.adapter == GpuAdapter.DEVFREQ
        val generic = nodes?.let { specs(io, it, if (includeVendorGpu) emptyList() else MediaTek.sharedPaths) }.orEmpty()
        val vendor = MediaTek.specs(io, includeVendorGpu)
        if (nodes?.adapter != GpuAdapter.MEDIATEK_GED) return@batch generic + vendor
        // Keep the native maximum control from the earlier GED layout when FIXCMD owns the floor.
        val independentFloor = vendor.any { it.id == "mtk.ged.floor" && it.path == MediaTek.LIMIT_TABLE }
        val replaced = vendor.mapNotNull {
            when (it.id) {
                "mtk.ged.floor" -> "gpu.min"
                "mtk.ged.cap" -> "gpu.max".takeUnless { independentFloor }
                else -> null
            }
        }.toSet()
        val telemetry = buildList {
            if (nodes.hardwareFrequencies.isNotEmpty()) add(TunableSpec("mtk.gpu.opps", nodes.available ?: MediaTek.OPP,
                "Supported GPU operating points", ValueKind.TEXT, "MediaTek GPU", readOnly = true, allowBoot = false,
                reader = Reader { nodes.hardwareFrequencies.joinToString(" · ") { Format.mhzFromKhz(it) } }))
            if (nodes.stackOpps.isNotEmpty()) add(TunableSpec("mtk.stack.opps", MediaTek.STACK_OPP,
                "Supported stack operating points", ValueKind.TEXT, "MediaTek GPU", readOnly = true, allowBoot = false,
                reader = Reader { nodes.stackOpps.values.distinct().sorted().joinToString(" · ") { Format.mhzFromKhz(it) } }))
            val status = io.readMany(listOf(STATUS, LEGACY))
            val (ceiling, floor) = effectiveLimits(nodes, status[STATUS], status[LEGACY])
            val domainPrefix = if (nodes.stackOpps.isEmpty()) "" else "stack "
            val source = STATUS.takeIf { status[it] != null } ?: LEGACY
            fun limit(max: Boolean) = TunableSpec("mtk.effective.${if (max) "max" else "min"}", source,
                "Effective $domainPrefix${if (max) "max" else "min"} freq", ValueKind.FREQ, "MediaTek GPU",
                freqUnit = FreqUnit.KHZ, readOnly = true, allowBoot = false,
                reader = Reader { access ->
                    val raw = access.readMany(listOf(STATUS, LEGACY))
                    val limits = effectiveLimits(nodes, raw[STATUS], raw[LEGACY])
                    (if (max) limits.first else limits.second)?.toString()
                })
            if (ceiling != null) add(limit(true))
            if (floor != null) add(limit(false))
        }
        generic.filterNot { it.id in replaced }
            .map { if (it.pairId in replaced) it.copy(pairId = null) else it } + vendor + telemetry
    }

    /** Tunables shown in "GPU control". */
    suspend fun specs(io: KernelIo, n: GpuNodes, extraPaths: List<String> = emptyList()): List<TunableSpec> = io.batch {
        if (n.adapter == GpuAdapter.SAMSUNG_GED) return@batch SamsungGed.specs(io, n)
        val kgslDir = n.extraDir?.takeIf { n.adapter == GpuAdapter.KGSL }
        val pvrDir = n.extraDir?.takeIf { n.adapter == GpuAdapter.PIXEL_POWERVR }
        val maliDir = n.extraDir?.takeIf { n.adapter == GpuAdapter.PIXEL_MALI }
        val extras = buildList {
            addAll(n.maliControls)
            kgslDir?.let { d -> addAll(kgslControls.map { "$d/${it.first}" }); add("$d/thermal_pwrlevel") }
            pvrDir?.let { d ->
                add("$d/vote_manager/thermal_max_freq")
                add("$d/vote_manager/soft_max_freq")
                add("$d/vote_manager/soft_min_freq")
                add("$d/capacity_headroom")
                add("$d/polling_interval")
                add("$d/device/apm_latency_ms")
                add("$d/device/power_state/current")
            }
            maliDir?.let { d ->
                add("$d/dvfs_period")
                add("$d/capacity_headroom")
                add("$d/power_policy")
            }
        }
        val present = io.readMany(listOfNotNull(n.maxLimit, n.minLimit, n.governor, n.governors,
            n.available.takeIf { n.availableRaw.isEmpty() }) + extras + extraPaths, classified = true)
        val choices = n.availableRaw.ifEmpty { ExynosGpu.frequencies(n.available, present[n.available]) }
            .map(Long::toString)
        val list = ArrayList<TunableSpec>()
        for ((path, max) in listOf(n.maxLimit to true, n.minLimit to false)) {
            if (path == null) continue
            val label = if (max) "Max freq" else "Min freq"
            val spec = TunableSpec(if (max) "gpu.max" else "gpu.min", path, label, ValueKind.FREQ, "GPU",
                staticChoices = choices, order = 220, isMax = max,
                pairId = if (max) "gpu.min".takeIf { n.minLimit != null } else "gpu.max".takeIf { n.maxLimit != null })
            list += when {
                kgslDir != null -> kgslLimitSpec(n, spec)
                n.adapter == GpuAdapter.EXYNOS || n.adapter == GpuAdapter.XCLIPSE || n.adapter == GpuAdapter.MALI ->
                    spec.copy(staticChoices = ExynosGpu.nativeChoices(choices, present[path]))
                else -> spec
            }
        }
        n.governor?.let {
            val spec = TunableSpec("gpu.gov", it, "GPU governor", ValueKind.CHOICE, "GPU", choicesPath = n.governors, order = 210)
            list += if (it.endsWith("/dvfs_governor")) ExynosGpu.governor(spec, present[it]) else spec
        }
        if (kgslDir != null) {
            kgslControls.filter { present["$kgslDir/${it.first}"] != null }.forEach { (name, kind) ->
                val path = "$kgslDir/$name"
                val readOnly = name == "popp" && !poppWritable(io, path)
                list += TunableSpec("gpu.kgsl.$name", path, tunableLabel(name), kind, "KGSL", order = 230,
                    readOnly = readOnly, allowBoot = !readOnly)
            }
            if (present["$kgslDir/thermal_pwrlevel"] != null) {
                list += TunableSpec("gpu.kgsl.thermal_pwrlevel", "$kgslDir/thermal_pwrlevel", tunableLabel("thermal_pwrlevel"), ValueKind.INT, "KGSL",
                    readOnly = true, note = "Set by the thermal framework")
            }
        }
        if (pvrDir != null) {
            val voteDir = "$pvrDir/vote_manager"
            if (present["$voteDir/thermal_max_freq"]?.toLongOrNull()?.let { it > 0 } == true) {
                list += TunableSpec("gpu.pvr.thermal_max", "$voteDir/thermal_max_freq", "Thermal max freq",
                    ValueKind.FREQ, "PowerVR", freqUnit = FreqUnit.HZ, readOnly = true, allowBoot = false, order = 224,
                    note = "Set by the thermal framework")
            }
            if (present["$voteDir/soft_max_freq"]?.toLongOrNull() != null && choices.isNotEmpty()) {
                list += TunableSpec("gpu.pvr.soft_max", "$voteDir/soft_max_freq", "Soft max freq",
                    ValueKind.FREQ, "PowerVR", staticChoices = choices, freqUnit = FreqUnit.HZ, order = 225,
                    isMax = true, pairId = "gpu.pvr.soft_min".takeIf { present["$voteDir/soft_min_freq"]?.toLongOrNull() != null })
            }
            if (present["$voteDir/soft_min_freq"]?.toLongOrNull() != null && choices.isNotEmpty()) {
                list += TunableSpec("gpu.pvr.soft_min", "$voteDir/soft_min_freq", "Soft min freq",
                    ValueKind.FREQ, "PowerVR", staticChoices = choices, freqUnit = FreqUnit.HZ, order = 225,
                    pairId = "gpu.pvr.soft_max".takeIf { present["$voteDir/soft_max_freq"]?.toLongOrNull() != null })
            }
            if (present["$pvrDir/capacity_headroom"]?.toLongOrNull() != null) {
                list += TunableSpec("gpu.pvr.capacity_headroom", "$pvrDir/capacity_headroom", "Capacity headroom",
                    ValueKind.INT, "PowerVR", order = 230)
            }
            if (present["$pvrDir/polling_interval"]?.toLongOrNull() != null) {
                list += TunableSpec("gpu.pvr.polling_interval", "$pvrDir/polling_interval", "Polling interval",
                    ValueKind.MS, "PowerVR", order = 231)
            }
            if (present["$pvrDir/device/apm_latency_ms"]?.toLongOrNull() != null) {
                list += TunableSpec("gpu.pvr.apm_latency", "$pvrDir/device/apm_latency_ms", "APM latency",
                    ValueKind.MS, "PowerVR", order = 232)
            }
            if (!present["$pvrDir/device/power_state/current"].isNullOrBlank()) {
                list += TunableSpec("gpu.pvr.power_state", "$pvrDir/device/power_state/current", "Power state",
                    ValueKind.TEXT, "PowerVR", readOnly = true, allowBoot = false, order = 233)
            }
        }
        if (n.maliControls.isNotEmpty()) list += ExynosGpu.maliSpecs(n.maliControls, choices, present)
        if (maliDir != null) {
            if (present["$maliDir/dvfs_period"]?.toLongOrNull() != null) {
                list += TunableSpec("gpu.mali.dvfs_period", "$maliDir/dvfs_period", "DVFS period",
                    ValueKind.MS, "Mali", order = 230)
            }
            if (present["$maliDir/capacity_headroom"]?.toLongOrNull() != null) {
                list += TunableSpec("gpu.mali.capacity_headroom", "$maliDir/capacity_headroom", "Capacity headroom",
                    ValueKind.INT, "Mali", order = 231)
            }
        }
        list
    }

    private fun kgslLimitHz(nodes: GpuNodes, path: String, raw: String?): Long? {
        val value = raw?.toLongOrNull() ?: return null
        val hz = when {
            path.endsWith("_pwrlevel") -> raw.toIntOrNull()?.let(nodes.kgslLevelsHz::getOrNull)
            path.endsWith("_mhz") -> nodes.availableRaw.singleOrNull { it / 1_000_000 == value } ?: value * 1_000_000
            else -> value
        }
        return hz?.takeIf { it > 0 }
    }

    private fun kgslLimitSpec(nodes: GpuNodes, spec: TunableSpec): TunableSpec {
        val path = spec.path
        val mhz = path.endsWith("_mhz")
        val indexed = path.endsWith("_pwrlevel")
        if (!mhz && !indexed) return spec
        val encoded = spec.staticChoices.mapNotNull { choice ->
            val hz = choice.toLong()
            val native = if (mhz) hz / 1_000_000 else nodes.kgslLevelsHz.indexOf(hz).toLong()
            if (native < 0 || kgslLimitHz(nodes, path, native.toString()) != hz) null else choice to native.toString()
        }.toMap()
        return spec.copy(staticChoices = encoded.keys.toList(), readOnly = encoded.isEmpty(), requiresWritablePath = true,
            note = if (mhz) "Thermal limits can still lower the GPU clock." else null,
            reader = Reader { kgslLimitHz(nodes, path, it.read(path))?.toString() },
            writer = Writer { io, _, value ->
                val native = encoded[value] ?: return@Writer WriteOutcome.Failed("GPU operating point is unavailable")
                if (path !in io.writable(listOf(path))) return@Writer WriteOutcome.Failed("GPU limit is read-only")
                when (val result = io.writeVerified(path, native) { io.read(path) }) {
                    is WriteOutcome.Applied -> WriteOutcome.Applied(value)
                    is WriteOutcome.Overridden -> WriteOutcome.Overridden(value,
                        kgslLimitHz(nodes, path, result.effective)?.toString() ?: result.effective)
                    else -> result
                }
            })
    }

    internal fun isKgslPopp(path: String): Boolean = path.endsWith("/kgsl-3d0/popp")

    internal suspend fun poppWritable(io: KernelIo, path: String): Boolean {
        // Modern KGSL exposes a deprecated, show-only attribute that always reports zero.
        // Older drivers have a real POPP store callback. Require both the attribute's write
        // bit and a source-verified callback symbol; root's access check alone is insufficient.
        val node = q(io.file(path).path)
        val symbols = q(io.file("/proc/kallsyms").path)
        val script = """
            case "$(stat -c %a $node 2>/dev/null)" in
                *[2367][0-7][0-7])
                    grep -q -E ' [tT] (kgsl_popp_store|popp_store)([.]|[[:space:]]|$)' $symbols
                    ;;
                *) false ;;
            esac
        """.trimIndent()
        return io.priv.isRoot && io.priv.run(script).ok
    }

    private val kgslControls = listOf(
        "idle_timer" to ValueKind.MS, "force_clk_on" to ValueKind.BOOL, "force_bus_on" to ValueKind.BOOL,
        "force_rail_on" to ValueKind.BOOL, "force_no_nap" to ValueKind.BOOL, "bus_split" to ValueKind.BOOL,
        "default_pwrlevel" to ValueKind.INT, "min_pwrlevel" to ValueKind.INT, "max_pwrlevel" to ValueKind.INT,
        "popp" to ValueKind.BOOL, "throttling" to ValueKind.BOOL,
    )
}
