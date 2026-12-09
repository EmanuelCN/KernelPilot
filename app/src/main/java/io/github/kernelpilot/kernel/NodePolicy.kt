package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo

/** Read policy for generic tunable discovery and public previews. */
object NodePolicy {
    enum class Access { READ, MANUAL, NEVER }

    internal const val KCOMPRESSD = "/proc/sys/vm/kcompressd"

    /** Action, dump and stream nodes: opening or reading them does work beyond formatting a value. */
    private val neverNames = setOf(
        "debug", "trace", "trace_pipe", "debug_pipe", "trigger", "reset", "dump", "dump_info", "help",
        "drop_caches", "compact_memory", "stat_refresh", "binning_test", "emi_clk_mem_test",
        "eem_force_sensing", "eem_pull_data", "eem_sn_sram", "eem_efuse", "eem_hrid",
    )
    private val neverPaths = setOf(
        "/sys/kernel/debug/sched/debug", // walks every task on every runqueue
        "/sys/module/cpufreq_bouncing/parameters/trace", // OPLUS: reading resets the statistics
        "/sys/module/cpufreq_bouncing/parameters/config", // OPLUS: show() can overrun its page
    )
    private fun neverName(name: String) = name in neverNames || "dump" in name || name.startsWith("trace") || name.endsWith("_pipe")

    private val waltTaskControls = setOf(
        "sched_task_read_pid", "sched_wake_up_idle", "sched_init_task_load", "sched_group_id",
        "sched_per_task_boost", "sched_per_task_boost_period_ms", "sched_low_latency", "sched_pipeline",
        "task_load_boost", "panic_on_walt_bug", "sched_enable_tp", "sched_user_hint",
    )
    fun allowsBoot(path: String): Boolean =
        path != KCOMPRESSD && access(path) != Access.NEVER && path.substringAfterLast('/').let { name ->
            name !in waltTaskControls && !name.endsWith("_pid") && !name.endsWith("_uid") &&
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

    fun access(path: String): Access {
        val name = path.substringAfterLast('/')
        if (path in neverPaths || neverName(name) || Sched.isBlockedParameter(path) || name == "boostpulse" || name == "global_state" ||
            name == "uevent" || path.split('/').any { it == ".." || it == "." }) return Access.NEVER
        val parent = path.substringBeforeLast('/')
        return when {
            path == KCOMPRESSD -> Access.MANUAL // The vendor read handler has rebooted devices.
            cpuOnline.matches(path) || Eem.isOffsetPath(path) -> Access.READ
            Sched.isWaltParameter(path) -> Access.READ
            parent == "/proc/sys/vm" -> Access.READ
            path.startsWith("/sys/devices/system/cpu/") && governorDir.containsMatchIn(path) && name in governorAttrs -> Access.READ
            coreCtlDir.matches(path) && name in coreCtlAttrs -> Access.READ
            ioSchedDir.matches(path) && name in ioSchedAttrs -> Access.READ
            else -> Access.MANUAL
        }
    }

    private val cpuGovernor = Regex("^/sys/devices/system/cpu/cpufreq/policy[0-9]+/scaling_governor$")
    private val blockRead = Regex("^/sys/block/([A-Za-z0-9_.-]+)/queue/(.+)$")

    /** The narrow public preview allowlist. Check the resolved path as well as the requested one. */
    internal fun prefetchReadable(path: String, canonical: String = path): Boolean {
        val block = blockRead.matchEntire(path)
        if (block != null) {
            val (device, attribute) = block.destructured
            if (device == "." || device == "..") return false
            if (canonical != path && !(canonical.startsWith("/sys/devices/") &&
                    canonical.endsWith("/$device/queue/$attribute"))) return false
            return Block.isStandardQueueAttribute(attribute) ||
                attribute.startsWith("iosched/") && access(path) == Access.READ
        }
        if (path != canonical) return false
        return cpuGovernor.matches(path) ||
            path.startsWith("/sys/devices/system/cpu/cpufreq/") && access(path) == Access.READ ||
            path.startsWith("/proc/sys/vm/") && access(path) == Access.READ
    }

    /** Read only known getters. Unknown controls remain visible as explicitly requested reads. */
    suspend fun values(io: KernelIo, nodes: List<KernelIo.Node>, extra: List<String> = emptyList(),
    ): Map<String, String?> =
        io.readMany(nodes.filter { it.readable && access(it.path) == Access.READ }.map { it.path } + extra,
            bounded = true, classified = true)

    fun deferred(io: KernelIo, node: KernelIo.Node) =
        access(node.path) == Access.MANUAL || io.guard.quarantined(node.path)
}
