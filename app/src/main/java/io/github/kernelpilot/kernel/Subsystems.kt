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
    internal const val IO_MENU_SECTION = "io_disks"
    private val scsiDiskName = Regex("sd[a-z]")

    suspend fun devices(io: KernelIo, hidden: Boolean = false): List<String> {
        val sched = schedulerValues(io)
        val supported = sched.filterValues(::meaningful).keys.map { it.removePrefix("/sys/block/").substringBefore('/') }
        return if (hidden) io.list("/sys/block") - supported.toSet() else supported.sorted()
    }

    private fun schedulerPath(dev: String) = "/sys/block/$dev/queue/scheduler"

    suspend fun schedulerSpecs(io: KernelIo): List<TunableSpec> = schedulerValues(io).mapNotNull { (path, raw) ->
        val (active, choices) = Parse.bracketChoice(raw)
        if (!showsScheduler(active, choices) ||
            (choices.size > 1 && raw?.contains('[') != true)) return@mapNotNull null
        val dev = path.removePrefix("/sys/block/").substringBefore('/')
        schedulerSpec(dev).copy(readOnly = choices.size <= 1)
    }

    internal suspend fun menuSchedulerSpecs(io: KernelIo): List<TunableSpec> {
        val specs = io.list("/sys/block")
            .filter { scsiDiskName.matches(it) || it.startsWith("mmcblk") }
            .map(::schedulerSpec)
        val values = io.readMany(specs.map { it.path }, bounded = true)
        return specs.map { spec ->
            val (scheduler, choices) = Parse.bracketChoice(values[spec.path])
            spec.copy(readOnly = scheduler == null || choices.size < 2)
        }
    }

    private suspend fun schedulerValues(io: KernelIo) =
        io.readGlob(listOf("/sys/block/*/queue/scheduler"), bounded = true, singleLine = true)

    private fun meaningful(raw: String?): Boolean {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val (active, choices) = Parse.bracketChoice(value)
        return (value.contains('[') || choices.size == 1) && showsScheduler(active, choices)
    }

    private fun showsScheduler(active: String?, choices: List<String>): Boolean =
        !active.isNullOrBlank() && (active != "none" || choices.any { it != "none" })

    fun schedulerSpec(dev: String) = TunableSpec("io.$dev.scheduler", schedulerPath(dev), "I/O scheduler",
        ValueKind.BRACKET, dev, order = 300)

    internal fun isSchedulerId(id: String) = id.startsWith("io.") && id.endsWith(".scheduler")

    internal fun hasActiveScheduler(tunable: Tunable) =
        tunable.value != null && tunable.value != "none" && tunable.choices.size > 1

    internal suspend fun profileSchedulerSpecs(io: KernelIo): List<TunableSpec> {
        val specs = schedulerSpecs(io).filterNot { it.readOnly }
        val canonical = io.canonicalPaths(specs.map { it.path })
        return specs.sortedWith(compareBy<TunableSpec> {
            canonical[it.path]?.substringBeforeLast("/queue/scheduler")?.substringAfterLast('/') != it.group
        }.thenBy { it.group }).distinctBy { canonical[it.path] ?: it.path }
    }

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

    internal fun isStandardQueueAttribute(name: String): Boolean =
        name == "scheduler" || queueNodes.any { it.first == name }

    suspend fun deviceSpecs(io: KernelIo, device: String): List<TunableSpec> {
        val scheduler = ioschedSpecs(io, device)
        return schedulerIfPresent(io, device) + queueSpecs(io, device) + scheduler
    }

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
        return candidates.filter { present[it.path] != null } + listOfNotNull(XiaomiThermalProfiles.spec(io))
    }
}

/** Android cgroup controls for CPU placement, shares, schedtune and utilization clamping. */
object Cgroups {
    enum class Category(val title: String, val id: String) {
        CPUSETS("CPU sets", "cpuset"),
        SCHEDTUNE("SchedTune", "stune"),
        UCLAMP("Utilization clamping (uclamp)", "uclamp"),
        CPU_SHARES("CPU shares", "cpushares");

        fun owns(spec: TunableSpec): Boolean = spec.id.startsWith("$id.")
    }

    private data class Control(val node: String, val id: String, val label: String, val kind: ValueKind, val range: LongRange? = null)

    private const val CPU_CONTROLLER = "/dev/cpuctl"
    private val cpus = Control("cpuset.cpus", "cpus", "CPUs", ValueKind.CPULIST)
    private val shares = Control("cpu.shares", "shares", "CPU shares", ValueKind.INT, 2L..262_144L)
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
        discover(io, setOf(Category.SCHEDTUNE, Category.UCLAMP, Category.CPU_SHARES))

    private suspend fun discover(io: KernelIo, categories: Set<Category>): List<TunableSpec> {
        val candidates = mapOf(
            Category.CPUSETS to listOf("/dev/cpuset" to listOf(cpus.copy(node = "cpus")), "/sys/fs/cgroup" to listOf(cpus)),
            Category.SCHEDTUNE to listOf("/dev/stune" to stune),
            Category.UCLAMP to listOf(CPU_CONTROLLER to clamp, "/sys/fs/cgroup" to clamp),
            Category.CPU_SHARES to listOf(CPU_CONTROLLER to listOf(shares)),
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
                    if (control == shares && raw.toLongOrNull() == null) return@mapNotNull null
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
    private val numberedGpu = Regex("""gpu\d+(?:[-_]thermal)?""")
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
            numberedGpu.matches(name) || has("gpu", "gpuss", "gpucore", "adreno", "mali", "g3d", "mtktsgpu") -> Category.GPU
            cpuJunction.matches(name) || has("cpu", "cpuss", "mtktscpu") || tokens.any(cpuCluster::matches) -> Category.CPU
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
        val base = "/sys/class/thermal"
        val listed = io.list(base).filter { it.startsWith("thermal_zone") }
            .mapNotNull { it.removePrefix("thermal_zone").toIntOrNull() }.sorted()
        // SELinux may allow reading known files without listing their parent.
        val indices = listed.ifEmpty { (0..63).toList() }
        val types = io.readMany(indices.map { "$base/thermal_zone$it/type" })
        return indices.mapNotNull { index ->
            val dir = "thermal_zone$index"
            val type = types["$base/$dir/type"]?.takeIf { it.isNotBlank() }
            if (listed.isEmpty() && type == null) return@mapNotNull null
            Zone(index, type ?: dir, "$base/$dir/temp")
        }
    }

    // The numbered Qualcomm TSENS zones are used with and without a -thermal suffix.
    // Exynos 2400 calls its two middle clusters MIDL and MIDH.
    // MediaTek names individual cores cpu-medium-core4-0 or cpu-medium4-3-0.
    private val cpuJunction = Regex(
        """(?:cpu\d+(?:[-_](?:top|bottom))?|cpu[-_]\d+(?:[-_]\d+)+|cpuss[-_]\d+|""" +
            """cpu[-_](?:little|medium|big)(?:[-_]core)?\d+(?:[-_]\d+){0,2}|""" +
            """(?:big|mid|little|apc)\d*|mid[lh])(?:[-_]thermal)?|mtktscpu""",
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

/**
 * Memory bus (DDR/MIF) frequency. Candidates in priority order:
 * Qualcomm bus_dcvs and legacy voters, devfreq MIF (Exynos/Tensor), and MediaTek dvfsrc.
 */
object Bus {
    fun usage(current: Long?, min: Long?, max: Long?): Float? {
        if (current == null || min == null || max == null || max <= min) return null
        return ((current.toDouble() - min) / (max.toDouble() - min) * 100).toFloat().coerceIn(0f, 100f)
    }

    @Serializable
    data class Nodes(
        val name: String, val cur: String?, val available: String?, val max: String?, val min: String?, val isBandwidth: Boolean,
        val availableFrequencies: List<Long> = emptyList(), val dataRatePath: String? = null,
        val mifFloor: String? = null, val mifCeiling: String? = null, val liveMif: String? = null,
        val clocks: List<Clock> = emptyList(),
        val qualcomm: List<QualcommBus.Domain> = emptyList(),
        val fallbackCur: String? = null,
        val maxDataRate: Long? = null, // MT/s, like dram_data_rate
    ) {
        val isMif: Boolean get() = name == "MIF"
        val isDramController: Boolean get() = name == "DRAM controller"
        val isDvfsrc: Boolean get() = name.contains("dvfsrc", ignoreCase = true)
        private val ddr get() = qualcomm.firstOrNull { it.name == "DDR" && it.paths.isNotEmpty() }
        val isVote: Boolean get() = ddr != null
        val currentPaths get() = ddr?.paths ?: listOfNotNull(cur.takeUnless { isDvfsrc || it == dataRatePath }, liveMif, fallbackCur)
        val hasPrimaryReading: Boolean get() = dataRatePath != null || currentPaths.isNotEmpty()
        val hasReadings: Boolean get() = hasPrimaryReading || clocks.isNotEmpty()

        // The devfreq profile exports its driver's OPP unit. Generic sysfs writes and
        // the Exynos driver's independent PM QoS votes have separate ABIs.
        val frequencyUnit: FreqUnit get() = if (isMif || isVote) FreqUnit.KHZ else FreqUnit.HZ

        fun normalise(raw: Long): Long = if (isBandwidth || frequencyUnit == FreqUnit.KHZ) raw else raw / 1000

        val hardwareMin: Long? get() = ddr?.minKhz ?: availableFrequencies.firstOrNull()?.let(::normalise)
        val hardwareMax: Long? get() = ddr?.maxKhz ?: availableFrequencies.lastOrNull()?.let(::normalise)

        fun devfreqBounds(values: Map<String, String?>): Pair<Long?, Long?> =
            values[min]?.toLongOrNull()?.takeIf { it > 0 }?.let(::normalise) to
                values[max]?.toLongOrNull()?.takeIf { it > 0 }?.let(::normalise)

        fun current(values: Map<String, String?>): Long? {
            if (ddr?.modern == false) return peakVote(ddr?.sources.orEmpty(), isBandwidth, values)
            val live = annotatedClockKhz(values[liveMif])
            if (live != null) return live
            val primary = values[cur]?.toLongOrNull()?.takeIf { it > 0 && !isDvfsrc && cur != dataRatePath }?.let(::normalise)
            if (primary != null) return primary
            return values[fallbackCur]?.toLongOrNull()?.takeIf { it > 0 }?.let(::normalise)
        }
    }

    @Serializable
    enum class ClockDomain { LLCC, L3, L3_1, INT, CCI }

    @Serializable
    data class Clock(
        val domain: ClockDomain, val path: String, val maxKhz: Long? = null,
        val supportedKhz: List<Long> = emptyList(),
        val minKhz: Long? = null,
        val bandwidth: Boolean = false,
        val voters: List<QualcommBus.Voter> = emptyList(),
        val fallbackPath: String? = null,
        val freqUnit: FreqUnit = FreqUnit.KHZ,
    ) {
        val paths get() = if (voters.isEmpty()) listOfNotNull(path, fallbackPath) else voters.map { it.currentPath }
        fun current(values: Map<String, String?>) =
            if (voters.isEmpty()) khz(values[path]) ?: fallbackPath?.let { khz(values[it]) }
            else peakVote(voters, bandwidth, values)

        fun khz(raw: String?): Long? {
            if (domain == ClockDomain.CCI) return annotatedClockKhz(raw)
            annotatedClockKhz(raw)?.let { return it }
            val numeric = raw?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
            return when (freqUnit) {
                FreqUnit.HZ -> numeric.takeIf { it >= 1_000 }?.div(1_000)
                FreqUnit.KHZ, FreqUnit.AUTO -> if (numeric >= 10_000_000L) numeric / 1_000 else numeric
            }
        }
    }

    private fun peakVote(voters: List<QualcommBus.Voter>, bandwidth: Boolean, values: Map<String, String?>) =
        voters.mapNotNull { it.sample(values[it.currentPath], bandwidth) }.maxOrNull()

    suspend fun specs(io: KernelIo): List<TunableSpec> = specs(io, discover(io))

    private val intDevice = Regex("""(?:[0-9a-f]+\.)?devfreq_int""", RegexOption.IGNORE_CASE)
    private val tensorIntFabric = Regex("""^fabhbw_(?:freq|clamp)$""", RegexOption.IGNORE_CASE)
    private val dsuDevice = Regex("""(?:[0-9a-f]+\.)?(?:devfreq_dsu|dsufreq)|^dsu_target$""", RegexOption.IGNORE_CASE)
    private val tensorGmcPrimary = Regex("""^gmc_(?:freq|clamp)$""", RegexOption.IGNORE_CASE)
    private val tensorGmcIrm = Regex("""^irm_gmc_freq$""", RegexOption.IGNORE_CASE)
    private val clockInKhz = Regex("""(\d+)\s+kHz""", RegexOption.IGNORE_CASE)

    private fun annotatedClockKhz(raw: String?): Long? =
        raw?.trim()?.let(clockInKhz::matchEntire)?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 }

    private fun busRateKhz(raw: String?, unit: FreqUnit): Long? {
        annotatedClockKhz(raw)?.let { return it }
        val v = raw?.trim()?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return when (unit) {
            FreqUnit.HZ -> v.takeIf { it >= 1_000 }?.div(1_000)
            FreqUnit.KHZ, FreqUnit.AUTO -> if (v >= 10_000_000L) v / 1_000 else v
        }
    }

    private fun busTableKhz(raw: String?, unit: FreqUnit): List<Long> =
        frequencyTable(raw).mapNotNull { v ->
            when (unit) {
                FreqUnit.HZ -> v.takeIf { it >= 1_000 }?.div(1_000)
                FreqUnit.KHZ, FreqUnit.AUTO -> if (v >= 10_000_000L) v / 1_000 else v
            }
        }.distinct().sorted()
    private val memoryDevfreq = Regex("""(^|[.,:_-])ddr($|[.,:_-])""", RegexOption.IGNORE_CASE)
    private val mifDevice = Regex("""(?:[0-9a-f]+\.)?devfreq_mif""", RegexOption.IGNORE_CASE)
    private val bandwidthDevfreq = Regex("""(?:qcom[,.:])?(?:cpubw|cpu(?:-llcc)?-ddr-bw)$""", RegexOption.IGNORE_CASE)

    suspend fun specs(io: KernelIo, nodes: Nodes?): List<TunableSpec> = io.batch {
        val n = nodes ?: return@batch listOfNotNull(oppFloor(io))
        val qualcomm = if (n.qualcomm.isEmpty()) emptyList() else QualcommBus.specs(io, n.qualcomm)
        if (n.isVote) return@batch qualcomm
        val cur = n.cur ?: return@batch if (qualcomm.isNotEmpty()) qualcomm else listOfNotNull(oppFloor(io))
        val mtk = n.isDvfsrc
        val settings = listOfNotNull(n.min, n.max, n.dataRatePath, n.liveMif, n.mifFloor, n.mifCeiling,
            n.cur.takeUnless { mtk || it == n.dataRatePath }, n.fallbackCur)
        val values = io.readMany(settings)
        val choices = n.availableFrequencies.map(Long::toString)

        fun control(id: String, path: String?, title: String, group: String,
            options: List<String> = emptyList(), pair: String? = null, max: Boolean = false,
            readOnly: Boolean = false, boot: Boolean = true,
        ): TunableSpec? {
            val current = values[path]?.toLongOrNull() ?: return null
            val kind = if (n.isBandwidth) if (options.isEmpty()) ValueKind.INT else ValueKind.CHOICE else ValueKind.FREQ
            val labels = if (n.isBandwidth) (options + current.toString()).associateWith { "$it MB/s" } else emptyMap()
            return TunableSpec(id, requireNotNull(path), title, kind, group, staticChoices = options, valueLabels = labels,
                pairId = pair, isMax = max, readOnly = readOnly || options.isEmpty(),
                allowBoot = boot && !n.isBandwidth,
                freqUnit = n.frequencyUnit)
        }

        buildList {
            n.dataRatePath?.takeIf { parseDataRate(values[it]) != null }?.let { path ->
                add(TunableSpec("ddr.rate", path, "DRAM transfer rate (MT/s)", ValueKind.INT, "DDR",
                    readOnly = true, allowBoot = false, reader = Reader { parseDataRate(it.read(path))?.toString() }))
            }
            val group = when {
                n.isBandwidth -> "Memory bandwidth"
                n.isMif || n.isDramController -> n.name
                else -> "DDR"
            }
            if (n.isMif) {
                if (n.current(values) != null) add(TunableSpec("mif.current", cur, "Current MIF clock", ValueKind.FREQ, group,
                    readOnly = true, allowBoot = false, freqUnit = FreqUnit.KHZ, reader = Reader { access ->
                        n.current(access.readMany(listOfNotNull(n.liveMif, n.cur)))?.toString()
                    }))
                control("mif.min", n.min, "Devfreq minimum", group, readOnly = true)?.let(::add)
                control("mif.max", n.max, "Devfreq maximum", group, readOnly = true)?.let(::add)
                val votes = listOfNotNull(n.mifFloor, n.mifCeiling)
                val writable = if (choices.isEmpty()) emptySet() else io.writable(votes)
                for ((path, ceiling) in listOf(n.mifFloor to false, n.mifCeiling to true)) {
                    if (path == null || values[path]?.toLongOrNull() == null) continue
                    val options = if (ceiling) choices else listOf("0") + choices
                    val opposite = if (ceiling) n.mifFloor else n.mifCeiling
                    val release = if (ceiling) choices.lastOrNull() else "0"
                    add(TunableSpec(if (ceiling) "mif.ceiling" else "mif.floor", path,
                        if (ceiling) "MIF ceiling request" else "MIF floor request", ValueKind.FREQ, group,
                        staticChoices = options, freqUnit = FreqUnit.KHZ, readOnly = path !in writable,
                        allowBoot = false, valueLabels = if (ceiling) emptyMap() else mapOf("0" to "Release floor"),
                        note = if (ceiling) "Select the highest operating point to release this ceiling. Other kernel votes can still limit the clock."
                            else "Other PM QoS requests and thermal limits can still affect the clock.",
                        writer = Writer { access, _, value ->
                            val target = value.toLongOrNull()
                            val other = opposite?.let { access.read(it)?.toLongOrNull() }
                            when {
                                target == null || value !in options -> WriteOutcome.Failed("MIF operating point is unavailable")
                                value != release && other != null &&
                                    (ceiling && target < other || !ceiling && target > other) ->
                                    WriteOutcome.Failed("The MIF floor must be at or below the ceiling request")
                                else -> when (val result = access.write(path, value)) {
                                    is WriteOutcome.Applied -> if (result.effective?.toLongOrNull() == target) result
                                        else WriteOutcome.Failed("The kernel did not return the MIF request")
                                    else -> result
                                }
                            }
                        }))

                }
            } else if (!mtk && n.cur != n.dataRatePath) {
                if (!n.isBandwidth && n.fallbackCur != null) {
                    if (n.current(values) != null) {
                        val livePaths = listOfNotNull(n.cur, n.fallbackCur)
                        add(TunableSpec("ddr.current", cur, "Current frequency", ValueKind.FREQ, group,
                            readOnly = true, allowBoot = false, freqUnit = FreqUnit.KHZ,
                            readDependencies = livePaths,
                            reader = Reader { access -> n.current(access.readMany(livePaths))?.toString() }))
                    }
                } else {
                    control("ddr.current", n.cur, if (n.isBandwidth) "Current bandwidth vote" else "Current frequency",
                        group, readOnly = true, boot = false)?.let(::add)
                }
                val minLabel = if (n.isBandwidth) "Minimum bandwidth vote" else "Minimum ${if (n.isDramController) "controller" else "DDR"} frequency"
                val maxLabel = if (n.isBandwidth) "Maximum bandwidth vote" else "Maximum ${if (n.isDramController) "controller" else "DDR"} frequency"
                control("ddr.min", n.min, minLabel, group, choices, "ddr.max")?.let(::add)
                control("ddr.max", n.max, maxLabel, group, choices, "ddr.min", max = true)?.let(::add)
            }
            if (mtk || n.dataRatePath != null) oppFloor(io)?.let(::add)
            if (mtk) legacyDevfreqRelease(io, n)?.let(::add)
        } + qualcomm
    }

    private val legacyOpp = Regex("""\[OPP\s*(\d+)\s*]:\s*\d+\s*uv\s+(\d+)\s+khz""", RegexOption.IGNORE_CASE)

    private suspend fun writeRequest(io: KernelIo, path: String, value: String): WriteOutcome {
        if (!io.priv.ensure()) return WriteOutcome.NoRoot
        val result = io.priv.run("printf '%s\\n' ${q(value)} > ${q(io.file(path).path)}")
        return when {
            result.ok -> WriteOutcome.Applied(null)
            result.code == ShellResult.NO_ROOT -> WriteOutcome.NoRoot
            else -> WriteOutcome.Failed(result.error)
        }
    }

    private suspend fun legacyDevfreqRelease(io: KernelIo, nodes: Nodes): TunableSpec? {
        val dir = nodes.cur?.substringBeforeLast('/') ?: return null
        if (dir.substringAfterLast('/') != "mtk-dvfsrc-devfreq") return null
        val min = "$dir/min_freq"
        val target = "$dir/userspace/set_freq"
        val governor = "$dir/governor"
        // These requests are independent of the interconnect driver's OPP floor.
        if (!io.exists(min)) return null
        return TunableSpec("ddr.release_devfreq", min, "Release previous devfreq floor", ValueKind.CHOICE, "DDR",
            staticChoices = listOf("0"), valueLabels = mapOf("0" to "Release"), allowBoot = false, writeOnly = true,
            note = "Clears the shared devfreq minimum. With userspace, it also lowers that governor's vote to the lowest request level. Other kernel and governor votes can still hold the current rate higher.",
            writer = Writer { access, _, _ ->
                val mode = access.read(governor)
                val cleared = writeRequest(access, min, "0")
                if (cleared is WriteOutcome.Applied && mode == "userspace" && access.exists(target)) {
                    writeRequest(access, target, "0")
                } else cleared
            })
    }

    private suspend fun performancePointCount(io: KernelIo, path: String): Int? {
        val size = withContext(Dispatchers.IO) {
            runCatching { io.file(path).inputStream().use { it.readBytes().size } }.getOrNull()
        } ?: if (io.priv.isRoot) {
            val command = "od -An -v -N257 -tx1 ${q(io.file(path).path)}"
            io.priv.run(command).takeIf { it.ok }?.text?.count { !it.isWhitespace() }?.div(2)
        } else null
        return size?.takeIf { it in 4..256 && it % 4 == 0 }?.div(4)
    }

    private const val dvfsrcDir = "/sys/kernel/helio-dvfsrc"
    private const val ddrTable = "$dvfsrcDir/dvfsrc_ddr_opp_table"
    private val dvfsrcDirs = listOf(dvfsrcDir, "/sys/devices/platform/*dvfsrc*/helio-dvfsrc",
        "/sys/bus/platform/devices/*dvfsrc*")
    private val kbpsOpp = Regex("""\[OPP\s*\d+\s*]:\s*\d+\s*uv\s+(\d+)\s+kbps""")
    private val mbpsOpp = Regex("""\[\d+\s*]:\s*\d+,\s*(\d+)\s+Mbps\s+\[\d+]""")

    // Both the compact DDR table and mtk-dvfsrc-devfreq OPPs export firmware
    // dram_kbps * 1000. cur_freq and max_freq are requests, not hardware rates.
    private fun maxDdrRate(raw: String?): Long? =
        Parse.words(raw).map { it.toLongOrNull() ?: return null }.maxOrNull()?.div(1_000_000)

    private fun maxOppRate(raw: String?): Long? = raw?.lineSequence()?.mapNotNull { line ->
        val row = line.trim()
        // The bracketed value after Mbps is the EMI rate.
        mbpsOpp.matchEntire(row)?.groupValues?.get(1)?.toLongOrNull()
            ?: kbpsOpp.matchEntire(row)?.groupValues?.get(1)?.toLongOrNull()?.div(1000)
            ?: legacyOpp.matchEntire(row)?.groupValues?.get(2)?.toLongOrNull()?.div(1000)
    }?.maxOrNull()

    private suspend fun maxDataRate(io: KernelIo, current: Long, compact: String?, devfreq: String?): Long? {
        fun Long?.valid() = this?.takeIf { it in current..30_000L }
        maxDdrRate(compact).valid()?.let { return it }
        maxDdrRate(devfreq).valid()?.let { return it }

        // Older helpers and kernels without the /sys/kernel link expose the
        // tables on the platform device. No writable floor control is required.
        val paths = io.scan(dvfsrcDirs.flatMap { listOf("$it/dvfsrc_ddr_opp_table", "$it/dvfsrc_opp_table") })
            .map { it.path }.filterNot { it == ddrTable }
        return io.readMany(paths, bounded = true, classified = true).firstNotNullOfOrNull { (path, raw) ->
            if (path.endsWith("/dvfsrc_ddr_opp_table")) maxDdrRate(raw).valid() else maxOppRate(raw).valid()
        }
    }

    private suspend fun oppFloor(io: KernelIo): TunableSpec? {
        val candidates = io.scan(dvfsrcDirs.map { "$it/dvfsrc_req_ddr_opp" })
        for (node in candidates) {
            val path = node.path
            val dir = path.substringBeforeLast('/')
            val tablePath = "$dir/dvfsrc_opp_table"
            val table = io.readMany(listOf(tablePath), bounded = true, classified = true)[tablePath].orEmpty()
            val labels = if (table.startsWith("NUM_VCORE_OPP")) {
                // The driver indexes required-opps, a DT array of big-endian 32-bit phandles.
                val count = performancePointCount(io, "$dir/of_node/required-opps") ?: continue
                (0 until count).associate { it.toString() to "Performance OPP $it" } + ("999" to "Release floor")
            } else {
                val entries = table.lineSequence().mapNotNull { legacyOpp.matchEntire(it.trim()) }.toList()
                if (entries.isEmpty() || entries.any { it.groupValues[1].toIntOrNull() !in 0..15 }) continue
                entries.associate { match -> match.groupValues[1] to "OPP ${match.groupValues[1]}" } + ("16" to "Release floor")
            }
            return TunableSpec("ddr.opp_floor", path, "DDR OPP floor request", ValueKind.CHOICE, "DDR",
                staticChoices = labels.keys.toList(), valueLabels = labels, allowBoot = false, writeOnly = true,
                note = "This is a write-only request. The active DRAM transfer rate is reported separately when available.",
                writer = Writer { access, _, value -> writeRequest(access, path, value) })
        }
        return null
    }

    suspend fun discover(io: KernelIo): Nodes? = io.batch {
        val devices = io.list("/sys/class/devfreq")
        val qualcomm = QualcommBus.discover(io, devices)
        val ddr = qualcomm.firstOrNull { it.name == "DDR" && it.paths.isNotEmpty() }
        val clocks = qualcomm.filter { it.name != "DDR" && it.paths.isNotEmpty() }.map { domain ->
            Clock(ClockDomain.valueOf(domain.name), domain.paths.first(), domain.maxKhz, domain.frequencies,
                minKhz = domain.minKhz, bandwidth = domain.bandwidth, voters = domain.sources)
        }
        if (ddr != null) {
            val dir = ddr.dir
            return@batch Nodes("DDR", ddr.paths.first(), "$dir/available_frequencies".takeIf { ddr.modern },
                "$dir/max_freq".takeIf { ddr.modern && ddr.hasMaxLimit },
                "$dir/min_freq".takeIf { ddr.modern && ddr.hasMinLimit }, ddr.bandwidth,
                availableFrequencies = ddr.frequencies, clocks = clocks, qualcomm = qualcomm)
        }

        val standard = findNodes(io, devices)
        val rate = if (standard == null || standard.isDvfsrc) {
            val readings = io.readMany(dramRatePaths)
            dramRatePaths.firstNotNullOfOrNull { path -> parseDataRate(readings[path])?.let { path to it } }
        } else null
        val ratePath = rate?.first
        val intDevs = devices.filter { intDevice.matches(it) || tensorIntFabric.matches(it) }
        val dsuDevs = devices.filter(dsuDevice::matches)
        val devfreqClockPaths = (intDevs + dsuDevs).distinct().flatMap { dev ->
            val dir = "/sys/class/devfreq/$dev"
            listOf(
                "$dir/exynos_data/exynos_devfreq_get_freq",
                "$dir/cur_freq",
                "$dir/fw_freq",
                "$dir/exynos_data/fw_freq",
                "$dir/available_frequencies",
                "$dir/max_freq",
                "$dir/min_freq",
                "$dir/exynos_data/debug_scaling_devfreq_max",
                "$dir/exynos_data/debug_scaling_devfreq_min",
            )
        }
        val cciPath = "/proc/cpufreq/MT_CPU_DVFS_CCI/cpufreq_freq"
        val nodes = standard ?: Nodes("DDR", ratePath, null, null, null, false)
        val values = io.readMany(
            listOfNotNull(nodes.available, nodes.min, nodes.max, nodes.mifFloor, nodes.mifCeiling, nodes.fallbackCur,
                ddrTable.takeIf { rate != null }) + devfreqClockPaths + cciPath,
        )
        val maxRate = rate?.let { (_, current) ->
            val devfreq = values[nodes.available].takeIf { nodes.name == "mtk-dvfsrc-devfreq" }
            maxDataRate(io, current, values[ddrTable], devfreq)
        }
        fun devfreqClock(domain: ClockDomain, dev: String, defaultUnit: FreqUnit): Clock? {
            val dir = "/sys/class/devfreq/$dev"
            val getFreq = "$dir/exynos_data/exynos_devfreq_get_freq"
            val cur = "$dir/cur_freq"
            val fw = "$dir/fw_freq"
            val exynosFw = "$dir/exynos_data/fw_freq"
            val tableRaw = values["$dir/available_frequencies"]
            val maxRaw = values["$dir/max_freq"]
            val minRaw = values["$dir/min_freq"]
            val debugMaxRaw = values["$dir/exynos_data/debug_scaling_devfreq_max"]
            val debugMinRaw = values["$dir/exynos_data/debug_scaling_devfreq_min"]
            val rawSamples = frequencyTable(tableRaw) + listOfNotNull(
                maxRaw?.toLongOrNull(), minRaw?.toLongOrNull(), values[cur]?.toLongOrNull(),
            ).filter { it > 0 }
            val unit = when {
                rawSamples.any { it >= 10_000_000L } -> FreqUnit.HZ
                defaultUnit == FreqUnit.HZ && rawSamples.none { it in 10_000L until 10_000_000L } -> FreqUnit.HZ
                else -> FreqUnit.KHZ
            }
            val liveCandidates = listOf(getFreq, cur, fw, exynosFw).filter { busRateKhz(values[it], unit) != null }
            val primary = liveCandidates.firstOrNull() ?: return null
            val fallback = liveCandidates.firstOrNull { it != primary }
            val supported = busTableKhz(tableRaw, unit)
            val maxKhz = supported.lastOrNull()
                ?: busRateKhz(maxRaw, unit)
                ?: busRateKhz(debugMaxRaw, unit)
            val minKhz = supported.firstOrNull()
                ?: busRateKhz(minRaw, unit)
                ?: busRateKhz(debugMinRaw, unit)
            return Clock(domain, primary, maxKhz = maxKhz, supportedKhz = supported, minKhz = minKhz,
                fallbackPath = fallback, freqUnit = unit)
        }
        val extraClocks = buildList {
            if (annotatedClockKhz(values[cciPath]) != null) {
                add(Clock(ClockDomain.CCI, cciPath))
            }
            intDevs.forEach { dev ->
                val defaultUnit = if (tensorIntFabric.matches(dev)) FreqUnit.HZ else FreqUnit.KHZ
                devfreqClock(ClockDomain.INT, dev, defaultUnit)?.let(::add)
            }
            dsuDevs.forEach { dev ->
                val defaultUnit = if (dev.contains("devfreq_dsu", ignoreCase = true)) FreqUnit.KHZ else FreqUnit.HZ
                devfreqClock(ClockDomain.L3, dev, defaultUnit)?.let(::add)
            }
        }
        val allClocks = (clocks + extraClocks).distinctBy { it.domain }
        if (nodes.cur == null && allClocks.isEmpty() && qualcomm.isEmpty()) return@batch null
        nodes.copy(availableFrequencies = frequencyTable(values[nodes.available]), dataRatePath = ratePath,
            maxDataRate = maxRate, clocks = allClocks, qualcomm = qualcomm,
            min = nodes.min?.takeIf { values[it]?.toLongOrNull() != null },
            max = nodes.max?.takeIf { values[it]?.toLongOrNull() != null },
            mifFloor = nodes.mifFloor?.takeIf { values[it]?.toLongOrNull() != null },
            mifCeiling = nodes.mifCeiling?.takeIf { values[it]?.toLongOrNull() != null },
            fallbackCur = nodes.fallbackCur?.takeIf { values[it]?.toLongOrNull() != null })
    }

    private fun frequencyTable(raw: String?): List<Long> = Parse.longs(raw).filter { it > 0 }.distinct().sorted()

    private val dramRatePaths = listOf("/sys/kernel/thermal/dram_data_rate",
        "/sys/bus/platform/drivers/dramc_drv/dram_data_rate", "/sys/bus/platform/drivers/emi_clk_test/read_dram_data_rate")
    private val dramRate = Regex("""(?:DRAM data rate\s*=\s*)?(\d+)""")

    fun parseDataRate(raw: String?): Long? = raw?.trim()?.let(dramRate::matchEntire)?.groupValues?.get(1)
        ?.toLongOrNull()?.takeIf { it in 1..30_000 }

    private suspend fun findNodes(io: KernelIo, devs: List<String>): Nodes? {
        fun device(name: String, label: String = name, bandwidth: Boolean = false): Nodes {
            val dir = "/sys/class/devfreq/$name"
            return Nodes(label, "$dir/cur_freq", "$dir/available_frequencies", "$dir/max_freq", "$dir/min_freq", bandwidth)
        }
        devs.firstOrNull { it.contains("dvfsrc", true) }?.let {
            return device(it).copy(min = null, max = null)
        }
        // A Samsung-derived MIF device advertises a kHz hardware getter under exynos_data.
        for (name in devs.filter(mifDevice::matches)) {
            val dir = "/sys/class/devfreq/$name"
            val exynos = "$dir/exynos_data"
            val current = "$exynos/exynos_devfreq_get_freq"
            val floor = "$exynos/debug_scaling_devfreq_min"
            val ceiling = "$exynos/debug_scaling_devfreq_max"
            if (io.exists(current) || io.exists(floor) || io.exists(ceiling)) {
                return device(name, "MIF").copy(liveMif = current, mifFloor = floor, mifCeiling = ceiling)
            }
            // This GS101/GS201/Zuma platform device also reports kHz via the devfreq profile.
            if (name == "17000010.devfreq_mif" && io.read("$dir/cur_freq")?.toLongOrNull() != null) {
                return device(name, "MIF")
            }
        }
        // Tensor G5/G6 (Laguna/Malibu) Google Memory Controller (GMC) devfreq devices report Hz.
        val gmc = devs.firstOrNull(tensorGmcPrimary::matches) ?: devs.firstOrNull(tensorGmcIrm::matches)
        if (gmc != null) {
            val dir = "/sys/class/devfreq/$gmc"
            val fw = "$dir/fw_freq".takeIf { io.exists(it) }
            return device(gmc, "DDR").copy(fallbackCur = fw)
        }
        for (name in devs.filter { it.contains("dmc", ignoreCase = true) || it.endsWith(".memory-controller") }) {
            val dir = "/sys/class/devfreq/$name"
            val compatibles = io.read("$dir/device/of_node/compatible").orEmpty().split('\u0000')
            if ("samsung,exynos5422-dmc" in compatibles) return device(name, "DRAM controller")
        }
        val pick = devs.firstOrNull { memoryDevfreq.containsMatchIn(it) && !it.contains("bw", true) && !it.contains("lat", true) }
            ?: devs.firstOrNull { bandwidthDevfreq.containsMatchIn(it) } ?: return null
        return device(pick, bandwidth = bandwidthDevfreq.containsMatchIn(pick))
    }
}
