package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse

/** Standard devfreq attributes attached to a UFS host controller. */
internal object Ufs {
    private const val DEVFREQ = "/sys/class/devfreq"
    private val entryName = Regex("[A-Za-z0-9][A-Za-z0-9.,_:-]*")
    private val hostName = Regex("(?:[a-z0-9]+[-_])?ufs(?:hc[di]?|[-_](?:hc|host))?")
    private val compatibleEntry = Regex("OF_COMPATIBLE_[0-9]+=.+")

    data class Host(val device: String, val dir: String, val identity: String, val clock: String?, val maxClock: String?)

    private fun isUfsDriver(name: String): Boolean =
        hostName.matches(name) || name.startsWith("ufshcd-") || name in setOf("ufs-mediatek", "ufs-exynos")

    private fun isUfsCompatible(value: String): Boolean {
        val device = value.substringAfter(',', "")
        return hostName.matches(device) || device in setOf("tc-dwc-g210", "tc-dwc-g210-pltfrm") ||
            device.startsWith("ufshcd-") && device.getOrNull(7)?.isDigit() == true
    }

    suspend fun discover(io: KernelIo): List<Host> = io.batch {
        val paths = io.list(DEVFREQ).filter(entryName::matches).map { "$DEVFREQ/$it" }
        if (paths.isEmpty()) return@batch emptyList()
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
        val compatible = io.readMany((unknown - verified).map { "$it/of_node/compatible" }, bounded = true)
        val hosts = unique.filter { path ->
            val owner = owners.getValue(path)
            owner in verified || compatible["$owner/of_node/compatible"]?.split('\u0000')?.any(::isUfsCompatible) == true
        }
        val clocks = io.readMany(hosts.flatMap { listOf("$it/cur_freq", "$it/max_freq") }, bounded = true, classified = true)
        hosts.map { path ->
            val owner = owners.getValue(path)
            val clock = "$path/cur_freq"
            val max = "$path/max_freq"
            Host(path.substringAfterLast('/'), path, owner,
                clock.takeIf { clocks[it]?.toLongOrNull() != null }, max.takeIf { clocks[it]?.toLongOrNull() != null })
        }.distinctBy { it.identity }
    }

    fun clockKhz(value: String?): Long? = value?.toLongOrNull()?.takeIf { it >= 1_000 }?.div(1_000)

    suspend fun specs(io: KernelIo, hosts: List<Host>): List<TunableSpec> = io.batch {
        val attributes = listOf("available_frequencies", "available_governors", "governor", "min_freq", "max_freq")
        val readings = io.readMany(hosts.flatMap { host -> attributes.map { "${host.dir}/$it" } },
            bounded = true, classified = true)
        hosts.flatMap { host ->
            val dir = host.dir
            val id = "ufs:${host.identity}"
            val group = if (hosts.size == 1) "UFS" else "UFS (${host.device})"
            val frequencies = Parse.longs(readings["$dir/available_frequencies"])
                .filter { it > 0 }.distinct().sorted().map(Long::toString)
            val governors = Parse.words(readings["$dir/available_governors"]).filter(entryName::matches).distinct()
            val min = "$dir/min_freq"
            val max = "$dir/max_freq"
            val hasMin = frequencies.isNotEmpty() && readings[min]?.toLongOrNull()?.let { it >= 0 } == true
            val hasMax = frequencies.isNotEmpty() && readings[max]?.toLongOrNull()?.let { it >= 0 } == true
            buildList {
                if (governors.isNotEmpty() && readings["$dir/governor"]?.matches(entryName) == true) {
                    add(TunableSpec("$id:governor", "$dir/governor", "Governor", ValueKind.CHOICE, group,
                        staticChoices = governors, order = 450))
                }
                if (hasMin) add(TunableSpec("$id:min", min, "Min freq", ValueKind.FREQ, group,
                    staticChoices = frequencies, freqUnit = FreqUnit.HZ, order = 451,
                    pairId = "$id:max".takeIf { hasMax }))
                if (hasMax) add(TunableSpec("$id:max", max, "Max freq", ValueKind.FREQ, group,
                    staticChoices = frequencies, freqUnit = FreqUnit.HZ, order = 451,
                    pairId = "$id:min".takeIf { hasMin }, isMax = true))
            }
        }
    }
}
