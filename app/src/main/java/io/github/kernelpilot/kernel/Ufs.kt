package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse

/** Standard devfreq attributes attached to a UFS host controller. */
internal object Ufs {
    private const val DEVFREQ = "/sys/class/devfreq"
    private val entryName = Regex("[A-Za-z0-9][A-Za-z0-9.,_:-]*")
    private val hostName = Regex("(?:[a-z0-9]+[._-])?ufs(?:hc[di]?|[._-](?:hc|host))?")
    private val nonHostToken = Regex("(?:^|[.,:_-])(bw|icc|phy|ddr|lat|qos)(?:$|[.,:_-])", RegexOption.IGNORE_CASE)
    private val vendorUfsDriver = Regex(
        "ufs[-_](?:mediatek|mtk|exynos|qcom|google|sprd|unisoc|kirin|hisi|hisilicon|rockchip|tegra|renesas|ti|cdns|dwc|pci|pltfrm|platform|host)",
    )
    private val compatibleEntry = Regex("OF_COMPATIBLE_[0-9]+=.+")
    private val activeTransStat = Regex("""(?m)^\s*\*\s*(\d+)\s*:""")
    private val totalTransitions = Regex("""(?m)^\s*Total\s+transition\s*:\s*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val clkScaleControlCurrent = Regex("""(?m)^\s*current\s*:\s*(\d+)\b""", RegexOption.IGNORE_CASE)

    data class Host(
        val device: String,
        val dir: String,
        val identity: String,
        val clock: String?,
        val maxClock: String?,
        val minClock: String? = null,
        val targetClock: String? = null,
        val transStat: String? = null,
        val clkScaleEnable: String? = null,
        val clkScaleControl: String? = null,
        val hardwareMinKhz: Long? = null,
        val hardwareMaxKhz: Long? = null,
        val supportedKhz: List<Long> = emptyList(),
        val freqUnit: FreqUnit = FreqUnit.HZ,
    ) {
        val liveClockPaths: List<String>
            get() = listOfNotNull(clock, targetClock, transStat, clkScaleControl, clkScaleEnable, maxClock, minClock)
    }

    private fun isUfsDriver(name: String): Boolean {
        val n = name.trim().lowercase()
        if (n.isEmpty() || nonHostToken.containsMatchIn(n)) return false
        return hostName.matches(n) || n.startsWith("ufshcd-") || n.startsWith("ufshcd_") || vendorUfsDriver.matches(n)
    }

    private fun isUfsCompatible(value: String): Boolean {
        val v = value.trim().lowercase()
        if (v.isEmpty() || nonHostToken.containsMatchIn(v)) return false
        val vendor = v.substringBefore(',', "")
        val device = v.substringAfter(',', "")
        if (vendor == "jedec" && device.startsWith("ufs")) return true
        if (vendor == "cdns" && device.startsWith("ufshc")) return true
        return hostName.matches(device) ||
            device in setOf("tc-dwc-g210", "tc-dwc-g210-pltfrm") ||
            device.startsWith("g210-tc-") ||
            vendorUfsDriver.matches(device) ||
            (device.startsWith("ufshcd-") || device.startsWith("ufshcd_")) && device.getOrNull(7)?.isDigit() == true
    }

    private val platformDevfreqGlobs = listOf(
        "/sys/bus/platform/drivers/ufshcd*/*/devfreq/*/cur_freq",
        "/sys/devices/platform/*ufs*/devfreq/*/cur_freq",
        "/sys/devices/platform/soc/*ufs*/devfreq/*/cur_freq",
    )

    private val hostControllerMarkers = listOf(
        "clkscale_enable",
        "clkgate_enable",
        "auto_hibern8",
        "clkscale/clkscale_control",
        "device_descriptor/specification_version",
    )

    suspend fun discover(io: KernelIo): List<Host> = io.batch {
        val classPaths = io.list(DEVFREQ).filter(entryName::matches).map { "$DEVFREQ/$it" }
        val discovered = discoverFromPaths(io, classPaths)
        if (discovered.isNotEmpty()) return@batch discovered
        val fallbackDirs = io.scan(platformDevfreqGlobs)
            .map { it.path.substringBeforeLast('/') }
            .filter { entryName.matches(it.substringAfterLast('/')) }
            .distinct()
        if (fallbackDirs.isEmpty()) return@batch emptyList()
        discoverFromPaths(io, fallbackDirs)
    }

    private suspend fun discoverFromPaths(io: KernelIo, paths: List<String>): List<Host> {
        if (paths.isEmpty()) return emptyList()
        val canonical = io.canonicalPaths(paths + paths.map { "$it/device" })
        val unique = paths.sortedBy { canonical[it]?.substringAfterLast('/') != it.substringAfterLast('/') }
            .distinctBy { canonical[it] ?: it }
        val owners = unique.associateWith { path ->
            val realPath = canonical[path] ?: path
            canonical["$path/device"]?.takeUnless { it == "$realPath/device" }
                ?: realPath.takeIf { it.startsWith("/sys/devices/") }?.substringBeforeLast('/')
                    ?.takeIf { it.endsWith("/devfreq") }
                    ?.removeSuffix("/devfreq") ?: "$path/device"
        }
        val drivers = io.canonicalPaths(owners.values.distinct().map { "$it/driver" })
        val verified = owners.values.filterTo(mutableSetOf()) { owner ->
            drivers["$owner/driver"]?.substringAfterLast('/')?.let(::isUfsDriver) == true
        }
        val unknown = owners.values.toSet() - verified
        val uevents = io.readMany(unknown.map { "$it/uevent" }, bounded = true)
        unknown.filterTo(verified) { owner ->
            uevents["$owner/uevent"].orEmpty().lineSequence().any { line ->
                when {
                    line.startsWith("DRIVER=") -> isUfsDriver(line.substringAfter('='))
                    compatibleEntry.matches(line) -> isUfsCompatible(line.substringAfter('='))
                    else -> false
                }
            }
        }
        for (owner in unknown - verified) {
            if (io.deviceTreeCompatible("$owner/of_node/compatible").any(::isUfsCompatible)) {
                verified += owner
            }
        }
        val stillUnknown = (unknown - verified).filter { it.startsWith("/sys/devices/") && !nonHostToken.containsMatchIn(it.substringAfterLast('/')) }
        if (stillUnknown.isNotEmpty()) {
            val markers = io.readMany(stillUnknown.flatMap { owner -> hostControllerMarkers.map { "$owner/$it" } }, bounded = true)
            stillUnknown.filterTo(verified) { owner ->
                hostControllerMarkers.any { markers["$owner/$it"] != null }
            }
        }
        val hosts = unique.filter { owners.getValue(it) in verified }
        if (hosts.isEmpty()) return emptyList()
        val probePaths = hosts.flatMap { path ->
            val owner = owners.getValue(path)
            listOf(
                "$path/cur_freq",
                "$path/target_freq",
                "$path/max_freq",
                "$path/min_freq",
                "$path/available_frequencies",
                "$path/trans_stat",
                "$owner/clkscale_enable",
                "$owner/clkscale/clkscale_control",
            )
        }
        val readings = io.readMany(probePaths, bounded = true, classified = true)
        return hosts.map { path ->
            val owner = owners.getValue(path)
            val clock = "$path/cur_freq"
            val target = "$path/target_freq"
            val max = "$path/max_freq"
            val min = "$path/min_freq"
            val trans = "$path/trans_stat"
            val scaleEn = "$owner/clkscale_enable"
            val scaleCtrl = "$owner/clkscale/clkscale_control"
            val opps = Parse.longs(readings["$path/available_frequencies"]).filter { it > 0 }.distinct().sorted()
            val sampleRates = (opps + listOfNotNull(
                readings[max]?.toLongOrNull(),
                readings[min]?.toLongOrNull(),
                readings[clock]?.toLongOrNull(),
                readings[target]?.toLongOrNull(),
            )).filter { it > 0 }
            val unit = when {
                sampleRates.any { it >= 10_000_000L } -> FreqUnit.HZ
                sampleRates.any { it in 10_000L until 10_000_000L } -> FreqUnit.KHZ
                else -> FreqUnit.HZ
            }
            val supportedKhz = opps.mapNotNull { clockKhz(it.toString(), unit) }.distinct().sorted()
            val hardwareMinKhz = supportedKhz.firstOrNull()
            val hardwareMaxKhz = supportedKhz.lastOrNull()
            Host(
                device = path.substringAfterLast('/'),
                dir = path,
                identity = owner,
                clock = clock.takeIf { readings[it]?.toLongOrNull() != null },
                maxClock = max.takeIf { readings[it]?.toLongOrNull() != null },
                minClock = min.takeIf { readings[it]?.toLongOrNull() != null },
                targetClock = target.takeIf { readings[it]?.toLongOrNull() != null },
                transStat = trans.takeIf { readings[it] != null },
                clkScaleEnable = scaleEn.takeIf { readings[it] != null },
                clkScaleControl = scaleCtrl.takeIf { readings[it] != null },
                hardwareMinKhz = hardwareMinKhz,
                hardwareMaxKhz = hardwareMaxKhz,
                supportedKhz = supportedKhz,
                freqUnit = unit,
            )
        }.distinctBy { it.identity }
    }

    fun clockKhz(value: String?, unit: FreqUnit = FreqUnit.HZ): Long? {
        val raw = value?.trim()?.toLongOrNull() ?: return null
        return when (unit) {
            FreqUnit.KHZ -> when {
                raw >= 10_000_000L -> raw / 1_000
                raw > 0L -> raw
                else -> null
            }
            FreqUnit.HZ, FreqUnit.AUTO -> raw.takeIf { it >= 1_000L }?.div(1_000)
        }
    }

    fun maxClockKhz(host: Host, values: Map<String, String?>): Long? =
        clockKhz(values[host.maxClock], host.freqUnit) ?: host.hardwareMaxKhz

    fun minClockKhz(host: Host, values: Map<String, String?>): Long? =
        clockKhz(values[host.minClock], host.freqUnit) ?: host.hardwareMinKhz

    /**
     * Resolves the live UFS controller clock in kHz from devfreq attributes and host-controller
     * scaling state. Mainline Linux `ufshcd` registers devfreq without a `get_cur_freq` callback
     * and with `initial_freq = 0`, so `cur_freq` can stay 0 until the first devfreq transition or
     * when vendor power HALs (e.g. MediaTek `clkscale_control`) scale clocks outside devfreq.
     */
    fun currentClockKhz(host: Host, values: Map<String, String?>): Long? {
        clockKhz(values[host.clock], host.freqUnit)?.let { return it }
        clockKhz(values[host.targetClock], host.freqUnit)?.let { return it }
        values[host.transStat]?.let { stat ->
            activeTransStat.find(stat)?.groupValues?.get(1)?.let { active ->
                clockKhz(active, host.freqUnit)?.let { return it }
            }
        }
        values[host.clkScaleControl]?.let { ctrl ->
            when (clkScaleControlCurrent.find(ctrl)?.groupValues?.get(1)?.toIntOrNull()) {
                1, 3 -> minClockKhz(host, values)?.let { return it }
                2, 4 -> maxClockKhz(host, values)?.let { return it }
            }
        }
        val scaleEnabled = values[host.clkScaleEnable]?.trim()
        if (scaleEnabled == "0") {
            maxClockKhz(host, values)?.let { return it }
        }
        val rawCur = values[host.clock]?.trim()
        if (rawCur == "0") {
            val transitions = values[host.transStat]?.let { totalTransitions.find(it)?.groupValues?.get(1)?.toLongOrNull() }
            if ((scaleEnabled == "1" || scaleEnabled == null) && (transitions == null || transitions == 0L)) {
                maxClockKhz(host, values)?.let { return it }
            }
        }
        return null
    }

    suspend fun specs(io: KernelIo, hosts: List<Host>): List<TunableSpec> = io.batch {
        val attributes = listOf(
            "available_frequencies", "available_governors", "governor", "min_freq", "max_freq", "userspace/set_freq",
        )
        val paths = hosts.flatMap { host ->
            attributes.map { "${host.dir}/$it" } + host.liveClockPaths
        }.distinct()
        val readings = io.readMany(paths, bounded = true, classified = true)
        hosts.flatMap { host ->
            val dir = host.dir
            val id = "ufs:${host.identity}"
            val group = if (hosts.size == 1) "UFS" else "UFS (${host.device})"
            val frequencies = Parse.longs(readings["$dir/available_frequencies"])
                .filter { it > 0 }.distinct().sorted().map(Long::toString)
            val governors = Parse.words(readings["$dir/available_governors"]).filter(entryName::matches).distinct()
            val min = "$dir/min_freq"
            val max = "$dir/max_freq"
            val setFreq = "$dir/userspace/set_freq"
            val hasMin = frequencies.isNotEmpty() && readings[min]?.toLongOrNull()?.let { it >= 0 } == true
            val hasMax = frequencies.isNotEmpty() && readings[max]?.toLongOrNull()?.let { it >= 0 } == true
            val hasSetFreq = frequencies.isNotEmpty() && readings[setFreq]?.toLongOrNull()?.let { it >= 0 } == true
            val liveKhz = currentClockKhz(host, readings)
            buildList {
                if (liveKhz != null) {
                    val livePaths = host.liveClockPaths
                    add(TunableSpec(
                        "$id:current", host.clock ?: "$dir/cur_freq", "Current frequency", ValueKind.FREQ, group,
                        freqUnit = FreqUnit.KHZ, order = 449, readOnly = true, allowBoot = false,
                        readDependencies = livePaths,
                        reader = Reader { access ->
                            currentClockKhz(host, access.readMany(livePaths, bounded = true, classified = true))?.toString()
                        },
                    ))
                }
                if (governors.isNotEmpty() && readings["$dir/governor"]?.matches(entryName) == true) {
                    add(TunableSpec("$id:governor", "$dir/governor", "Governor", ValueKind.CHOICE, group,
                        staticChoices = governors, order = 450))
                }
                if (hasSetFreq) {
                    add(TunableSpec("$id:set_freq", setFreq, "Target frequency", ValueKind.FREQ, group,
                        staticChoices = frequencies, freqUnit = host.freqUnit, order = 450, allowBoot = false))
                }
                if (hasMin) add(TunableSpec("$id:min", min, "Min freq", ValueKind.FREQ, group,
                    staticChoices = frequencies, freqUnit = host.freqUnit, order = 451,
                    pairId = "$id:max".takeIf { hasMax }))
                if (hasMax) add(TunableSpec("$id:max", max, "Max freq", ValueKind.FREQ, group,
                    staticChoices = frequencies, freqUnit = host.freqUnit, order = 451,
                    pairId = "$id:min".takeIf { hasMin }, isMax = true))
            }
        }
    }
}
