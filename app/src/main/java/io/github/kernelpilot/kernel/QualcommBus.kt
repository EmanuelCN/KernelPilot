package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse
import kotlinx.serialization.Serializable

/** Decodes driver-native MiB/s votes. Exact OPPs account for the driver's integer rounding. */
@Serializable
data class BandwidthClock(val bytesPerCycle: Long, val oppsKhz: Map<Long, Long> = emptyMap()) {
    fun khz(native: Long): Long = oppsKhz[native] ?: native * 1_048_576 / bytesPerCycle / 1000
    fun native(khz: Long): Long = khz * 1000 * bytesPerCycle / 1_048_576
}

/** Qualcomm interconnect devfreq consumers and the newer aggregated DCVS votes. */
object QualcommBus {
    internal const val DCVS = "/sys/devices/system/cpu/bus_dcvs"
    private const val DEVFREQ = "/sys/class/devfreq"
    private val domainNames = listOf("DDR", "LLCC", "L3", "L3_1")
    private val domainAttrs = listOf("cur_freq", "available_frequencies", "hw_min_freq", "hw_max_freq",
        "boost_freq", "min_freq", "max_freq", "governor", "available_governors")
    private val voterAttrs = listOf("available_frequencies", "min_freq", "max_freq", "governor",
        "available_governors")

    @Serializable
    data class Domain(
        val name: String,
        val modern: Boolean,
        val frequencies: List<Long>,
        val minKhz: Long?,
        val maxKhz: Long?,
        val voters: List<Voter>,
        val hasMinLimit: Boolean = false,
        val hasMaxLimit: Boolean = false,
    ) {
        val dir get() = "$DCVS/$name"
        val id get() = name.lowercase(java.util.Locale.ROOT)
        val label get() = if (name == "L3_1") "Secondary L3" else name

        // A DCVS domain already aggregates votes in the driver. On legacy kernels use the
        // highest compatible peak vote across independent devfreq clients.
        val sources get() = if (modern) emptyList() else voters.filter { it.frequency }.ifEmpty {
            voters.filter { it.bandwidth }
        }
        val bandwidth get() = !modern && sources.firstOrNull()?.bandwidth == true && sources.none { it.frequency }
        val paths get() = if (modern) listOf("$dir/cur_freq") else sources.map { it.currentPath }
    }

    @Serializable
    data class Voter(
        val dir: String,
        val name: String,
        val kind: VoteKind,
        val clock: BandwidthClock? = null,
        val currentAttribute: String = "cur_freq",
    ) {
        val currentPath get() = "$dir/$currentAttribute"
        val frequency get() = kind == VoteKind.HZ || clock != null
        val bandwidth get() = kind == VoteKind.BANDWIDTH

        fun sample(raw: String?, asBandwidth: Boolean): Long? = raw?.toLongOrNull()?.takeIf { it > 0 }?.let {
            when {
                asBandwidth -> it
                kind == VoteKind.HZ -> it / 1000
                else -> clock?.khz(it)
            }
        }
    }

    @Serializable
    enum class VoteKind { HZ, BANDWIDTH, QOS_LEVEL }

    private val l3Voter = Regex("""(?:l3-(?:cpu\d*|cdsp)(?:-lat)?|(?:cpu\d+-cpu|cdsp-cdsp)-l3-lat(?:floor)?)""")
    private val ddrVoter = Regex("""(?:(?:min)?cpubw|gpubw|npubw|memlat-cpu\d+|[^/]+-ddr-(?:bw|lat|latfloor|qoslat|qoslatfloor))""")
    private val llccVoter = Regex("""(?:llccbw|[^/]+-llcc-(?:bw|lat|latfloor))""")

    private fun voterName(name: String) = name.substringAfterLast("qcom,").substringBefore('@')
    private val numberedDevfreq = Regex("devfreq[0-9]+")
    private val compatibleEntry = Regex("OF_COMPATIBLE_[0-9]+=.+")
    private val devbwCompat = setOf("qcom,devbw", "qcom,devbw-ddr", "qcom,devbw-llcc",
        "qcom,devfreq-icc", "qcom,devfreq-icc-ddr", "qcom,devfreq-icc-llcc")

    private fun oppScale(width: Long, ratesMhz: List<Long>): BandwidthClock {
        val scale = BandwidthClock(width)
        val ratesKhz = ratesMhz.map { it * 1000 }
        return scale.copy(oppsKhz = ratesKhz.associateBy(scale::native))
    }

    // Reference devbw/devfreq-icc OPPs from SDM845, SM8150, Atoll, Kona and Lahaina.
    // Older MSM8996/MSM8998 qcom,bw-tbl uses an eight-byte DDR vote instead.
    private val ddrClock = oppScale(4,
        listOf(200, 300, 451, 547, 681, 768, 1017, 1296, 1353, 1555, 1708, 1804, 2092, 2133, 2736, 3196))
    private val olderDdrClock = oppScale(8, listOf(100, 150, 200, 300, 412, 547, 681, 768, 1017, 1296, 1555, 1804))
    private val llccClock = oppScale(16, listOf(150, 200, 300, 403, 426, 466, 533, 600, 666, 700, 777, 806, 933, 1000))
    private val ddrPlatforms = setOf("qcom,sdm845", "qcom,sm8150", "qcom,atoll", "qcom,kona", "qcom,sm8250",
        "qcom,lahaina", "qcom,sm8350")
    private val olderDdrPlatforms = setOf("qcom,msm8996", "qcom,msm8998")

    private fun referenceClock(domain: String, rates: List<Long>, compat: Set<String>, platform: Set<String>): BandwidthClock? {
        if (rates.isEmpty() || compat.isNotEmpty() && compat.none { it in devbwCompat }) return null
        val scale = when {
            domain == "DDR" && platform.any { it in olderDdrPlatforms } -> olderDdrClock
            domain == "DDR" && platform.any { it in ddrPlatforms } -> ddrClock
            domain == "LLCC" && platform.any { it in ddrPlatforms } -> llccClock
            else -> null
        }
        // Confirm the running driver's table in native units before using a reference ratio.
        return scale?.takeIf { profile -> rates.all { it in profile.oppsKhz } }
    }

    private fun voterDomain(name: String) = when {
        l3Voter.matches(name) || name.endsWith("-l3-bw") -> "L3"
        ddrVoter.matches(name) -> "DDR"
        llccVoter.matches(name) -> "LLCC"
        else -> null
    }

    internal suspend fun discover(io: KernelIo, devices: List<String>): List<Domain> = io.batch {
        val names = io.readMany(devices.filter(numberedDevfreq::matches).map { "$DEVFREQ/$it/name" })
        val candidates = devices.mapNotNull { entry ->
            val name = voterName(names["$DEVFREQ/$entry/name"] ?: entry)
            voterDomain(name)?.let { it to Voter("$DEVFREQ/$entry", name, VoteKind.BANDWIDTH) }
        }
        val platform = if (candidates.isEmpty()) emptySet() else {
            io.deviceTreeCompatible("/sys/firmware/devicetree/base/compatible").ifEmpty {
                io.deviceTreeCompatible("/proc/device-tree/compatible")
            }
        }
        val sdm845 = "qcom,sdm845" in platform
        val paths = io.canonicalPaths(candidates.map { it.second.dir })
        val unique = candidates.sortedBy { (_, voter) ->
            paths[voter.dir]?.substringAfterLast('/') != voter.dir.substringAfterLast('/')
        }.distinctBy { (_, voter) -> paths[voter.dir] ?: voter.dir }
        val values = io.readMany(domainNames.flatMap { name ->
            listOf("cur_freq", "available_frequencies", "hw_min_freq", "hw_max_freq", "min_freq", "max_freq")
                .map { "$DCVS/$name/$it" }
        } + unique.flatMap { (_, voter) ->
            listOf("cur_freq", "target_freq", "available_frequencies", "device/uevent").map { "${voter.dir}/$it" }
        })
        val voters = unique.mapNotNull { (inferredDomain, voter) ->
            val dir = voter.dir
            val rates = table(values["$dir/available_frequencies"])
            val attr = if (values["$dir/cur_freq"]?.toLongOrNull() != null) "cur_freq" else "target_freq"
            if (values["$dir/$attr"]?.toLongOrNull() == null && rates.isEmpty()) return@mapNotNull null
            val compat = values["$dir/device/uevent"].orEmpty().lineSequence().filter(compatibleEntry::matches)
                .map { it.substringAfter('=') }.toSet()
            val domain = when {
                "qcom,devbw-ddr" in compat || "qcom,devfreq-icc-ddr" in compat -> "DDR"
                "qcom,devbw-llcc" in compat || "qcom,devfreq-icc-llcc" in compat -> "LLCC"
                // SDM845 names the paths by their source: CPU -> LLCC and LLCC -> DDR.
                sdm845 && voter.name == "cpubw" -> "LLCC"
                sdm845 && voter.name == "llccbw" -> "DDR"
                else -> inferredDomain
            }
            val kind = when {
                "qcom,devfreq-qoslat" in compat || voter.name.contains("-qoslat") -> VoteKind.QOS_LEVEL
                "qcom,devfreq-icc-l3" in compat || "qcom,devfreq-fw-voter" in compat ||
                    domain == "L3" && l3Voter.matches(voter.name) -> VoteKind.HZ
                else -> VoteKind.BANDWIDTH
            }
            val clock = when {
                "qcom,devfreq-icc-l3bw" in compat -> io.deviceTreeU32("$dir/device/of_node/qcom,bus-width")
                    ?.takeIf { it > 0 }?.let { BandwidthClock(it) }
                kind == VoteKind.BANDWIDTH -> referenceClock(domain, rates, compat, platform)
                else -> null
            }
            domain to voter.copy(kind = kind, clock = clock, currentAttribute = attr)
        }.groupBy({ it.first }, { it.second })
        domainNames.mapNotNull { name ->
            val dir = "$DCVS/$name"
            val table = table(values["$dir/available_frequencies"])
            val min = values["$dir/hw_min_freq"]?.toLongOrNull()?.takeIf { it > 0 }
            val max = values["$dir/hw_max_freq"]?.toLongOrNull()?.takeIf { it > 0 }
            val current = values["$dir/cur_freq"]?.toLongOrNull()
            val modern = (current ?: 0) > 0 || table.isNotEmpty() || min != null || max != null
            val clients = voters[name].orEmpty().let { clients ->
                val nativeClockOpps = clients.filter { it.kind == VoteKind.HZ }
                    .flatMap { table(values["${it.dir}/available_frequencies"]) }.distinct()
                if (name != "L3" || nativeClockOpps.isEmpty()) clients else clients.map { client ->
                    val clock = client.clock ?: return@map client
                    val opps = nativeClockOpps.map { it / 1000 }.groupBy(clock::native)
                        .mapNotNull { (native, rates) -> rates.distinct().singleOrNull()?.let { native to it } }.toMap()
                    client.copy(clock = clock.copy(oppsKhz = opps))
                }
            }
            if (!modern && clients.isEmpty()) return@mapNotNull null
            val domain = Domain(name, modern, table, min ?: table.firstOrNull(), max ?: table.lastOrNull(), clients,
                hasMinLimit = values["$dir/min_freq"]?.toLongOrNull() != null,
                hasMaxLimit = values["$dir/max_freq"]?.toLongOrNull() != null)
            if (modern) domain else {
                val steps = domain.sources.flatMap { voter ->
                    table(values["${voter.dir}/available_frequencies"]).mapNotNull { voter.sample(it.toString(), domain.bandwidth) }
                }.distinct().sorted()
                domain.copy(frequencies = steps, minKhz = steps.firstOrNull(), maxKhz = steps.lastOrNull())
            }
        }
    }

    private fun table(raw: String?) = Parse.longs(raw).filter { it > 0 }.distinct().sorted()

    private val bwmonDdr = Regex("""(?:[0-9a-f]+\.)?(?:qcom,)?bwmon-ddr""", RegexOption.IGNORE_CASE)
    private val bwmonLlcc = Regex("""(?:[0-9a-f]+\.)?(?:qcom,)?bwmon-llcc?""", RegexOption.IGNORE_CASE)
    private val memlat = mapOf(
        "ipm_ceil" to (1L..20_000_000L), "fe_stall_floor" to (0L..100L), "be_stall_floor" to (0L..100L),
        "freq_scale_pct" to (0L..1000L), "wb_pct_thres" to (0L..100L), "wb_filter_ipm" to (0L..50_000L),
        "freq_scale_ceil_mhz" to (0L..5000L), "freq_scale_floor_mhz" to (0L..5000L),
    )
    private val adaptive = listOf("adaptive_low_freq", "adaptive_high_freq", "adaptive_level_1")
    private val hysteresis = mapOf("hyst_trigger_count" to (0L..90L), "hist_memory" to (0L..90L), "hyst_length" to (0L..90L))
    private val legacyMemlat = mapOf("ratio_ceil" to (1L..50_000L), "stall_floor" to (0L..100L),
        "wb_pct_thres" to (0L..100L), "wb_filter_ratio" to (0L..50_000L))
    private val legacyBwmon = hysteresis + mapOf("guard_band_mbps" to (0L..2000L), "decay_rate" to (0L..100L),
        "io_percent" to (1L..400L), "bw_step" to (50L..1000L), "up_scale" to (0L..500L),
        "up_thres" to (1L..100L), "down_thres" to (0L..90L), "down_count" to (0L..90L),
        "idle_mbps" to (0L..2000L), "use_ab" to (0L..1L))

    internal suspend fun specs(io: KernelIo, domains: List<Domain>): List<TunableSpec> = io.batch {
        val modern = domains.filter { it.modern }
        val modernPatterns = modern.flatMap { domain ->
            val names = listOf("min_freq", "max_freq") + memlat.keys + hysteresis.keys
            names.map { "${domain.dir}/*/$it" }
        }
        val modernClients = io.scan(modernPatterns).filter { node ->
            val dir = node.path.substringBeforeLast('/')
            val name = dir.substringAfterLast('/')
            val attr = node.path.substringAfterLast('/')
            node.readable && when {
                bwmonDdr.matches(name) || bwmonLlcc.matches(name) -> attr !in memlat
                name.contains("memlat", ignoreCase = true) -> attr !in hysteresis
                else -> false
            }
        }.groupBy { it.path.substringBeforeLast('/') }
        val voters = domains.flatMap { it.voters }
        val values = io.readMany(modern.flatMap { domain ->
            domainAttrs.map { "${domain.dir}/$it" } + adaptive.map { "${domain.dir}/memlat/$it" }
        } + modernClients.values.flatten().map { it.path } + voters.flatMap { voter ->
            listOf(voter.currentPath) + voterAttrs.map { "${voter.dir}/$it" } +
                legacyMemlat.keys.map { "${voter.dir}/mem_latency/$it" } +
                legacyBwmon.keys.map { "${voter.dir}/bw_hwmon/$it" }
        } + listOf("$DCVS/memlat_settings/sample_ms", "$DCVS/memlat_settings/subsampling_enabled"))

        fun numeric(path: String, id: String, group: String, range: LongRange, kind: ValueKind = ValueKind.INT): TunableSpec? {
            if (values[path]?.toLongOrNull()?.takeIf { it in range } == null) return null
            return TunableSpec(id, path, tunableLabel(path.substringAfterLast('/')), kind, group,
                range = range, freqUnit = FreqUnit.KHZ, allowBoot = false,
                valueLabels = if (kind == ValueKind.FREQ && 0L in range) mapOf("0" to "0 kHz") else emptyMap())
        }

        fun limit(dir: String, attr: String, id: String, label: String, group: String, unit: FreqUnit,
            options: List<String> = emptyList(), pair: String? = null, readOnly: Boolean = false,
            voteKind: VoteKind = VoteKind.HZ, allowBoot: Boolean = false, clock: BandwidthClock? = null,
        ): TunableSpec? {
            val path = "$dir/$attr"
            val current = values[path]?.toLongOrNull() ?: return null
            val kind = when (voteKind) {
                VoteKind.HZ -> ValueKind.FREQ
                VoteKind.BANDWIDTH -> if (clock != null) ValueKind.FREQ else if (options.isEmpty()) ValueKind.INT else ValueKind.CHOICE
                else -> if (options.isEmpty()) ValueKind.INT else ValueKind.CHOICE
            }
            val labels = if (voteKind == VoteKind.BANDWIDTH && clock == null) (options + current.toString()).associateWith { "$it MiB/s" }
                else emptyMap()
            return TunableSpec(id, path, label, kind, group, staticChoices = options, valueLabels = labels,
                freqUnit = unit, bandwidthClock = clock, pairId = pair, isMax = attr == "max_freq", allowBoot = allowBoot,
                readOnly = readOnly || options.isEmpty())
        }

        fun governor(dir: String, id: String, group: String): TunableSpec? {
            val path = "$dir/governor"
            val choices = "$dir/available_governors"
            if (values[path].isNullOrBlank()) return null
            return TunableSpec(id, path, "Governor", ValueKind.CHOICE, group, choicesPath = choices,
                readOnly = Parse.words(values[choices]).isEmpty(), allowBoot = false)
        }

        return@batch buildList {
            if (modern.isNotEmpty()) {
                numeric("$DCVS/memlat_settings/sample_ms", "bus.memlat.sample_ms", "Memory latency", 4L..1000L, ValueKind.MS)?.let(::add)
                numeric("$DCVS/memlat_settings/subsampling_enabled", "bus.memlat.subsampling_enabled", "Memory latency",
                    0L..1L, ValueKind.BOOL)?.let(::add)
            }
            for (domain in domains) {
                val (id, dir, label) = Triple(domain.id, domain.dir, domain.label)
                val kHz = FreqUnit.KHZ
                if (domain.modern) {
                    val choices = domain.frequencies.map(Long::toString)
                    limit(dir, "cur_freq", "$id.current", "Aggregated frequency vote", label, kHz, readOnly = true)?.let(::add)
                    limit(dir, "hw_min_freq", "$id.hw_min", "Hardware minimum", label, kHz, readOnly = true)?.let(::add)
                    limit(dir, "hw_max_freq", "$id.hw_max", "Hardware maximum", label, kHz, readOnly = true)?.let(::add)
                    limit(dir, "min_freq", "$id.min", "Minimum frequency", label, kHz, choices, "$id.max", allowBoot = true)?.let(::add)
                    limit(dir, "max_freq", "$id.max", "Maximum frequency", label, kHz, choices, "$id.min", allowBoot = true)?.let(::add)
                    // The slow-path driver initializes a positive boost floor at probe and clamps
                    // writes to the hardware minimum. A zero value means it has no slow path.
                    if ((values["$dir/boost_freq"]?.toLongOrNull() ?: 0) > 0)
                        limit(dir, "boost_freq", "$id.boost", "$label boost floor", label, kHz, choices)?.let(::add)
                    governor(dir, "$id.gov", label)?.let(::add)
                    for (attr in adaptive) {
                        numeric("$dir/memlat/$attr", "$id.memlat.$attr", "$label memory latency",
                            0L..8_000_000L, ValueKind.FREQ)?.let(::add)
                    }
                    for ((clientDir, attrs) in modernClients.filterKeys { it.startsWith("$dir/") }) {
                        val client = clientDir.substringAfterLast('/')
                        val group = when {
                            bwmonDdr.matches(client) -> "CPU bandwidth monitor"
                            bwmonLlcc.matches(client) -> "$label bandwidth monitor"
                            else -> "$label · ${client.substringAfterLast(':')}"
                        }
                        val prefix = "$id.client.$client"
                        for (node in attrs.sortedBy { it.path }) {
                            val attr = node.path.substringAfterLast('/')
                            val range = memlat[attr] ?: hysteresis[attr]
                            if (range != null) {
                                numeric(node.path, "$prefix.$attr", group, range)?.let(::add)
                            } else {
                                val side = if (attr == "max_freq") "max" else "min"
                                val other = if (side == "max") "min" else "max"
                                val title = if (side == "max") "Maximum frequency vote" else "Minimum frequency vote"
                                limit(clientDir, attr, "$prefix.$side", title, group, kHz, choices, "$prefix.$other")?.let(::add)
                            }
                        }
                    }
                }
                for (voter in domain.voters) {
                    val client = voter.dir.substringAfterLast('/')
                    val prefix = "$id.voter.$client"
                    val group = "$label · ${voter.name}"
                    val choices = Parse.longs(values["${voter.dir}/available_frequencies"])
                        .filter { it >= 0 }.distinct().sorted().map(Long::toString)
                    fun canRestore(attr: String) = voter.frequency && values["${voter.dir}/$attr"] in choices
                    val title = when (voter.kind) {
                        VoteKind.HZ -> "frequency vote"
                        VoteKind.BANDWIDTH -> if (voter.frequency) "frequency vote" else "bandwidth vote"
                        VoteKind.QOS_LEVEL -> "latency QoS level"
                    }
                    limit(voter.dir, voter.currentAttribute, "$prefix.current", "Current $title", group, FreqUnit.HZ,
                        readOnly = true, voteKind = voter.kind, clock = voter.clock)?.let(::add)
                    limit(voter.dir, "min_freq", "$prefix.min", "Minimum $title", group, FreqUnit.HZ,
                        choices, "$prefix.max", voteKind = voter.kind, clock = voter.clock, allowBoot = canRestore("min_freq"))?.let(::add)
                    limit(voter.dir, "max_freq", "$prefix.max", "Maximum $title", group, FreqUnit.HZ,
                        choices, "$prefix.min", voteKind = voter.kind, clock = voter.clock, allowBoot = canRestore("max_freq"))?.let(::add)
                    governor(voter.dir, "$prefix.gov", group)?.let(::add)
                    for ((attr, range) in legacyMemlat)
                        numeric("${voter.dir}/mem_latency/$attr", "$prefix.memlat.$attr", group, range)?.let(::add)
                    for ((attr, range) in legacyBwmon)
                        numeric("${voter.dir}/bw_hwmon/$attr", "$prefix.bwmon.$attr", group, range)?.let(::add)
                }
            }
        }
    }
}
