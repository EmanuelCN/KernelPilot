package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Parse
import kotlinx.serialization.Serializable

@Serializable
data class CpuCluster(
    val index: Int,
    val name: String,
    /** cpufreq directory used for reads and writes (policyN on 4.x+, cpuN/cpufreq on legacy kernels). */
    val dir: String,
    /** Stable key used in semantic ids ("policy4" or "cpu4"). */
    val key: String,
    val cpus: List<Int>,
    val maxKhz: Long?,
    val minKhz: Long?,
    val frequencies: List<Long>,
)

@Serializable
data class CpuTopology(val possible: List<Int>, val clusters: List<CpuCluster>) {
    fun clusterOf(cpu: Int) = clusters.firstOrNull { cpu in it.cpus }
    val hasFreq get() = clusters.isNotEmpty()
}

/**
 * CPU discovery for cpufreq on Linux 3.x - 6.x:
 * - Modern: /sys/devices/system/cpu/cpufreq/policyN with related_cpus (policy dirs exist since ~4.3).
 * - Legacy: per-CPU cpuN/cpufreq dirs; offline CPUs have no cpufreq dir, so clusters are
 *   grouped by related_cpus of online CPUs, then by topology siblings for the rest.
 */
object Cpu {
    const val BASE = "/sys/devices/system/cpu"

    suspend fun topology(io: KernelIo): CpuTopology = io.batch {
        // Batch the topology nodes, avoiding a read of every driver-specific policy file.
        val policiesPath = "$BASE/cpufreq/policy*"
        val fields = listOf("related_cpus", "affected_cpus", "cpuinfo_max_freq", "cpuinfo_min_freq",
            "scaling_cur_freq", "scaling_available_frequencies", "stats/time_in_state")
        val pre = io.readGlob(listOf("$BASE/possible") + fields.map { "$policiesPath/$it" })
        val possible = Parse.cpuList(io.read("$BASE/possible")).ifEmpty {
            io.list(BASE).mapNotNull { Regex("^cpu(\\d+)$").find(it)?.groupValues?.get(1)?.toInt() }.sorted()
        }
        val raw = ArrayList<Triple<String, String, List<Int>>>() // dir, key, cpus
        val policies = pre.keys.mapNotNull { Regex("/cpufreq/(policy\\d+)/").find(it)?.groupValues?.get(1) }.distinct()
            .sortedBy { it.removePrefix("policy").toInt() }
        if (policies.isNotEmpty()) {
            val rel = io.readMany(policies.flatMap { listOf("$BASE/cpufreq/$it/related_cpus", "$BASE/cpufreq/$it/affected_cpus") })
            for (p in policies) {
                val cpus = Parse.cpuList(rel["$BASE/cpufreq/$p/related_cpus"]).ifEmpty { Parse.cpuList(rel["$BASE/cpufreq/$p/affected_cpus"]) }
                    .ifEmpty { listOf(p.removePrefix("policy").toInt()) }
                raw += Triple("$BASE/cpufreq/$p", p, cpus)
            }
        } else {
            val rel = io.readMany(possible.flatMap { listOf("$BASE/cpu$it/cpufreq/related_cpus", "$BASE/cpu$it/cpufreq/scaling_cur_freq") })
            val assigned = HashSet<Int>()
            for (c in possible) {
                if (c in assigned) continue
                val related = Parse.cpuList(rel["$BASE/cpu$c/cpufreq/related_cpus"])
                val hasFreq = rel["$BASE/cpu$c/cpufreq/related_cpus"] != null || rel["$BASE/cpu$c/cpufreq/scaling_cur_freq"] != null
                if (!hasFreq) continue
                val group = related.ifEmpty { listOf(c) }
                raw += Triple("$BASE/cpu$c/cpufreq", "cpu$c", group)
                assigned += group
            }
            // Offline CPUs without a cpufreq dir: attach to a cluster that shares topology siblings.
            val missing = possible - raw.flatMap { it.third }.toSet()
            if (missing.isNotEmpty() && raw.isNotEmpty()) {
                val sib = io.readMany(missing.map { "$BASE/cpu$it/topology/core_siblings_list" })
                missing.forEach { c ->
                    val siblings = Parse.cpuList(sib["$BASE/cpu$c/topology/core_siblings_list"])
                    val idx = raw.indexOfFirst { r -> r.third.any { it in siblings } }
                    if (idx >= 0) raw[idx] = raw[idx].copy(third = (raw[idx].third + c).distinct().sorted())
                }
            }
        }
        val info = io.readMany(raw.flatMap { (d, _, _) ->
            listOf("$d/cpuinfo_max_freq", "$d/cpuinfo_min_freq", "$d/scaling_available_frequencies", "$d/stats/time_in_state")
        })
        val sorted = raw.map { (dir, key, cpus) ->
            val avail = (Parse.longs(info["$dir/scaling_available_frequencies"]) + Parse.timeInState(info["$dir/stats/time_in_state"]).map { it.first })
                .filter { it > 0 }.distinct().sorted()
            Pair(Triple(dir, key, cpus), Triple(info["$dir/cpuinfo_max_freq"]?.toLongOrNull(), info["$dir/cpuinfo_min_freq"]?.toLongOrNull(), avail))
        }.sortedWith(compareBy({ it.second.first ?: 0L }, { it.first.third.firstOrNull() ?: 0 }))
        val names = tierNames(sorted.map { it.second.first })
        val clusters = sorted.mapIndexed { i, (a, b) ->
            CpuCluster(i, names[i], a.first, a.second, a.third, b.first, b.second, b.third)
        }.sortedBy { it.cpus.firstOrNull() ?: 0 }
        CpuTopology(possible, clusters)
    }

    /**
     * Names clusters by performance tier (distinct max frequency, ascending). Clusters sharing a
     * tier get a number; if every cluster is in one tier (or frequencies are unknown) they are
     * simply numbered, so identical policies are never called "Little" and "Prime".
     */
    fun tierNames(maxFreqs: List<Long?>): List<String> {
        val tiers = maxFreqs.map { it ?: 0L }.distinct().sorted()
        if (tiers.size == 1) return if (maxFreqs.size == 1) listOf("CPU") else maxFreqs.indices.map { "Cluster ${it + 1}" }
        val tierLabel = clusterNames(tiers.size)
        val seen = HashMap<Long, Int>()
        return maxFreqs.map { f ->
            val t = tiers.indexOf(f ?: 0L)
            val same = maxFreqs.count { (it ?: 0L) == (f ?: 0L) }
            val k = seen.merge(f ?: 0L, 1, Int::plus)!!
            if (same > 1) "${tierLabel[t]} $k" else tierLabel[t]
        }
    }

    fun clusterNames(n: Int): List<String> = when (n) {
        0 -> emptyList()
        1 -> listOf("CPU")
        2 -> listOf("Little", "Big")
        3 -> listOf("Little", "Big", "Prime")
        4 -> listOf("Little", "Mid", "Big", "Prime")
        else -> (0 until n).map { "Cluster ${it + 1}" }
    }

    fun clusterGroup(c: CpuCluster): String =
        if (c.name.startsWith("Cluster") || c.name == "CPU") c.name else "${c.name} cluster"

    fun freqSpecs(c: CpuCluster): List<TunableSpec> {
        val maxId = "cpu.${c.key}.max"; val minId = "cpu.${c.key}.min"
        val group = clusterGroup(c)
        val range = if (c.frequencies.isEmpty() && c.minKhz != null && c.maxKhz != null) c.minKhz..c.maxKhz else null
        val choices = c.frequencies.map { it.toString() }
        return listOf(
            TunableSpec(maxId, "${c.dir}/scaling_max_freq", "Maximum CPU frequency", ValueKind.FREQ, group,
                staticChoices = choices, range = range, order = 120, pairId = minId, isMax = true, freqUnit = FreqUnit.KHZ),
            TunableSpec(minId, "${c.dir}/scaling_min_freq", "Minimum CPU frequency", ValueKind.FREQ, group,
                staticChoices = choices, range = range, order = 120, pairId = maxId, freqUnit = FreqUnit.KHZ),
            TunableSpec("cpu.${c.key}.gov", "${c.dir}/scaling_governor", "CPU governor", ValueKind.CHOICE, group,
                choicesPath = "${c.dir}/scaling_available_governors", order = 100),
        )
    }

    /**
     * Tunables of the cluster's current governor: per-policy dir first, then the global one (old
     * interactive/ondemand). Both candidate dirs are read in one round trip.
     */
    suspend fun governorSpecs(io: KernelIo, c: CpuCluster): List<TunableSpec> {
        val gov = io.read("${c.dir}/scaling_governor")?.trim()?.takeIf { it.matches(governorName) } ?: return emptyList()
        val paths = listOf("${c.dir}/$gov", "$BASE/cpufreq/$gov")
        val all = io.scan(paths.map { "$it/*" })
        val dir = paths.firstOrNull { d -> all.any { it.path.startsWith("$d/") } } ?: return emptyList()
        val nodes = all.filter { it.path.startsWith("$dir/") && NodePolicy.access(it.path) != NodePolicy.Access.NEVER }
        val values = io.readMany(nodes.filter { it.readable }.map { it.path }, bounded = true, classified = true)
        val freqs = c.frequencies.map { it.toString() }
        return nodes.mapNotNull { node ->
            val path = node.path
            val deferred = io.guard.quarantined(path)
            val raw = values[path]
            if (!deferred && raw == null) return@mapNotNull null
            val name = path.substringAfterLast('/')
            val kind = when {
                name.endsWith("_freq") && raw?.toLongOrNull() != null && freqs.isNotEmpty() -> ValueKind.FREQ
                raw?.toLongOrNull() != null -> ValueKind.INT
                else -> ValueKind.TEXT
            }
            TunableSpec("cpu.${c.key}.gov.$gov.$name", path, tunableLabel(name), kind, "$gov (${c.name})",
                staticChoices = if (kind == ValueKind.FREQ) freqs else emptyList(), order = 110, freqUnit = FreqUnit.KHZ,
                deferred = deferred, readOnly = !node.writable && io.priv.isRoot)
        }
    }

    private val governorName = Regex("[A-Za-z0-9_-]+")

    /** The online mask also describes CPUs without an individual hotplug control. */
    suspend fun onlineStates(io: KernelIo, cpus: List<Int>): Map<Int, Boolean> {
        if (cpus.isEmpty()) return emptyMap()
        val online = Parse.cpuList(io.read("$BASE/online")).toHashSet()
        if (online.isNotEmpty()) return cpus.associateWith { it in online }

        val values = io.readMany(cpus.map(::onlinePath) + "/proc/stat")
        val procCpus = Parse.procStat(values["/proc/stat"]).keys - "cpu"
        return buildMap {
            for (cpu in cpus) {
                val state = when (values[onlinePath(cpu)]) {
                    "0" -> false
                    "1" -> true
                    else -> if (procCpus.isNotEmpty()) "cpu$cpu" in procCpus else null
                }
                if (state != null) put(cpu, state)
            }
        }
    }

    /** CPU hotplug nodes. CPUs without an `online` node (often cpu0) cannot be offlined. */
    suspend fun hotplugSpecs(io: KernelIo, topo: CpuTopology): List<TunableSpec> {
        val present = io.readMany(topo.possible.map { "$BASE/cpu$it/online" })
        return topo.possible.filter { present["$BASE/cpu$it/online"] != null }.map { cpu ->
            TunableSpec("cpu.$cpu.online", "$BASE/cpu$cpu/online", "CPU $cpu", ValueKind.BOOL, "Core control",
                order = 150, note = topo.clusterOf(cpu)?.name,
                writer = Writer { kernel, _, value ->
                    kernel.writeCpuOnline(cpu, when (value) {
                        "Y" -> "1"
                        "N" -> "0"
                        else -> value
                    })
                })
        }
    }

    /** Governor ids embed the governor name, so a governor change means rediscovery. */
    fun governorDependencies(c: CpuCluster) = listOf("${c.dir}/scaling_governor")

    /** Qualcomm core_ctl (msm 4.x/5.x, walt): per-cluster dir under the first CPU of the cluster. One round trip for all clusters. */
    suspend fun coreCtlSpecs(io: KernelIo, topo: CpuTopology): List<TunableSpec> {
        val dirs = topo.clusters.mapNotNull { c -> c.cpus.firstOrNull()?.let { c to "$BASE/cpu$it/core_ctl" } }
        val nodes = io.scan(dirs.map { (_, dir) -> "$dir/*" })
        val values = NodePolicy.values(io, nodes, topo.possible.map(::onlinePath))
        return dirs.flatMap { (c, dir) -> nodes.mapNotNull { node ->
            if (!node.path.startsWith("$dir/") || NodePolicy.access(node.path) == NodePolicy.Access.NEVER) return@mapNotNull null
            val deferred = NodePolicy.deferred(io, node)
            val raw = values[node.path]?.takeUnless { '\n' in it }
            if (!deferred && raw == null) return@mapNotNull null
            val name = node.path.substringAfterLast('/')
            TunableSpec("corectl.${c.key}.$name", node.path, name, if (raw?.toLongOrNull() != null) ValueKind.INT else ValueKind.TEXT,
                "core_ctl (${c.name})", order = 160, deferred = deferred, readOnly = !node.writable && io.priv.isRoot)
        } }
    }

    /** Current frequency node of one core. Absent while the core is offline. */
    fun curFreqPath(cpu: Int) = "$BASE/cpu$cpu/cpufreq/scaling_cur_freq"
    fun onlinePath(cpu: Int) = "$BASE/cpu$cpu/online"
}
