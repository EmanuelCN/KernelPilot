package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo

/**
 * What KernelPilot may do with a dynamically discovered kernel node without the user asking.
 *
 * A procfs, sysfs or debugfs read runs the driver's handler, which may take locks, sleep, walk
 * every task or change state. Discovery therefore classifies nodes from metadata before any read:
 * - [Access.READ]: the handler is source-verified to only format a value (sysctl proc handlers,
 *   for example cpufreq, block, cgroup and known sysctl attributes).
 * - [Access.MANUAL]: listed, but its value is read only when the user asks (unknown vendor
 *   callbacks such as module parameters with custom getters).
 * - [Access.NEVER]: reading has side effects or unbounded output.
 *
 * See docs/SCHEDULER_SAFETY.md for the sources behind each rule.
 */
object NodePolicy {
    enum class Access { READ, MANUAL, NEVER }

    /** Action, dump and stream nodes: opening or reading them does work beyond formatting a value. */
    private val neverNames = setOf(
        "debug", "trace", "trace_pipe", "debug_pipe", "trigger", "reset", "dump", "dump_info", "help",
        "drop_caches", "compact_memory", "stat_refresh", "binning_test", "emi_clk_mem_test",
    )
    private val neverPaths = setOf(
        "/sys/kernel/debug/sched/debug", // walks every task on every runqueue
        "/sys/module/cpufreq_bouncing/parameters/trace", // OPLUS: reading resets the statistics
        "/sys/module/cpufreq_bouncing/parameters/config", // OPLUS: show() can overrun its page
    )
    private fun neverName(name: String) = name in neverNames || "dump" in name || name.startsWith("trace") || name.endsWith("_pipe")

    fun allowsBoot(path: String): Boolean =
        access(path) != Access.NEVER && path.substringAfterLast('/').let { name ->
            !name.endsWith("_pid") && !name.endsWith("_uid") &&
                name != "stats" && !name.startsWith("stats_") && !name.endsWith("_stats")
        }

    fun access(path: String, verifiedModulePaths: Set<String> = emptySet()): Access {
        val name = path.substringAfterLast('/')
        if (path in neverPaths || neverName(name) || name == "boostpulse" || name == "global_state" ||
            name == "uevent" || path.split('/').any { it == ".." || it == "." }) return Access.NEVER
        return when {
            path in verifiedModulePaths -> Access.READ
            else -> Access.MANUAL
        }
    }

    /** Read only known getters. Unknown controls remain visible as explicitly requested reads. */
    suspend fun values(io: KernelIo, nodes: List<KernelIo.Node>, extra: List<String> = emptyList(),
        verifiedModulePaths: Set<String> = emptySet(),
    ): Map<String, String?> =
        io.readMany(nodes.filter { it.readable && access(it.path, verifiedModulePaths) == Access.READ }.map { it.path } + extra,
            bounded = true, classified = true, verifiedModulePaths = verifiedModulePaths)

    fun deferred(io: KernelIo, node: KernelIo.Node, verifiedModulePaths: Set<String> = emptySet()) =
        access(node.path, verifiedModulePaths) == Access.MANUAL || io.guard.quarantined(node.path)
}
