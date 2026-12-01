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

    private val governorAttrs = setOf(
        "rate_limit_us", "up_rate_limit_us", "down_rate_limit_us", "hispeed_load", "hispeed_freq",
        "pl", "rtg_boost_freq", "target_load_thresh", "target_load_shift", "boost", "adaptive_low_freq",
        "adaptive_high_freq", "above_hispeed_delay", "boostpulse_duration", "go_hispeed_load",
        "min_sample_time", "target_loads", "timer_rate", "timer_slack", "io_is_busy",
        "sampling_rate", "sampling_rate_min", "up_threshold", "down_threshold", "sampling_down_factor",
        "ignore_nice_load", "powersave_bias", "freq_step",
    )
    private val coreCtlAttrs = setOf(
        "min_cpus", "max_cpus", "busy_up_thres", "busy_down_thres", "offline_delay_ms", "task_thres",
        "enable", "not_preferred", "nr_prev_assist_thresh", "boost",
    )
    private val ioSchedAttrs = setOf(
        "fifo_batch", "front_merges", "read_expire", "write_expire", "writes_starved", "async_depth",
        "back_seek_max", "back_seek_penalty", "fifo_expire_async", "fifo_expire_sync", "slice_idle",
        "slice_idle_us", "low_latency", "max_budget", "timeout_sync", "strict_guarantees",
        "target_latency", "read_lat_nsec", "write_lat_nsec",
        "max_write_starvation", "tgroup_shallow_depth", "async_write_shallow_depth",
        "read_latency", "write_latency", "flush_latency", "discard_latency", "inflight",
        "wb_on_rqs", "wb_off_rqs", "wb_on_dirty_bytes", "wb_off_dirty_bytes",
        "wb_on_sync_write_bytes", "wb_off_sync_write_bytes", "wb_on_dirty_busy_written_bytes",
        "wb_on_dirty_busy_msecs", "wb_off_delay_msecs", "wb_triggered",
    )
    private val governorDir = Regex("/(?:schedutil|walt|interactive|ondemand|conservative)/[^/]+$")
    private val coreCtlDir = Regex("^/sys/devices/system/cpu/cpu[0-9]+/core_ctl/[^/]+$")
    internal val ioSchedTextPaths = ioSchedAttrs.map { "/sys/block/*/queue/iosched/$it" }
    private val ioSchedDir = Regex("^/sys/block/[^/]+/queue/iosched/[^/]+$")
    private val cpuOnline = Regex("^/sys/devices/system/cpu/cpu[0-9]+/online$")

    fun access(path: String, verifiedModulePaths: Set<String> = emptySet()): Access {
        val name = path.substringAfterLast('/')
        if (path in neverPaths || neverName(name) || name == "boostpulse" || name == "global_state" ||
            name == "uevent" || path.split('/').any { it == ".." || it == "." }) return Access.NEVER
        return when {
            path in verifiedModulePaths || cpuOnline.matches(path) -> Access.READ
            path.substringBeforeLast('/') == "/proc/sys/vm" -> Access.READ
            path.startsWith("/sys/devices/system/cpu/") && governorDir.containsMatchIn(path) && name in governorAttrs -> Access.READ
            coreCtlDir.matches(path) && name in coreCtlAttrs -> Access.READ
            ioSchedDir.matches(path) && name in ioSchedAttrs -> Access.READ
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
