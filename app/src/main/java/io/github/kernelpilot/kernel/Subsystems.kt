package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.core.shell.ShellResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Block devices (Documentation/ABI/stable/sysfs-block). Single-queue schedulers (cfq, deadline,
 * noop, bfq on 3.x/4.x) and blk-mq ones (mq-deadline, kyber, bfq, none, vendor ssg on 5.x+) use
 * the same bracketed `queue/scheduler` node, so one spec covers both generations.
 */
object Block {
    suspend fun devices(io: KernelIo, hidden: Boolean = false): List<String> {
        val sched = schedulerValues(io)
        val supported = sched.filterValues(::meaningful).keys.map { it.removePrefix("/sys/block/").substringBefore('/') }
        return if (hidden) io.list("/sys/block") - supported.toSet() else supported.sorted()
    }

    private fun schedulerPath(dev: String) = "/sys/block/$dev/queue/scheduler"

    suspend fun schedulerSpecs(io: KernelIo): List<TunableSpec> = schedulerValues(io).mapNotNull { (path, raw) ->
        val (active, choices) = Parse.bracketChoice(raw)
        // Keep selectable [none] devices in discovery so a later scheduler change can promote them.
        if (active == null || choices.none { it != "none" } ||
            (choices.size > 1 && raw?.contains('[') != true)) return@mapNotNull null
        val dev = path.removePrefix("/sys/block/").substringBefore('/')
        schedulerSpec(dev).copy(readOnly = choices.size <= 1)
    }

    private suspend fun schedulerValues(io: KernelIo) =
        io.readGlob(listOf("/sys/block/*/queue/scheduler"), bounded = true, singleLine = true)

    private fun meaningful(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val (active, choices) = Parse.bracketChoice(value)
        return active != null && (value.contains('[') || choices.size == 1) && active != "none"
    }

    fun schedulerSpec(dev: String) = TunableSpec("io.$dev.scheduler", schedulerPath(dev), "I/O scheduler",
        ValueKind.BRACKET, dev, order = 300)

    suspend fun schedulerIfPresent(io: KernelIo, dev: String): List<TunableSpec> {
        val (active, choices) = Parse.bracketChoice(io.read(schedulerPath(dev)))
        return if (active == null) emptyList() else listOf(schedulerSpec(dev).copy(readOnly = choices.size <= 1))
    }

    private val queueNodes = listOf(
        "add_random" to ValueKind.BOOL, "iostats" to ValueKind.BOOL, "nomerges" to ValueKind.INT,
        "nr_requests" to ValueKind.INT, "read_ahead_kb" to ValueKind.INT, "rotational" to ValueKind.BOOL,
        "rq_affinity" to ValueKind.INT, "max_sectors_kb" to ValueKind.INT, "io_poll" to ValueKind.BOOL,
        "wbt_lat_usec" to ValueKind.INT, "io_poll_delay" to ValueKind.INT, "io_timeout" to ValueKind.MS,
        "stable_writes" to ValueKind.BOOL, "discard_max_bytes" to ValueKind.BYTES,
        "write_cache" to ValueKind.CHOICE, "async_depth" to ValueKind.INT,
    )

    internal val queueTextPaths = (queueNodes.map { it.first } + "scheduler").map { "/sys/block/*/queue/$it" }

    suspend fun queueSpecs(io: KernelIo, dev: String): List<TunableSpec> {
        val q = "/sys/block/$dev/queue"
        val present = io.readMany(queueNodes.map { "$q/${it.first}" })
        return queueNodes.filter { present["$q/${it.first}"] != null }.map { (n, k) ->
            TunableSpec("io.$dev.q.$n", "$q/$n", tunableLabel(n), k, dev, order = 310,
                staticChoices = if (n == "write_cache") listOf("write back", "write through") else emptyList(),
                readOnly = n == "write_cache", allowBoot = n != "write_cache", range = if (n == "nomerges") 0L..2L else if (n == "rq_affinity") 0L..2L else null)
        }
    }

    /** Scheduler-specific tunables in queue/iosched; they change with the active scheduler. */
    suspend fun ioschedSpecs(io: KernelIo, dev: String): List<TunableSpec> {
        val d = "/sys/block/$dev/queue/iosched"
        val nodes = io.scan(listOf("$d/*"))
        val scheduler = "/sys/block/$dev/queue/scheduler"
        val values = NodePolicy.values(io, nodes, listOf(scheduler) + queueNodes.map { "/sys/block/$dev/queue/${it.first}" })
        val sched = Parse.bracketChoice(values[scheduler]).first ?: "none"
        return nodes.mapNotNull { node ->
            if (NodePolicy.access(node.path) == NodePolicy.Access.NEVER) return@mapNotNull null
            val deferred = NodePolicy.deferred(io, node)
            val raw = values[node.path]
            if (!deferred && raw == null) return@mapNotNull null
            val name = node.path.substringAfterLast('/')
            TunableSpec("io.$dev.iosched.$sched.$name", node.path, tunableLabel(name),
                if (raw?.toLongOrNull() != null) ValueKind.INT else ValueKind.TEXT, "Advanced I/O tunables",
                order = 320, deferred = deferred, readOnly = raw?.contains('\n') == true || !node.writable && io.priv.isRoot)
        }
    }

    /** Spec ids under iosched name the active scheduler, so a scheduler change means rediscovery. */
    fun dependencies(dev: String) = listOf("/sys/block/$dev/queue/scheduler")
}

/**
 * Virtual memory sysctls (/proc/sys/vm) and zram (Documentation/admin-guide/blockdev/zram.rst).
 * zram resize must follow: swapoff -> reset -> comp_algorithm -> disksize -> mkswap -> swapon.
 */
object Memory {
    private const val VM = "/proc/sys/vm"
    const val ZRAM = "/sys/block/zram0"
    suspend fun vmSpecs(io: KernelIo): List<TunableSpec> {
        val nodes = io.scan(listOf("$VM/*"))
        val values = NodePolicy.values(io, nodes, listOf("$ZRAM/disksize", "$ZRAM/comp_algorithm", "/proc/swaps"))
        return nodes.mapNotNull { node ->
            if (NodePolicy.access(node.path) == NodePolicy.Access.NEVER) return@mapNotNull null
            val deferred = NodePolicy.deferred(io, node)
            val raw = values[node.path]?.takeUnless { '\n' in it }
            if (!deferred && raw == null) return@mapNotNull null
            val name = node.path.substringAfterLast('/')
            val kind = when {
                name in setOf("min_free_kbytes", "admin_reserve_kbytes", "user_reserve_kbytes") -> ValueKind.KIB
                raw?.toLongOrNull() != null -> ValueKind.INT
                else -> ValueKind.TEXT
            }
            val group = when {
                name.startsWith("dirty_") -> "Writeback"
                name.startsWith("overcommit_") -> "Overcommit"
                name.startsWith("huge") -> "Huge pages"
                name.startsWith("numa_") -> "NUMA"
                else -> "Virtual memory"
            }
            TunableSpec("vm.$name", node.path, tunableLabel(name), kind, group, order = 400, deferred = deferred,
                readOnly = !node.writable && io.priv.isRoot,
                range = when (name) { "swappiness" -> 0L..200L; "dirty_ratio", "dirty_background_ratio", "overcommit_ratio" -> 0L..100L; else -> null })
        }
    }

    suspend fun specs(io: KernelIo): List<TunableSpec> = io.batch {
        val vm = vmSpecs(io)
        zramSpecs(io) + vm
    }

    suspend fun zramSpecs(io: KernelIo): List<TunableSpec> {
        if (io.read("$ZRAM/disksize") == null) return emptyList()
        // Boot and profile apply in this order: algorithm, size, then on/off, so a saved "off" is final.
        return listOf(
            TunableSpec("zram.algorithm", "$ZRAM/comp_algorithm", "Compression algorithm", ValueKind.BRACKET, "zRAM", order = 450,
                writer = zramAlgoWriter, note = "Changing it briefly turns swap off and keeps the size and on/off state"),
            TunableSpec("zram.size", "$ZRAM/disksize", "zRAM size", ValueKind.BYTES, "zRAM", order = 451, writer = zramSizeWriter,
                note = "Resizing briefly turns swap off and keeps the current on/off state"),
            TunableSpec("zram.enabled", "$ZRAM/disksize", "zRAM state", ValueKind.BOOL, "zRAM", order = 452,
                staticChoices = listOf("0", "1"), writer = zramEnableWriter,
                readDependencies = listOf("/proc/swaps"),
                reader = Reader { io -> if (swapOn(io)) "1" else "0" }),
        )
    }

    private suspend fun swapOn(io: KernelIo): Boolean = io.read("/proc/swaps")?.contains("zram0") == true

    private suspend fun zramState(io: KernelIo): Triple<Long, String?, Boolean> = io.fresh {
        val v = io.readMany(listOf("$ZRAM/disksize", "$ZRAM/comp_algorithm", "/proc/swaps"))
        Triple(v["$ZRAM/disksize"]?.toLongOrNull() ?: 0L, Parse.bracketChoice(v["$ZRAM/comp_algorithm"]).first, v["/proc/swaps"]?.contains("zram0") == true)
    }

    /**
     * Re-creates zram0 (swapoff -> reset -> comp_algorithm -> disksize -> mkswap -> swapon, per
     * zram.rst) and turns swap on only when [swap]. A rejected algorithm still leaves the device
     * re-created with its size and swap state; a failed reset turns swap back on.
     */
    private suspend fun recreate(io: KernelIo, sizeBytes: Long, algorithm: String?, swap: Boolean): String? {
        val z = io.file(ZRAM).path
        val script = buildString {
            append("D=/dev/block/zram0; fail=; ")
            append("if grep -q zram0 ${q(io.file("/proc/swaps").path)}; then swapoff \$D || { echo 'swapoff failed (not enough free RAM?)' >&2; exit 1; }; W=1; fi; ")
            append("echo 1 > ${q("$z/reset")} || { [ -n \"\$W\" ] && swapon \$D; echo 'zram reset failed (device busy)' >&2; exit 1; }; ")
            if (algorithm != null) append("echo ${q(algorithm)} > ${q("$z/comp_algorithm")} 2>/dev/null || fail=${q("Algorithm $algorithm is not supported")}; ")
            if (sizeBytes > 0) append("echo $sizeBytes > ${q("$z/disksize")} || fail=\${fail:-'Could not set the size'}; ")
            if (swap && sizeBytes > 0) append("{ mkswap \$D >/dev/null && swapon \$D; } || fail=\${fail:-'swapon failed'}; ")
            append("[ -z \"\$fail\" ] || { echo \"\$fail\" >&2; exit 1; }")
        }
        // swapoff has to move every swapped page back to RAM: a long command, kept off the shared shell.
        val r = io.priv.runLong(script, timeoutMs = 180_000)
        return if (r.ok) null else r.error
    }

    private val zramSizeWriter = Writer { io, _, value ->
        val bytes = value.toLongOrNull()?.takeIf { it >= 0 } ?: return@Writer WriteOutcome.Failed("Size must be in bytes")
        val (size, algo, on) = zramState(io)
        if (size == bytes) return@Writer WriteOutcome.Applied(bytes.toString())
        recreate(io, bytes, algo, swap = on)?.let { return@Writer WriteOutcome.Failed(it) }
        val now = zramState(io).first
        if (now == bytes) WriteOutcome.Applied(now.toString()) else WriteOutcome.Overridden(bytes.toString(), now.toString())
    }
    private val zramAlgoWriter = Writer { io, _, value ->
        val (size, algo, on) = zramState(io)
        if (algo == value) return@Writer WriteOutcome.Applied(value)
        val err = recreate(io, size, value, swap = on)
        val now = zramState(io).second
        when { err != null -> WriteOutcome.Failed(err); now == value -> WriteOutcome.Applied(now); else -> WriteOutcome.Overridden(value, now) }
    }
    private val zramEnableWriter = Writer { io, _, value ->
        val (size, _, on) = zramState(io)
        if ((value == "1") == on) return@Writer WriteOutcome.Applied(value)
        val r = if (value == "1") {
            if (size <= 0) return@Writer WriteOutcome.Failed("Set a zRAM size first")
            io.priv.runLong("mkswap /dev/block/zram0 >/dev/null && swapon /dev/block/zram0", timeoutMs = 60_000)
        } else io.priv.runLong("swapoff /dev/block/zram0", timeoutMs = 180_000)
        if (!r.ok) return@Writer WriteOutcome.Failed(r.error)
        val now = if (zramState(io).third) "1" else "0"
        if (now == value) WriteOutcome.Applied(now) else WriteOutcome.Overridden(value, now)
    }
}

private val tunableAcronyms = setOf(
    "abi", "aslr", "bpf", "cfs", "cpu", "cpus", "ddr", "dl", "dma", "eas", "fbg", "fifo", "gfp", "gpu",
    "hmp", "hugetlb", "io", "ipi", "irq", "isa", "jbd", "kvm", "llc", "lru", "lto", "mglru", "migt",
    "mm", "nmi", "numa", "oom", "pelt", "pid", "pids", "psi", "rcu", "rr", "rt", "ravg", "rtg",
    "smt", "sysrq", "thp", "tlb", "uag", "ufs", "ui", "usb", "ux", "va", "vfs", "vm", "walt", "wbt", "wq", "zswap",
)

private val tunableWords = mapOf(
    "clk" to "clock", "cpufreq" to "CPUFreq", "cpumask" to "CPU mask", "io" to "I/O", "iostats" to "I/O stats",
    "iowait" to "I/O wait", "kb" to "KB", "lat" to "latency", "nomerges" to "No merges", "percpu" to "per-CPU", "popp" to "POPP",
    "pwrlevel" to "power level", "pwrscale" to "power scaling", "usec" to "µs",
)

internal fun tunableLabel(name: String): String = name.split('_').filter(String::isNotEmpty).joinToString(" ") {
    tunableWords[it] ?: if (it in tunableAcronyms) it.uppercase() else it
}.replaceFirstChar(Char::titlecase)

/** Scheduler sysctls and scoped vendor/debug interfaces. */
object Sched {
    private const val K = "/proc/sys/kernel"
    private const val SCHED_ASSIST = "/proc/oplus_scheduler/sched_assist"
    private const val FRAME_BOOST = "/proc/sys/fbg"
    private const val OPLUS_EAS = "/proc/eas_opt"
    private const val MTK_SCHED = "/sys/devices/system/cpu/sched_ctl"
    private val prefixedControls = mapOf(
        "$SCHED_ASSIST/sched_assist_enabled" to "enabled=",
        "$SCHED_ASSIST/sched_assist_scene" to "scene=",
        "$SCHED_ASSIST/sched_disable_camera_ux" to "disable=",
        "$SCHED_ASSIST/lowend_plat_opt" to "lowend_plat_opt=",
        "$OPLUS_EAS/group_adjust_enable" to "sa_adjust_group_enable=",
        "$OPLUS_EAS/iowait_config/iowait_reset_ticks" to "iowait_reset_ticks=",
        "$OPLUS_EAS/iowait_config/iowait_apply_ticks" to "iowait_apply_ticks=",
        "$OPLUS_EAS/iowait_config/oplus_iowait_boost_enabled" to "iowait_boost_freq_enabled=",
        "$OPLUS_EAS/iowait_config/oplus_iowait_skip_min_enabled" to "iowait_skip_min_enabled=",
    )
    private val schedulerModules = mapOf(
        "migt" to "Xiaomi MIGT",
        "mi_schedule" to "Xiaomi scheduler",
        "oplus_bsp_sched_assist" to "OPlus Sched Assist",
        "oplus_sched_assist" to "OPlus Sched Assist",
        "oplus_bsp_frame_boost" to "OPlus Frame Boost",
        "oplus_frame_boost" to "OPlus Frame Boost",
        "oplus_bsp_eas_opt" to "OPlus EAS",
        "cpufreq_uag" to "OPlus UAG",
        "cpufreq_bouncing" to "OPlus CPU frequency bouncing",
    )
    enum class Group(val label: String) {
        GENERAL("Scheduler"), WALT("WALT"), EAS("Energy-aware scheduling"),
        VENDOR("Vendor scheduler"), ADVANCED("Advanced scheduler"),
    }

    private val patterns = mapOf(
        Group.GENERAL to listOf("$K/sched_*"),
        Group.WALT to listOf("/proc/sys/walt/*", "/proc/sys/walt/input_boost/*", "$K/walt_*", "/sys/kernel/walt/*",
            "/sys/module/walt/parameters/*", "/sys/module/sched_walt/parameters/*"),
        Group.EAS to listOf("/sys/kernel/eas/*", "/sys/devices/system/cpu/eas/*"),
        Group.VENDOR to (listOf("/proc/sys/oplus_scheduler/*", "/proc/sys/mtk_scheduler/*", "/proc/sys/samsung_scheduler/*",
            "/sys/kernel/oplus_scheduler/*", "/sys/kernel/mtk_scheduler/*", "$FRAME_BOOST/*",
            "$MTK_SCHED/sched_util_est_ctrl", "$MTK_SCHED/sched_core_pause_info",
            "$SCHED_ASSIST/sched_group_enabled", "$SCHED_ASSIST/sched_ddl_enabled", "$SCHED_ASSIST/disable_setting") + prefixedControls.keys +
            schedulerModules.keys.map { "/sys/module/$it/parameters/*" }),
        Group.ADVANCED to listOf("/sys/kernel/debug/sched/base_slice_ns", "/sys/kernel/debug/sched/min_granularity_ns",
            "/sys/kernel/debug/sched/latency_ns", "/sys/kernel/debug/sched/wakeup_granularity_ns",
            "/sys/kernel/debug/sched/migration_cost_ns", "/sys/kernel/debug/sched/nr_migrate", "/sys/kernel/debug/sched/features",
            "/sys/kernel/debug/sched/preempt", "/sys/kernel/debug/sched/verbose", "/sys/kernel/debug/sched/tunable_scaling"),
    )
    private val excluded = setOf("debug", "trace", "trace_pipe", "debug_pipe", "trigger", "reset", "dump", "dump_info", "help")
    private val migtDiagnostics = setOf("exec_buckets", "add_ip_group", "add_vip_group", "clean_user_group")

    internal fun isBlockedParameter(path: String): Boolean =
        // Rothko's Metis task and UID list getters can overrun the kernel output buffer.
        path.startsWith("/sys/module/metis/parameters/") ||
            path.startsWith("/sys/module/migt/parameters/") && path.substringAfterLast('/') in migtDiagnostics

    fun vendorSection(path: String): String = when {
        path.startsWith("$SCHED_ASSIST/") -> "OPlus Sched Assist"
        path.startsWith("$FRAME_BOOST/") -> "OPlus Frame Boost"
        path.startsWith("$OPLUS_EAS/") -> "OPlus EAS"
        path.startsWith("$MTK_SCHED/") -> "MediaTek scheduler"
        else -> schedulerModules[path.removePrefix("/sys/module/").substringBefore('/')] ?: Group.VENDOR.label
    }

    suspend fun specs(io: KernelIo, group: Group? = null): List<TunableSpec> = io.batch {
        val matching = if (group == null) patterns.values.flatten() else patterns.getValue(group) +
            listOf("$K/sched_*").takeIf { group != Group.GENERAL }.orEmpty()
        val selected = io.scan(matching.distinct(), exclude = excluded).mapNotNull { node ->
            if (NodePolicy.access(node.path) == NodePolicy.Access.NEVER) return@mapNotNull null
            val category = categoryOf(node.path, node.path.substringAfterLast('/')) ?: return@mapNotNull null
            if (group == null || group == category) node to category else null
        }
        val values = io.readMany(selected.mapNotNull { (node, _) -> node.path.takeIf { node.readable } },
            bounded = true, classified = true)
        selected.mapNotNull { (node, category) ->
            val path = node.path
            val name = path.substringAfterLast('/')
            val id = if (path.startsWith("$K/")) "sched.$name" else "sched:$path"
            val value = values[path]
            if (value == null || (value.isBlank() && category != Group.WALT)) {
                val stalled = io.guard.quarantined(path)
                return@mapNotNull TunableSpec(id, path, tunableLabel(name), ValueKind.TEXT, category.label,
                    deferred = stalled || category != Group.WALT, note = if (stalled) "Did not respond when last read" else null,
                    readOnly = !node.writable, allowBoot = NodePolicy.allowsBoot(path))
            }
            val prefix = prefixedControls[path]
            if (prefix != null) {
                val readOnly = name == "sched_assist_scene" || !node.writable
                if (parsePrefixed(value, prefix) == null) return@mapNotNull null
                return@mapNotNull attachReader(TunableSpec(id, path, tunableLabel(name), ValueKind.INT, category.label,
                    order = 500, readOnly = readOnly))
            }
            val kind = when {
                value.contains('\n') -> ValueKind.TEXT
                name == "sched_rr_timeslice_ms" -> ValueKind.MS
                name.endsWith("_ns") && value.toLongOrNull() != null -> ValueKind.NS
                value.toLongOrNull() != null -> ValueKind.INT
                else -> ValueKind.TEXT
            }
            TunableSpec(id, path, tunableLabel(name), kind, category.label, order = 500,
                allowBoot = NodePolicy.allowsBoot(path),
                readOnly = !node.writable && io.priv.isRoot || value.contains('\n') || name == "features" || name.startsWith("stats") || name.endsWith("_stats"))
        }
    }

    fun restore(specs: List<TunableSpec>): List<TunableSpec> =
        specs.filterNot { isBlockedParameter(it.path) }.map(::attachReader)

    private fun parsePrefixed(value: String, prefix: String) = value.trim().removePrefix(prefix).toIntOrNull()?.toString()

    private fun attachReader(spec: TunableSpec): TunableSpec {
        val prefix = prefixedControls[spec.path]?.takeUnless { spec.deferred } ?: return spec
        return spec.copy(reader = Reader { it.read(spec.path)?.let { raw -> parsePrefixed(raw, prefix) } },
            writer = if (spec.readOnly) null else Writer { io, _, input ->
                io.write(spec.path, input) { parsePrefixed(it, prefix) ?: it.trim() }
            })
    }

    internal fun isWaltParameter(path: String): Boolean =
        matchesPattern(path, "$K/sched_*") && path.substringAfterLast('/').contains("walt") ||
            patterns.getValue(Group.WALT).any { matchesPattern(path, it) }

    private fun matchesPattern(path: String, pattern: String): Boolean =
        pattern == path || (pattern.endsWith('*') && path.startsWith(pattern.dropLast(1)) &&
            '/' !in path.removePrefix(pattern.dropLast(1)))

    private fun categoryOf(path: String, name: String): Group? = when {
        isWaltParameter(path) -> Group.WALT
        path.startsWith("$K/sched_") -> when {
            name.contains("energy") || name.contains("eas") -> Group.EAS
            name.contains("uclamp") || name.contains("latency") || name.contains("granularity") -> Group.ADVANCED
            else -> Group.GENERAL
        }
        else -> patterns.entries.firstOrNull { (g, globs) ->
            g != Group.GENERAL && g != Group.WALT && globs.any { matchesPattern(path, it) }
        }?.key
    }
}

/** Miscellaneous kernel features from the reference app's Miscellaneous tab. */
object Misc {
    suspend fun specs(io: KernelIo, kernelAtLeast518: Boolean): List<TunableSpec> {
        val candidates = listOf(
            TunableSpec("misc.tcp_congestion", "/proc/sys/net/ipv4/tcp_congestion_control", "TCP congestion algorithm",
                ValueKind.CHOICE, "Network", choicesPath = "/proc/sys/net/ipv4/tcp_available_congestion_control", order = 600),
            // Module parameter is 0444 upstream (fs/pstore/platform.c); writable only on patched kernels.
            TunableSpec("misc.pstore_compress", "/sys/module/pstore/parameters/compress", "Pstore compress", ValueKind.TEXT,
                "Kernel", order = 600),
            TunableSpec("misc.entropy_wakeup", "/proc/sys/kernel/random/write_wakeup_threshold", "Entropy write wakeup threshold",
                ValueKind.INT, "Kernel", order = 600,
                note = if (kernelAtLeast518) "Linux 5.18+ keeps this node for compatibility; writes have no effect" else null),
            // usbhid kbpoll (drivers/hid/usbhid/hid-core.c): polling interval of USB keyboards in ms, 0 = device default.
            TunableSpec("misc.kbpoll", "/sys/module/usbhid/parameters/kbpoll", "Keyboard polling interval", ValueKind.MS,
                "Input", order = 600, range = 0L..255L),
            TunableSpec("misc.mousepoll", "/sys/module/usbhid/parameters/mousepoll", "Mouse polling interval", ValueKind.MS,
                "Input", order = 600, range = 0L..255L),
        )
        val present = io.readMany(candidates.map { it.path })
        return candidates.filter { present[it.path] != null }
    }
}

/** Cgroup v1 groups used by Android: cpusets, schedtune (4.x) and uclamp (5.4+ cpu controller). */
object Cgroups {
    enum class Category(val title: String, val id: String) {
        CPUSETS("CPU sets", "cpuset"), SCHEDTUNE("SchedTune", "stune"), UCLAMP("Utilization clamping (uclamp)", "uclamp");

        fun owns(spec: TunableSpec): Boolean = spec.id.startsWith("$id.")
    }

    private data class Control(val node: String, val id: String, val label: String, val kind: ValueKind, val range: LongRange? = null)

    private val cpus = Control("cpuset.cpus", "cpus", "CPUs", ValueKind.CPULIST)
    private val stune = listOf(
        Control("schedtune.boost", "boost", "Boost", ValueKind.INT, -100L..100L),
        Control("schedtune.prefer_idle", "prefer_idle", "Prefer idle", ValueKind.BOOL),
    )
    private val clamp = listOf(
        Control("cpu.uclamp.min", "min", "Minimum", ValueKind.TEXT),
        Control("cpu.uclamp.max", "max", "Maximum", ValueKind.TEXT),
        Control("cpu.uclamp.latency_sensitive", "latency_sensitive", "Latency sensitive", ValueKind.BOOL),
    )

    suspend fun specs(io: KernelIo, category: Category? = null): List<TunableSpec> =
        discover(io, category?.let(::setOf) ?: Category.entries.toSet())

    suspend fun schedulerSpecs(io: KernelIo): List<TunableSpec> =
        discover(io, setOf(Category.SCHEDTUNE, Category.UCLAMP))

    private suspend fun discover(io: KernelIo, categories: Set<Category>): List<TunableSpec> {
        val candidates = mapOf(
            Category.CPUSETS to listOf("/dev/cpuset" to listOf(cpus.copy(node = "cpus")), "/sys/fs/cgroup" to listOf(cpus)),
            Category.SCHEDTUNE to listOf("/dev/stune" to stune),
            Category.UCLAMP to listOf("/dev/cpuctl" to clamp, "/sys/fs/cgroup" to clamp),
        ).filterKeys { it in categories }
        // Android's cgroup v2 tree holds a uid_*/pid_* directory per process; one level is enough there.
        val patterns = candidates.values.flatten().flatMap { (root, controls) ->
            controls.flatMap { listOfNotNull("$root/*/${it.node}", "$root/*/*/${it.node}".takeIf { root != "/sys/fs/cgroup" }) }
        }
        val values = io.readGlob(patterns, bounded = true, singleLine = true)
        val orderedGroups = listOf("top-app", "foreground", "background", "system-background")
        return candidates.flatMap { (kind, trees) ->
            trees.flatMap { (root, controls) ->
                values.mapNotNull { (path, raw) ->
                    if (raw == null || !path.startsWith("$root/")) return@mapNotNull null
                    val control = controls.firstOrNull { it.node == path.substringAfterLast('/') } ?: return@mapNotNull null
                    val group = path.removePrefix("$root/").substringBeforeLast('/')
                    TunableSpec("${kind.id}.$group.${control.id}", path, control.label, control.kind,
                        group, order = 700, range = control.range)
                }
            }.distinctBy { it.id }.sortedWith(compareBy<TunableSpec> {
                orderedGroups.indexOf(it.group).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
            }.thenBy { it.group })
        }
    }
}

/** Thermal zones (/sys/class/thermal/thermal_zoneN/{type,temp}); temps are millidegrees by ABI. */
object Thermal {
    enum class Category { CPU, GPU, MEMORY, BATTERY, SOC, CAMERA, MODEM, POWER, OTHER }
    enum class Unit { CELSIUS, MILLIVOLTS, MILLIAMPS, PERCENT, LEVEL }

    private val sensorTokens = Regex("[^a-z0-9]+")
    private val pmic = Regex("pm[a-z]*[0-9].*")
    private val cpuCluster = Regex("(?:cpu|cluster|apc)\\d*")
    private val radio = Regex("(?:sdr|mmw|pa)\\d*")
    private val batteryLimit = Regex("pm[a-z]*[0-9][a-z0-9-]*-bcl-lvl[0-9]+")
    private val batteryCurrent = Regex("pm[a-z]*[0-9][a-z0-9-]*-ibat-lvl[0-9]+")

    data class Zone(val index: Int, val type: String, val tempPath: String) {
        private val name = type.lowercase()
        val unit = when {
            name == "vbat" -> Unit.MILLIVOLTS
            name == "socd" -> Unit.PERCENT
            batteryCurrent.matches(name) -> Unit.MILLIAMPS
            batteryLimit.matches(name) -> Unit.LEVEL
            else -> Unit.CELSIUS
        }
        val category: Category = classify(name, unit)
    }

    private fun classify(name: String, unit: Unit): Category {
        val tokens = name.split(sensorTokens)
        fun has(vararg labels: String) = labels.any { it in tokens }
        return when {
            unit != Unit.CELSIUS || has("battery", "batt", "bcl", "ibat", "vbat", "mtktsbattery", "mtktsbat") -> Category.BATTERY
            has("gpu", "gpuss", "gpucore", "adreno", "mali", "mtktsgpu") -> Category.GPU
            has("cpu", "cpuss", "mtktscpu") || tokens.any(cpuCluster::matches) -> Category.CPU
            has("ddr", "dram", "lpddr", "ddrss", "mem", "memory", "mif", "mtktsdram") -> Category.MEMORY
            has("camera", "cam") -> Category.CAMERA
            has("modem", "mdmss", "mmw", "pa", "rf", "sdr", "mtktsmd") ||
                tokens.any(radio::matches) || name.startsWith("sub1_") || name.startsWith("sub2_") -> Category.MODEM
            has("pmic", "charger", "chg", "usb", "wireless", "mtktspmic") || pmic.matches(name) -> Category.POWER
            has("soc", "ap", "sdm", "aoss", "nspss", "npu", "dsp", "cdsp", "adsp", "video") -> Category.SOC
            else -> Category.OTHER
        }
    }

    suspend fun zones(io: KernelIo): List<Zone> {
        val dirs = io.list("/sys/class/thermal").filter { it.startsWith("thermal_zone") }
        val types = io.readMany(dirs.map { "/sys/class/thermal/$it/type" })
        return dirs.mapNotNull { d ->
            val idx = d.removePrefix("thermal_zone").toIntOrNull() ?: return@mapNotNull null
            Zone(idx, types["/sys/class/thermal/$d/type"] ?: d, "/sys/class/thermal/$d/temp")
        }.sortedBy { it.index }
    }

    // The numbered Qualcomm TSENS zones are used with and without a -thermal suffix.
    private val cpuJunction = Regex(
        """(?:cpu\d+(?:[-_](?:top|bottom))?|cpu[-_]\d+(?:[-_]\d+)+|cpuss[-_]\d+|(?:big|mid|little|apc)\d*)(?:[-_]thermal)?|mtktscpu""",
        RegexOption.IGNORE_CASE,
    )
    private val cpuThermistor = Regex("""cpu[-_]therm""", RegexOption.IGNORE_CASE)
    private val genericCpu = Regex("""(?:cpu|cpuss)(?:[-_]thermal)?|soc_max|tsens_tz_sensor\d+""", RegexOption.IGNORE_CASE)

    fun cpuZones(zones: List<Zone>): List<Zone> {
        val junctions = zones.filter { cpuJunction.matches(it.type) }
        if (junctions.isNotEmpty()) return junctions
        val direct = zones.filter { cpuThermistor.matches(it.type) }
        return direct.ifEmpty { zones.filter { genericCpu.matches(it.type) } }
    }
}
