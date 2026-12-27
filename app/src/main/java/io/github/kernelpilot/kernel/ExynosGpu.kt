package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Parse

/** Samsung's /sys/kernel/gpu, the Mali platform device and sgpu devfreq can coexist. */
internal object ExynosGpu {
    private const val SKI = "/sys/kernel/gpu"
    private const val DRM_BUSY = "/sys/class/drm/card0/device/gpu_busy_percent"
    private val deviceName = Regex("mali|sgpu|g3d", RegexOption.IGNORE_CASE)
    fun isGpuDevice(path: String) = deviceName.containsMatchIn(path)

    private val maliExtras = listOf("highspeed_clock", "highspeed_load", "highspeed_delay", "hint_max_freq", "hint_min_freq")
    private const val PLATFORM = "/sys/devices/platform"
    private val signatures = buildList {
        add("$SKI/gpu_clock")
        for (dir in listOf("/sys/class/misc/mali0/device", "/sys/devices/14ac0000.mali",
            "$PLATFORM/*mali", "$PLATFORM/*.sgpu")) {
            for (file in listOf("cur_freq", "clock", "scaling_cur_freq", "scaling_max_freq",
                "volt_table", "highspeed_*", "hint_*_freq")) add("$dir/$file")
        }
        // A direct probe still works when SELinux permits the attribute but not a platform listing.
        for (address in listOf("13900000", "17500000", "18500000")) add("$PLATFORM/$address.mali/highspeed_*")
    }
    private val withNested = signatures + buildList<String> {
        for (dir in listOf("$PLATFORM/*mali/devfreq/*", "$PLATFORM/*.sgpu/devfreq/*",
            "$PLATFORM/*/devfreq/*sgpu*", "$PLATFORM/*/devfreq/*mali*")) {
            add("$dir/cur_freq")
            add("$dir/available_frequencies")
        }
    }

    suspend fun discover(io: KernelIo, classDirs: List<String>, hasGed: suspend () -> Boolean): GpuNodes? {
        val classGpus = classDirs.filter(::isGpuDevice)
        val patterns = if (classGpus.isEmpty()) withNested else signatures
        val names = io.scan(patterns, limit = 48).map { it.path.substringBeforeLast('/') }.distinct()
        val samsung = SKI in names
        val devices = (classGpus + names.filter { it != SKI }).distinct()
        val xclipse = devices.any { it.contains("sgpu", true) }
        if (!samsung && (devices.isEmpty() || !xclipse && hasGed())) return null
        // Prefer the class alias to the same nested devfreq directory and avoid bus monitors.
        val selected = devices.filter { it.contains("sgpu", true) == xclipse && !it.contains("busmon", true) }
        val df = selected.filter { "/devfreq/" in it }.minByOrNull { it.contains("g3d", true) }
        val platform = selected.filterNot { "/devfreq/" in it }
        val candidates = (platform + listOfNotNull(df, df?.let { "$it/device" })).distinct().take(6)
        val aliases = if (platform.isNotEmpty() && candidates.size > 1) io.canonicalPaths(candidates) else emptyMap()
        val dirs = candidates.distinctBy { aliases[it] ?: it }
        val clocks = buildList {
            if (samsung) add("$SKI/gpu_clock")
            dirs.forEach { add("$it/cur_freq"); add("$it/clock"); add("$it/scaling_cur_freq") }
            if (df != null) { add("$df/target_freq"); add("$df/trans_stat") }
        }
        val loads = buildList {
            add("$SKI/gpu_busy")
            for (dir in dirs) {
                add("$dir/utilization")
                add("$dir/load")
                if (xclipse) add("$dir/interface/current_utilization")
            }
        }
        val pairs = dirs.map { "$it/busy_time" to "$it/total_time" }
        val tables = buildList {
            if (samsung) add("$SKI/gpu_freq_table")
            dirs.forEach { add("$it/available_frequencies"); add("$it/volt_table"); add("$it/dvfs_table") }
        }
        fun limits(side: String) = buildList {
            if (xclipse && df != null) add("$df/interface/${side}_freq")
            if (samsung) add("$SKI/gpu_${side}_clock")
            for (dir in dirs) {
                add("$dir/scaling_${side}_freq")
                add("$dir/${side}_freq")
                add("$dir/${side}_clock")
            }
        }
        val maximum = limits("max")
        val minimum = limits("min")
        val governors = buildList {
            if (samsung) add("$SKI/gpu_governor")
            for (dir in dirs) {
                if (xclipse) add("$dir/interface/governor")
                add("$dir/governor")
                add("$dir/dvfs_governor")
            }
        }
        val extras = if (xclipse) emptyList() else dirs.flatMap { d -> maliExtras.map { "$d/$it" } }
        val loadPaths = loads + pairs.flatMap { listOf(it.first, it.second) } + listOfNotNull(DRM_BUSY.takeIf { xclipse })
        val values = io.readMany(clocks + loadPaths + tables + maximum + minimum + governors + extras, classified = true)
        val readableClocks = clocks.filter { values[it] != null }
        val rates = readableClocks.filterNot { it.endsWith("/target_freq") || it.endsWith("/trans_stat") }
            .ifEmpty { readableClocks }
        val utilization = buildList {
            addAll(loads.filter { values[it] != null })
            for ((busy, total) in pairs) {
                if (values[busy] != null && values[total] != null) { add(busy); add(total) }
            }
            if (xclipse && values[DRM_BUSY] != null) add(DRM_BUSY)
        }
        val table = tables.firstOrNull { values[it] != null && frequencies(it, values[it]).isNotEmpty() }
        val controls = extras.filter { values[it]?.toLongOrNull() != null }.distinctBy { it.substringAfterLast('/') }
        if (rates.isEmpty() && utilization.isEmpty() && table == null && controls.isEmpty() &&
            (maximum + minimum + governors).none { values[it] != null }) return null

        val pixel = platform.firstOrNull { !samsung && !xclipse && controls.none { path -> "/highspeed_" in path } &&
            values["$it/scaling_max_freq"] != null && values["$it/available_frequencies"] != null }
        val adapter = when {
            xclipse -> GpuAdapter.XCLIPSE
            samsung -> GpuAdapter.EXYNOS
            pixel != null -> GpuAdapter.PIXEL_MALI
            else -> GpuAdapter.MALI
        }
        val writable = io.writable((maximum + minimum + governors).filter { values[it] != null })
        fun control(paths: List<String>) = paths.firstOrNull { it in writable }
            ?: paths.firstOrNull { values[it] != null }
        val governor = control(governors)
        val options = when (governor) {
            null -> null
            "$SKI/gpu_governor" -> "$SKI/gpu_available_governor"
            else -> governor.substringBeforeLast('/') + "/available_governors"
        }
        fun issue(paths: List<String>) = paths.mapNotNull(io::readIssue).firstOrNull { it == ReadIssue.PERMISSION }
        val name = (df ?: platform.firstOrNull())?.substringAfterLast('/') ?: "gpu"
        return GpuNodes(
            adapter, if (name == "device") "mali0" else name,
            curFreq = rates.firstOrNull(), frequencyFallbacks = rates.drop(1),
            maxLimit = control(maximum), minLimit = control(minimum), available = table,
            busy = utilization.firstOrNull(), busyFallbacks = utilization.drop(1), busyFormat = BusyFormat.PERCENT,
            governor = governor, governors = options?.takeIf { io.read(it) != null }, extraDir = pixel,
            maliControls = controls,
            frequencyIssue = issue(clocks), utilizationIssue = issue(loadPaths),
        )
    }

    private val voltageRow = Regex("""(\d+)\s+\d+""")
    fun frequencies(path: String?, raw: String?): List<Long> {
        val rates = when {
            path?.endsWith("/volt_table") == true -> raw.orEmpty().lines().mapNotNull {
                voltageRow.matchEntire(it.trim())?.groupValues?.get(1)?.toLongOrNull()
            }
            // Samsung's plain DVFS table is one line. Formatted reports can also contain voltages.
            path?.endsWith("/dvfs_table") == true && '\n' in raw.orEmpty().trim() -> emptyList()
            else -> Parse.longs(raw)
        }
        return rates.filter { it > 0 }.distinct().sorted()
    }

    /** A device table in kHz can feed a devfreq limit in Hz, or a legacy Mali control in MHz. */
    fun nativeChoices(choices: List<String>, current: String?): List<String> {
        if (current in choices) return choices
        val sample = current?.toLongOrNull()?.takeIf { it > 0 && it != Int.MAX_VALUE.toLong() } ?: return choices
        return choices.mapNotNull {
            val khz = freqToKhz(it.toLong())
            when {
                sample >= 10_000_000 -> khz * 1000
                sample >= 10_000 -> khz
                khz % 1000L == 0L -> khz / 1000
                else -> null
            }?.toString()
        }
    }

    fun maliSpecs(paths: List<String>, choices: List<String>, values: Map<String, String?>) = buildList {
        for (path in paths) {
            val name = path.substringAfterLast('/')
            val value = values[path]?.toLongOrNull() ?: continue
            val id = "gpu.mali.$name"
            when (name) {
                "highspeed_load" -> add(TunableSpec(id, path, "High-speed load (%)", ValueKind.INT, "Mali",
                    range = 0L..100L, order = 230))
                // Exynos gpu_dvfs_governor.c increments delay_count once per governor sample.
                "highspeed_delay" -> add(TunableSpec(id, path, "High-speed delay (samples)", ValueKind.INT, "Mali",
                    range = 0L..5L, order = 230))
                else -> {
                    val highspeed = name == "highspeed_clock"
                    val max = name == "hint_max_freq"
                    val partner = if (max) "hint_min_freq" else "hint_max_freq"
                    val options = nativeChoices(choices, value.toString())
                    val label = if (highspeed) "High-speed clock" else if (max) "Max frequency hint" else "Min frequency hint"
                    add(TunableSpec(id, path, label, ValueKind.FREQ, "Mali", staticChoices = options, order = 230,
                        isMax = max, pairId = "gpu.mali.$partner".takeIf { !highspeed && paths.any { it.endsWith("/$partner") } },
                        readOnly = options.isEmpty()))
                }
            }
        }
    }

    // Unlike /sys/kernel/gpu/gpu_governor, the legacy multi-line dvfs_governor expects an index.
    private const val CURRENT = "[Current Governor] "
    fun governor(spec: TunableSpec, raw: String?): TunableSpec {
        if (raw == null || '\n' !in raw) return spec
        val options = Parse.words(raw.substringBefore(CURRENT))
        fun current(text: String?) = text?.substringAfter(CURRENT, "")?.trim()?.takeIf { it in options }
        if (current(raw) == null || options.distinct() != options) return spec.copy(readOnly = true)
        return spec.copy(choicesPath = null, staticChoices = options, requiresWritablePath = true,
            reader = Reader { current(it.read(spec.path)) },
            writer = Writer { io, _, name ->
                val index = options.indexOf(name)
                if (index < 0 || Parse.words(io.read(spec.path)?.substringBefore(CURRENT)) != options)
                    return@Writer WriteOutcome.Failed("GPU governors changed")
                val input = index.toString()
                when (val result = io.writeVerified(spec.path, input) {
                    current(io.read(spec.path))?.let { options.indexOf(it).toString() }
                }) {
                    is WriteOutcome.Applied -> WriteOutcome.Applied(name)
                    is WriteOutcome.Overridden -> WriteOutcome.Overridden(name,
                        result.effective?.toIntOrNull()?.let(options::getOrNull))
                    else -> result
                }
            })
    }
}
