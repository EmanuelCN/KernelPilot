@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.kernelpilot.monitor

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.kernel.Processes
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.kernel.Wakelocks
import io.github.kernelpilot.monitor.SamplingDemand.Companion.DETAILS
import io.github.kernelpilot.monitor.SamplingDemand.Companion.HISTORY
import io.github.kernelpilot.monitor.SamplingDemand.Companion.READ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Samples with their monotonic times in ms. NaN marks a reading that was unavailable, never 0. */
class Series(val times: LongArray, val values: FloatArray, val breaks: BooleanArray = BooleanArray(values.size)) {
    val size get() = values.size
    companion object { val EMPTY = Series(LongArray(0), FloatArray(0)) }
}

/** Fixed-size timestamped history for graphs. Snapshots are copies so UI state stays immutable. */
class Ring(private val capacity: Int) {
    private val t = LongArray(capacity)
    private val data = FloatArray(capacity)
    private val breaks = BooleanArray(capacity)
    private var size = 0
    private var head = 0
    private var previousInterval = 0L

    fun add(time: Long, v: Float, interval: Long = 1000L) {
        val last = t[(head - 1 + capacity) % capacity]
        if (size > 0 && time <= last) return
        val threshold = maxOf(interval, previousInterval) * 5 / 2
        breaks[head] = size > 0 && time - last > threshold
        t[head] = time
        data[head] = if (v.isFinite()) v else Float.NaN
        previousInterval = interval
        head = (head + 1) % capacity
        if (size < capacity) size++
    }

    fun clear() {
        size = 0
        head = 0
        previousInterval = 0
    }

    fun snapshot(): Series {
        val start = (head - size + capacity) % capacity
        val times = LongArray(size)
        val values = FloatArray(size)
        val gaps = BooleanArray(size)
        val first = minOf(size, capacity - start)
        val end = start + first
        t.copyInto(times, startIndex = start, endIndex = end)
        data.copyInto(values, startIndex = start, endIndex = end)
        breaks.copyInto(gaps, startIndex = start, endIndex = end)
        if (first < size) {
            val remaining = size - first
            t.copyInto(times, destinationOffset = first, endIndex = remaining)
            data.copyInto(values, destinationOffset = first, endIndex = remaining)
            breaks.copyInto(gaps, destinationOffset = first, endIndex = remaining)
        }
        if (size > 0) gaps[0] = false
        return Series(times, values, gaps)
    }
}

private fun Ring.published(graph: Boolean): Series = if (graph) snapshot() else Series.EMPTY

data class CoreSample(
    val cpu: Int, val online: Boolean, val freqKhz: Long?, val load: Float?, val history: Series,
    val frequencyHistory: Series, val minKhz: Long?, val maxKhz: Long?,
)
data class CpuSample(
    val cores: List<CoreSample>, val totalLoad: Float?,
    val clusterMax: List<Pair<String, Long?>>,
)
data class GpuSample(
    val load: Float?, val freqKhz: Long?, val maxKhz: Long?, val minKhz: Long?, val history: Series,
    val frequencyIssue: ReadIssue?, val utilizationIssue: ReadIssue?, val frequencyHistory: Series,
    val stackKhz: Long? = null,
    val stackMaxKhz: Long? = null,
    val stackMinKhz: Long? = null,
    val supportedMinKhz: Long? = null,
    val supportedMaxKhz: Long? = null,
    val hasRequestedFloor: Boolean = false,
    val thermalMaxKhz: Long? = null,
)
data class MemSample(val totalKb: Long?, val availKb: Long?, val swapTotalKb: Long?, val swapFreeKb: Long?, val history: Series, val zswap: ZswapSample? = null)
enum class SwapKind { ZRAM, VBSWAP, SWAP }

data class SwapSample(
    val kind: SwapKind, val totalKb: Long, val usedKb: Long,
    val residentBytes: Long?, val history: Series, val compressionSavingsPercent: Float? = null,
    val compressionAlgorithms: String? = null,
)
data class ZswapSample(val poolBytes: Long?, val storedBytes: Long?, val history: Series)
data class SwapSnapshot(val devices: List<SwapSample>, val zswapEnabled: Boolean)
/** [history] holds the transfer rate in MT/s, frequency in kHz, or bandwidth vote in MiB/s. */
data class BusSample(
    val name: String, val curKhz: Long?, val maxKhz: Long?, val minKhz: Long?, val bandwidth: Boolean,
    val history: Series, val dataRate: Long? = null, val clocks: Map<Bus.ClockDomain, Long> = emptyMap(),
    val devfreqMin: Long? = null, val devfreqMax: Long? = null,
    val clockHistories: Map<Bus.ClockDomain, Series> = emptyMap(),
    val bandwidthDomains: Set<Bus.ClockDomain> = emptySet(),
    val reportedVote: Boolean = false,
    internal val nodes: Bus.Nodes? = null,
)
data class IoSample(val busy: Float?, val readBps: Double?, val writeBps: Double?, val readHistory: Series, val writeHistory: Series)
internal data class UfsSample(val device: String, val clockKhz: Long, val maxKhz: Long?, val history: Series)
data class ThermalSample(val zones: List<ThermalReading>)

data class ThermalReading(val zone: Thermal.Zone, val celsius: Float?, val raw: Int? = null)

/** Reuse the same sensor selection as PerfMon when a full thermal snapshot is already available. */
internal fun ThermalSample.cpuTemperature(): Float? {
    val selected = Thermal.cpuZones(zones.map { it.zone }).toSet()
    return zones.asSequence().filter { it.zone in selected }.mapNotNull { it.celsius }.maxOrNull()
}

internal enum class TemperatureOrder {
    DEFAULT, ASCENDING, DESCENDING;

    fun readings(values: List<ThermalReading>): List<ThermalReading> {
        if (this == DEFAULT) return values
        return values.sortedWith(compareBy<ThermalReading> { it.celsius == null }
            .thenBy { if (this == ASCENDING) it.celsius else it.celsius?.let { value -> -value } }
            .thenBy { it.zone.index })
    }
}
data class ProcessSample(val rows: List<Processes.Row>, val available: Boolean)

/**
 * Shared, lazily started sampling. Each stream runs only while something collects it
 * (screens collect with lifecycle awareness), so hidden screens cost nothing. All screens
 * reuse the same stream, so two consumers never double the kernel reads.
 */
class Monitor(
    private val io: KernelIo,
    private val scope: CoroutineScope,
    private val discoverGpu: suspend (Boolean) -> GpuNodes?,
    private val discoverBus: suspend (Boolean) -> Bus.Nodes?,
    private val topology: suspend () -> CpuTopology,
) {

    private companion object {
        val CPU_STAT = listOf("/proc/stat")
        val MEMINFO = listOf("/proc/meminfo")
        val DISKSTATS = listOf("/proc/diskstats")
        val SWAPS_ONLY = listOf("/proc/swaps")
        val SWAPS = listOf("/proc/swaps", "/sys/module/zswap/parameters/enabled")
        const val CPU_CORES = 8
        const val CPU_LOAD = 16
        const val CPU_TOTAL = 32
        const val CPU_CLOCK = 64
        const val CPU_FULL = READ or CPU_CORES or CPU_LOAD or CPU_TOTAL or CPU_CLOCK or DETAILS
        const val PROVIDER_RETRY_MS = 60_000L
    }

    /** Global refresh interval in ms (Settings / PerfMon). */
    val intervalMs = MutableStateFlow(1000L)
    private val reads = MonitoringReads(io, scope)
    private val rootAccess = io.priv.state.map { io.priv.isRoot }.distinctUntilChanged()

    private fun <T> ticker(
        minIntervalMs: Long = 250,
        firstIntervalMs: Long? = null,
        onResume: () -> Unit = {},
        block: suspend () -> T,
    ): SharedFlow<T> =
        intervalMs.combine(rootAccess) { ms, _ -> ms }.flatMapLatest { ms ->
            flow {
                val interval = ms.coerceAtLeast(minIntervalMs)
                var priming = firstIntervalMs != null
                while (true) {
                    val start = SystemClock.elapsedRealtime()
                    emit(block())
                    val next = if (priming) start + checkNotNull(firstIntervalMs).coerceAtMost(interval)
                        else nextSamplingDeadline(start, interval)
                    delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(100L))
                    priming = false
                }
            }
        }.onStart { onResume() } // Clear chart history after a pause while the numeric snapshot still replays.
            .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 1500, replayExpirationMillis = 0), replay = 1)

    private fun <T> stream(
        demand: Int = READ or DETAILS,
        firstIntervalMs: Long? = null,
        onResume: () -> Unit,
        sample: suspend (Int) -> T,
    ): SampleStream<T> = SampleStream(scope, demand,
        { block -> ticker(firstIntervalMs = firstIntervalMs, onResume = onResume, block = block) }, sample)

    /** Forgets discovered nodes (root access changed what is visible); the next sample finds them again. */
    fun invalidate() {
        gpuResolved = false
        busResolved = false
        ufsResolved = false
        gpuMisses = 0
        busMisses = 0
        ufsResolvedAt = -PROVIDER_RETRY_MS
        zones = null
        ioDevs = null
        cpuTemperatureReader.invalidate()
    }

    // ---- CPU ----
    private val coreRings = HashMap<Int, Ring>()
    private val coreFrequencies = HashMap<Int, Ring>()
    private var prevCpuAt: Long? = null
    private var prevStat: Map<String, Parse.CpuTimes> = emptyMap()

    private data class CoreNodes(val id: Int, val freq: String, val online: String, val stat: String)
    private data class PolicyNodes(val name: String, val min: String, val max: String)
    private class CpuPlan(val topology: CpuTopology) {
        val cores = topology.possible.map { CoreNodes(it, Cpu.curFreqPath(it), Cpu.onlinePath(it), "cpu$it") }
        val policies = topology.clusters.associate { it.dir to
            PolicyNodes(it.name, "${it.dir}/scaling_min_freq", "${it.dir}/scaling_max_freq") }
        val corePaths = cores.flatMap { listOf(it.freq, it.online) }
        val full = corePaths + policies.values.flatMap { listOf(it.min, it.max) } + "/proc/stat"
        val loads = corePaths + "/proc/stat"
        val onlineLoads = cores.map { it.online } + "/proc/stat"
    }
    private var cpuPlan: CpuPlan? = null

    private val cpuStream = stream(CPU_FULL, firstIntervalMs = 250, onResume = {
        coreRings.clear()
        coreFrequencies.clear()
        prevCpuAt = null
        prevStat = emptyMap()
    }) { demand ->
        val perCore = demand and CPU_CORES != 0
        val perCoreLoad = demand and CPU_LOAD != 0
        val bounds = demand and DETAILS != 0
        val clockNeeded = demand and CPU_CLOCK != 0
        val statNeeded = demand and CPU_TOTAL != 0 || perCoreLoad
        val graph = demand and HISTORY != 0
        val plan = if (perCore) {
            val topo = topology()
            cpuPlan?.takeIf { it.topology === topo } ?: CpuPlan(topo).also { cpuPlan = it }
        } else null
        val paths = when {
            plan == null -> CPU_STAT
            bounds -> plan.full
            !clockNeeded -> plan.onlineLoads
            statNeeded -> plan.loads
            else -> plan.corePaths
        }
        val v = reads.read(paths)
        // The online file is absent on some kernels. CPU 0 is always the existing
        // fallback; other cores need their clock only when online status is unavailable.
        val fallbackCores = if (!clockNeeded && plan != null) {
            plan.cores.filter { it.id != 0 && v[it.online] == null }.map { it.freq }
        } else emptyList()
        val fallback = reads.read(fallbackCores)
        val now = SystemClock.elapsedRealtime()
        val interval = intervalMs.value
        val stat = if (statNeeded) Parse.procStat(v["/proc/stat"], aggregateOnly = !perCoreLoad) else emptyMap()
        val previous = if (prevCpuAt?.let { now - it <= interval * 5 / 2 } == true) prevStat else emptyMap()
        val cores = plan?.cores.orEmpty().map { core ->
            val c = core.id
            val freq = (v[core.freq] ?: fallback[core.freq])?.toLongOrNull()?.takeIf { it > 0 }
            // Even load-only subscribers need frequency when the online node is absent.
            val online = v[core.online]?.let { it == "1" } ?: (freq != null || c == 0)
            val load = if (online && perCoreLoad) Parse.load(previous[core.stat], stat[core.stat]) else null
            val ring = if (perCoreLoad) coreRings.getOrPut(c) { Ring(30) }.also {
                it.add(now, load ?: Float.NaN, interval)
            } else null
            val current = freq.takeIf { online }
            val clocks = if (clockNeeded) coreFrequencies.getOrPut(c) { Ring(30) }.also {
                it.add(now, current?.toFloat() ?: Float.NaN, interval)
            } else null
            val cluster = if (bounds) plan?.topology?.clusterOf(c) else null
            val policy = cluster?.let { plan?.policies?.get(it.dir) }
            val min = cluster?.let { v[policy?.min]?.toLongOrNull()?.takeIf { it > 0 } ?: it.minKhz ?: it.frequencies.firstOrNull() }
            val max = cluster?.let { v[policy?.max]?.toLongOrNull()?.takeIf { it > 0 } ?: it.maxKhz ?: it.frequencies.lastOrNull() }
            CoreSample(c, online, current, load, if (graph && ring != null) ring.snapshot() else Series.EMPTY,
                clocks?.published(graph) ?: Series.EMPTY, min, max)
        }
        val total = Parse.load(previous["cpu"], stat["cpu"])
        if (statNeeded) {
            prevStat = stat
            prevCpuAt = now
        }
        val clusterMax = if (bounds) plan?.policies?.values.orEmpty().map { policy ->
            policy.name to v[policy.max]?.toLongOrNull()?.takeIf { it > 0 }
        } else emptyList()
        CpuSample(cores, total, clusterMax)
    }

    val cpu = cpuStream.graphs
    internal val cpuReadings = cpuStream.readings()
    internal val recordingCpu = cpuStream.readings(READ or CPU_CORES or CPU_LOAD or CPU_TOTAL or CPU_CLOCK)
    internal fun overlayCpu(frequency: Boolean, load: Boolean): Flow<CpuSample> = cpuStream.readings(
        if (!frequency && !load) READ or CPU_TOTAL else READ or CPU_CORES or
            (if (load) CPU_LOAD else 0) or (if (frequency) CPU_CLOCK else 0),
    )

    // ---- GPU ----
    @Volatile private var gpuNodes: GpuNodes? = null
    @Volatile private var gpuWasRoot = false

    fun cachedGpuNodes(): GpuNodes? = gpuNodes.takeIf { gpuWasRoot == io.priv.isRoot }
    @Volatile private var gpuResolved = false
    private var gpuResolvedAt = 0L
    @Volatile private var gpuMisses = 0
    private var gpuRevalidatedAt = -PROVIDER_RETRY_MS
    private val gpuMutex = Mutex()
    suspend fun gpuNodes(): GpuNodes? = gpuMutex.withLock {
        val root = io.priv.isRoot
        val now = SystemClock.elapsedRealtime()
        val refresh = gpuMisses >= 3 && now - gpuRevalidatedAt >= PROVIDER_RETRY_MS
        if (!gpuResolved || gpuWasRoot != root || now - gpuResolvedAt >= PROVIDER_RETRY_MS || refresh) {
            gpuNodes = discoverGpu(refresh)
            if (refresh) gpuRevalidatedAt = now
            gpuMisses = 0
            gpuWasRoot = root
            gpuResolvedAt = now
            gpuResolved = true
        }
        gpuNodes
    }

    private val gpuRing = Ring(60)
    private val gpuFrequencies = Ring(60)
    private class GpuPlan(val nodes: GpuNodes, val rooted: Boolean) {
        val frequencyPaths = nodes.frequencyPaths
        val loadReader = Gpu.LoadReader(nodes)
        val current = loadReader.paths + (if (nodes.adapter == GpuAdapter.KGSL) listOfNotNull(nodes.curFreq)
            else frequencyPaths)
        val detailed = current + listOfNotNull(nodes.maxLimit, nodes.minLimit, nodes.thermalLimit, nodes.gmuConstraints)
    }
    private var gpuPlan: GpuPlan? = null

    private val gpuStream = stream<GpuSample?>(onResume = {
        gpuRing.clear()
        gpuFrequencies.clear()
        gpuPlan = null
    }) { demand ->
        val n = gpuNodes() ?: run {
            gpuPlan = null
            return@stream null
        }
        val graph = demand and HISTORY != 0
        val detailed = demand and DETAILS != 0
        val plan = gpuPlan?.takeIf { it.nodes == n && it.rooted == gpuWasRoot }
            ?: GpuPlan(n, gpuWasRoot).also { gpuPlan = it }
        val v = reads.read(if (detailed) plan.detailed else plan.current)
        val load = plan.loadReader.read(v, reads::read)
        val stackClock = Gpu.stackClock(v[Gpu.STATUS])
        val split = Gpu.hasStackDomain(n, v[Gpu.STATUS])
        val clocks = if (split) listOf(Gpu.STATUS) else plan.frequencyPaths
        val frequency = if (n.adapter == GpuAdapter.KGSL) Gpu.readKgslClock(io, n, v[n.curFreq], reads::read)
            else Gpu.readClockKhz(n, clocks, v)
        val stack = if (split) stackClock
            ?: plan.frequencyPaths.firstNotNullOfOrNull { if (Gpu.isGedClock(it)) Gpu.freqToSample(it, v[it]) else null } else null
        fun issue(paths: List<String>, fallback: ReadIssue?): ReadIssue =
            when {
                paths.any { !v[it].isNullOrBlank() && v[it] != "0" } -> ReadIssue.INVALID
                fallback != null -> fallback
                paths.isEmpty() -> ReadIssue.MISSING
                else -> ReadIssue.IO
            }
        val missing = (frequency == null && plan.frequencyPaths.isNotEmpty()) ||
            (load == null && (n.utilizationPaths.isNotEmpty() || n.adapter == GpuAdapter.MEDIATEK_GED ||
                n.adapter == GpuAdapter.SAMSUNG_GED))
        gpuMisses = if (missing) (gpuMisses + 1).coerceAtMost(3) else 0
        val limits = if (detailed) Gpu.monitorLimits(n, v) else null
        val now = SystemClock.elapsedRealtime()
        gpuRing.add(now, load ?: Float.NaN, intervalMs.value)
        gpuFrequencies.add(now, frequency?.toFloat() ?: Float.NaN, intervalMs.value)
        GpuSample(load, frequency, limits?.maxKhz, limits?.minKhz, gpuRing.published(graph),
            if (frequency == null) issue(clocks, n.frequencyIssue) else null,
            if (load == null && !plan.loadReader.hasBaseline) issue(n.utilizationPaths, n.utilizationIssue) else null,
            gpuFrequencies.published(graph),
            stackKhz = stack, stackMaxKhz = limits?.stackMaxKhz, stackMinKhz = limits?.stackMinKhz,
            supportedMinKhz = n.hardwareFrequencies.firstOrNull(), supportedMaxKhz = n.hardwareFrequencies.lastOrNull(),
            hasRequestedFloor = n.hasRequestedFloor, thermalMaxKhz = limits?.thermalMaxKhz)

    }

    val gpu = gpuStream.graphs
    internal val gpuReadings = gpuStream.readings()
    internal val overlayGpu = gpuStream.readings(READ)

    // ---- Memory ----
    private val memRing = Ring(60)
    private val zswapRing = Ring(60)
    private val memoryStream = stream(READ, onResume = { memRing.clear(); zswapRing.clear() }) { demand ->
        val graph = demand and HISTORY != 0
        val m = Parse.meminfo(reads.read(MEMINFO)["/proc/meminfo"])
        val total = m["MemTotal"]; val avail = Parse.availableMemoryKb(m)
        memRing.add(SystemClock.elapsedRealtime(), if (total != null && avail != null && total > 0) (total - avail).toFloat() / total * 100f else Float.NaN, intervalMs.value)
        val pool = m["Zswap"]?.times(1024)
        val stored = m["Zswapped"]?.times(1024)
        val zswap = if (pool != null || stored != null) {
            zswapRing.add(SystemClock.elapsedRealtime(), pool?.toFloat() ?: Float.NaN, intervalMs.value)
            ZswapSample(pool, stored, zswapRing.published(graph))
        } else null
        MemSample(total, avail, m["SwapTotal"], m["SwapFree"], memRing.published(graph), zswap)
    }

    val memory = memoryStream.graphs
    internal val memoryReadings = memoryStream.readings()

    private val swapRings = SwapKind.entries.associateWith { Ring(60) }
    private val swapStream = stream(onResume = { swapRings.values.forEach(Ring::clear) }) { demand ->
        val graph = demand and HISTORY != 0
        val details = demand and DETAILS != 0
        val values = reads.read(if (details) SWAPS else SWAPS_ONLY)
        val entries = Parse.swapDevices(values["/proc/swaps"])
        val zramDirs = if (details) entries.filter { it.kind == Parse.SwapDevice.Kind.ZRAM }
            .map { "/sys/block/" + it.path.substringAfterLast('/') } else emptyList()
        val statPaths = zramDirs.map { "$it/mm_stat" }
        val algorithmPaths = if (graph) zramDirs.map { "$it/comp_algorithm" } else emptyList()
        val compressed = reads.read(statPaths + algorithmPaths)
        val now = SystemClock.elapsedRealtime()
        val devices = SwapKind.entries.mapNotNull { kind ->
            val group = entries.filter { it.kind.name == kind.name }
            val ring = swapRings.getValue(kind)
            if (group.isEmpty()) {
                ring.clear()
                return@mapNotNull null
            }
            val size = group.sumOf { it.sizeKb }
            val used = group.sumOf { it.usedKb }
            val stats = if (kind == SwapKind.ZRAM) Parse.zramStats(statPaths.map(compressed::get)) else null
            val algorithms = if (kind == SwapKind.ZRAM && algorithmPaths.isNotEmpty()) {
                Parse.zramAlgorithms(algorithmPaths.map(compressed::get))
            } else null
            ring.add(now, used * 100f / size, intervalMs.value)
            SwapSample(kind, size, used, stats?.residentBytes, ring.published(graph),
                stats?.compressionSavingsPercent, algorithms)
        }
        SwapSnapshot(devices, values["/sys/module/zswap/parameters/enabled"].equals("Y", true))
    }

    val swaps = swapStream.graphs
    internal val swapReadings = swapStream.readings()
    internal val recordingSwaps = swapStream.readings(READ)

    // ---- DDR bus ----
    @Volatile private var busNodes: Bus.Nodes? = null

    fun cachedBusNodes(): Bus.Nodes? = busNodes.takeIf { busWasRoot == io.priv.isRoot }
    @Volatile private var busResolved = false
    @Volatile private var busWasRoot = false
    private var busResolvedAt = 0L
    @Volatile private var busMisses = 0
    private var busRevalidatedAt = -PROVIDER_RETRY_MS
    private val busMutex = Mutex()
    suspend fun busNodes(): Bus.Nodes? = busMutex.withLock {
        val root = io.priv.isRoot
        val now = SystemClock.elapsedRealtime()
        val refresh = busMisses >= 3 && now - busRevalidatedAt >= PROVIDER_RETRY_MS
        if (!busResolved || busWasRoot != root || now - busResolvedAt >= PROVIDER_RETRY_MS || refresh) {
            busNodes = discoverBus(refresh)
            if (refresh) busRevalidatedAt = now
            busMisses = 0
            busResolved = true
            busWasRoot = root
            busResolvedAt = now
        }
        busNodes
    }

    private val busRing = Ring(60)
    private val busClockRings = Bus.ClockDomain.entries.associateWith { Ring(60) }
    private var busSeriesSource: String? = null
    private class BusPlan(val nodes: Bus.Nodes) {
        // These MIF getters form an ordered fallback. Legacy Qualcomm voters
        // are independent inputs to the peak vote and must all be sampled.
        val mifFallback = listOfNotNull(nodes.cur?.takeIf { nodes.isMif && nodes.liveMif != null && it != nodes.liveMif })
        val current = nodes.currentPaths - mifFallback.toSet()
        val live = current + listOfNotNull(nodes.dataRatePath) + nodes.clocks.flatMap { it.paths }
        val detailed = live + listOfNotNull(nodes.max, nodes.min)
        val bandwidth = nodes.clocks.filter { it.bandwidth }.mapTo(mutableSetOf()) { it.domain }
    }
    private var busPlan: BusPlan? = null

    private val busStream = stream<BusSample?>(onResume = {
        busRing.clear()
        busClockRings.values.forEach(Ring::clear)
    }) { demand ->
        val n = busNodes() ?: return@stream null
        val graph = demand and HISTORY != 0
        val plan = busPlan?.takeIf { it.nodes === n } ?: BusPlan(n).also { busPlan = it }
        val v = reads.read(if (demand and DETAILS != 0) plan.detailed else plan.live)
        val cur = n.current(v) ?: n.current(reads.read(plan.mifFallback))
        val ratePath = n.dataRatePath
        val dataRate = Bus.parseDataRate(v[ratePath])
        val (reportedMin, reportedMax) = n.devfreqBounds(v)
        val min = if (n.isMif) n.hardwareMin else reportedMin ?: n.hardwareMin.takeUnless { n.isDvfsrc }
        val max = if (n.isMif) n.hardwareMax else reportedMax ?: n.hardwareMax.takeUnless { n.isDvfsrc }
        val now = SystemClock.elapsedRealtime()
        val seriesSource = ratePath ?: n.liveMif ?: n.cur
        if (seriesSource != busSeriesSource) {
            busSeriesSource = seriesSource
            busRing.clear()
        }
        val reading = if (ratePath != null) dataRate else cur
        busRing.add(now, reading?.toFloat() ?: Float.NaN, intervalMs.value)
        val clocks = buildMap {
            for (clock in n.clocks) clock.current(v)?.let { put(clock.domain, it) }
        }
        val missingPrimary = if (ratePath != null) dataRate == null else plan.current.isNotEmpty() && cur == null
        val missing = missingPrimary || n.clocks.any { it.domain !in clocks }
        busMisses = if (missing) (busMisses + 1).coerceAtMost(3) else 0
        val histories = if (graph) LinkedHashMap<Bus.ClockDomain, Series>(n.clocks.size) else null
        for (clock in n.clocks) {
            val ring = busClockRings.getValue(clock.domain)
            ring.add(now, clocks[clock.domain]?.toFloat() ?: Float.NaN, intervalMs.value)
            if (histories != null) histories[clock.domain] = ring.snapshot()
        }
        BusSample(n.name, cur, max, min, n.isBandwidth, busRing.published(graph), dataRate, clocks, reportedMin, reportedMax,
            histories.orEmpty(), plan.bandwidth, reportedVote = n.isVote, nodes = n)
    }

    val bus = busStream.graphs
    internal val busReadings = busStream.readings()
    internal val busCurrentReadings = busStream.readings(READ)

    private val ufsMutex = Mutex()
    @Volatile private var ufsHosts = emptyList<Ufs.Host>()
    @Volatile private var ufsResolved = false
    @Volatile private var ufsWasRoot = false
    @Volatile private var ufsResolvedAt = -PROVIDER_RETRY_MS

    internal fun cachedUfsHosts(): List<Ufs.Host>? = ufsHosts.takeIf { ufsResolved && ufsWasRoot == io.priv.isRoot }

    internal suspend fun ufsHosts(): List<Ufs.Host> = ufsMutex.withLock {
        val root = io.priv.isRoot
        val now = SystemClock.elapsedRealtime()
        if (!ufsResolved || ufsWasRoot != root || now - ufsResolvedAt >= PROVIDER_RETRY_MS) {
            ufsHosts = onLane(Lane.DISCOVERY) { Ufs.discover(io) }
            ufsWasRoot = root
            ufsResolved = true
            ufsResolvedAt = now
        }
        ufsHosts
    }

    private val ufsRings = HashMap<String, Ring>()
    private val ufsStream = stream(demand = READ, onResume = ufsRings::clear) { demand ->
        val hosts = ufsHosts()
        val details = demand and DETAILS != 0
        val paths = hosts.flatMap { host ->
            if (host.liveClockPaths.isEmpty()) emptyList()
            else (host.liveClockPaths + listOfNotNull(host.maxClock.takeIf { details })).distinct()
        }
        val values = reads.read(paths)
        val now = SystemClock.elapsedRealtime()
        val graph = demand and HISTORY != 0
        ufsRings.keys.retainAll(hosts.map { it.dir }.toSet())
        hosts.mapNotNull { host ->
            if (host.liveClockPaths.isEmpty()) return@mapNotNull null
            val khz = Ufs.currentClockKhz(host, values)
            val ring = ufsRings.getOrPut(host.dir) { Ring(60) }
            ring.add(now, khz?.toFloat() ?: Float.NaN, intervalMs.value)
            khz?.let {
                UfsSample(
                    host.device,
                    it,
                    Ufs.maxClockKhz(host, values).takeIf { details },
                    ring.published(graph),
                )
            }
        }
    }
    internal val ufs = ufsStream.graphs
    internal val ufsReadings = ufsStream.readings(READ or DETAILS)
    internal val overlayUfs = ufsStream.readings(READ)

    // ---- I/O ----
    private var prevIo: Pair<Long, Map<String, Parse.BlockStat>>? = null
    private val readRing = Ring(60)
    private val writeRing = Ring(60)
    @Volatile private var ioDevs: List<String>? = null
    val blockIo: SharedFlow<IoSample> = ticker(onResume = {
        readRing.clear()
        writeRing.clear()
        prevIo = null
    }) {
        var prev = prevIo
        if (prev == null) {
            val baseline = diskStats()
            if (baseline.isNotEmpty()) {
                prev = SystemClock.elapsedRealtime() to baseline
                delay(250)
            }
        }
        val stats = diskStats()
        val now = SystemClock.elapsedRealtime()
        prevIo = now to stats
        if (prev == null || now - prev.first > intervalMs.value.coerceAtLeast(250) * 5 / 2 || stats.isEmpty() || prev.second.keys != stats.keys) {
            readRing.add(now, Float.NaN, intervalMs.value); writeRing.add(now, Float.NaN, intervalMs.value)
            return@ticker IoSample(null, null, null, readRing.snapshot(), writeRing.snapshot())
        }
        val dtMs = (now - prev.first).coerceAtLeast(1)
        var rd = 0L; var wr = 0L; var busy = 0f; var reset = false
        for ((d, s) in stats) {
            val p = prev.second[d] ?: continue
            // Counters only go down when a device was re-added or wrapped: that interval is unknown, not idle.
            if (s.sectorsRead < p.sectorsRead || s.sectorsWritten < p.sectorsWritten || s.ioTicksMs < p.ioTicksMs) { reset = true; continue }
            rd += s.sectorsRead - p.sectorsRead
            wr += s.sectorsWritten - p.sectorsWritten
            busy = maxOf(busy, ((s.ioTicksMs - p.ioTicksMs).toFloat() / dtMs * 100f).coerceAtMost(100f))
        }
        val rBps = if (reset) null else rd * 512.0 * 1000 / dtMs
        val wBps = if (reset) null else wr * 512.0 * 1000 / dtMs
        readRing.add(now, rBps?.toFloat() ?: Float.NaN, intervalMs.value); writeRing.add(now, wBps?.toFloat() ?: Float.NaN, intervalMs.value)
        IoSample(if (reset) null else busy, rBps, wBps, readRing.snapshot(), writeRing.snapshot())
    }

    private suspend fun diskStats(): Map<String, Parse.BlockStat> {
        Parse.diskStats(reads.read(DISKSTATS)["/proc/diskstats"]).takeIf { it.isNotEmpty() }?.let { return it }
        val devices = ioDevs ?: io.list("/sys/block").filter(Parse::isMonitoredDisk).also { ioDevs = it }
        val values = reads.read(devices.map { "/sys/block/$it/stat" })
        return devices.mapNotNull { name ->
            Parse.blockStat(values["/sys/block/$name/stat"])?.let { name to it }
        }.toMap()
    }

    // ---- Thermal ----
    @Volatile private var zones: List<Thermal.Zone>? = null
    suspend fun thermalZones(): List<Thermal.Zone> = zones ?: Thermal.zones(io).also { zones = it }
    val thermal: SharedFlow<ThermalSample> = ticker(minIntervalMs = 1000) {
        val z = thermalZones()
        val v = reads.read(z.map { it.tempPath })
        ThermalSample(z.map { zone ->
            val raw = v[zone.tempPath]
            if (zone.unit == Thermal.Unit.CELSIUS) ThermalReading(zone, Parse.temperatureC(raw))
            else ThermalReading(zone, null, raw?.trim()?.toIntOrNull())
        })
    }

    private val cpuTemperatureReader = CpuTemperatureReader(io, ::thermalZones, reads::read)

    /** Hottest CPU zone at the overlay's cadence. Full thermal samples retain their 1 s floor. */
    internal val cpuTemperature = ticker { cpuTemperatureReader.read() }

    // ---- Wakelocks (slow changing) ----
    val wakelocks: SharedFlow<Wakelocks.Snapshot> = rootAccess.flatMapLatest {
        flow {
            while (true) {
                val sample = Wakelocks.read(io)
                emit(sample)
                delay(if (sample.status == Wakelocks.Status.AVAILABLE) 10_000L else 30_000L)
            }
        }
    }.shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 1500, replayExpirationMillis = 0), replay = 1)

    // ---- Processes ----
    private var procPrevTotal: Long? = null
    private var procPrev: Map<Int, Processes.Stat> = emptyMap()
    private data class ProcessIdentity(val pid: Int, val start: Long, val comm: String)
    private val identities = mutableMapOf<ProcessIdentity, Processes.Identity>()
    private val uidPackages = mutableMapOf<Int, List<Processes.Package>>()
    private var metadataAt = Long.MIN_VALUE
    private var packagesAt = Long.MIN_VALUE

    fun processes(sampleMs: Flow<Long>, pm: PackageManager): SharedFlow<ProcessSample> =
        rootAccess.flatMapLatest { granted ->
                flow {
                    if (!granted) {
                        procPrevTotal = null
                        procPrev = emptyMap()
                        identities.clear()
                        uidPackages.clear()
                        metadataAt = Long.MIN_VALUE
                        emit(ProcessSample(emptyList(), false))
                        return@flow
                    }
                    coroutineScope {
                        val interval = sampleMs.map { it.coerceIn(500L, 10_000L) }.stateIn(this)
                        while (true) {
                            val start = SystemClock.elapsedRealtime()
                            val priming = procPrevTotal == null
                            val sample = sampleProcesses(pm, start)
                            if (sample.available || priming) emit(sample)
                            val earliest = SystemClock.elapsedRealtime() + 100
                            if (priming && sample.available) {
                                delay((maxOf(start + 500, earliest) - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                            } else {
                                // Recalculate the deadline when the preference changes without cancelling a sample.
                                while (true) {
                                    val current = interval.value
                                    val remaining = maxOf(start + current, earliest) - SystemClock.elapsedRealtime()
                                    if (remaining <= 0 || withTimeoutOrNull(remaining) { interval.first { it != current } } == null) break
                                }
                            }
                        }
                    }
                }
            }.shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 1500, replayExpirationMillis = 0), replay = 1)

    private suspend fun sampleProcesses(pm: PackageManager, now: Long): ProcessSample {
        if (!io.priv.isRoot) return ProcessSample(emptyList(), false)
        val r = io.priv.run(Processes.SCRIPT, timeoutMs = 5000)
        // The glob can include processes that exit before cat opens their stat file.
        if (r.code < 0 || r.out.isEmpty()) return ProcessSample(emptyList(), false)
        val total = Parse.procStat(r.out.first())["cpu"]?.total ?: return ProcessSample(emptyList(), false)
        val stats = r.out.drop(1).mapNotNull(Processes::parseStat)
        val rows = Processes.rows(procPrevTotal, total, procPrev, stats, android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE))
        procPrevTotal = total
        procPrev = stats.associateBy { it.pid }
        identities.keys.removeAll { key -> procPrev[key.pid]?.let { it.startTicks == key.start && it.name == key.comm } != true }
        if (metadataAt == Long.MIN_VALUE || now - metadataAt >= 5_000 && rows.any {
                ProcessIdentity(it.pid, it.startTicks, it.name) !in identities
            }) {
            metadataAt = now
            val metadata = io.priv.run("ps -A -o PID,UID,ARGS", timeoutMs = 3000)
            for (identity in metadata.out.mapNotNull(Processes::parseIdentity)) {
                val current = procPrev[identity.pid] ?: continue
                identities[ProcessIdentity(current.pid, current.startTicks, current.name)] = identity
            }
        }
        if (packagesAt == Long.MIN_VALUE || now - packagesAt >= 60_000) {
            uidPackages.clear()
            packagesAt = now
        }
        return ProcessSample(rows.map { row ->
            val identity = identities[ProcessIdentity(row.pid, row.startTicks, row.name)] ?: return@map row
            val packages = uidPackages.getOrPut(identity.uid) {
                runCatching { pm.getPackagesForUid(identity.uid).orEmpty() }.getOrDefault(emptyArray()).mapNotNull { name ->
                    runCatching { pm.getApplicationInfo(name, 0) }.getOrNull()?.let { app ->
                        Processes.Package(name, app.processName,
                            app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
                    }
                }
            }
            row.copy(name = identity.command.ifBlank { row.name }, uid = identity.uid,
                category = Processes.classify(identity, packages))
        }, true)
    }
}

/** Reads the same CPU zones in the monitor UI and in the notification process. */
internal class CpuTemperatureReader(
    private val io: KernelIo,
    private val zones: suspend () -> List<Thermal.Zone> = { Thermal.zones(io) },
    private val readNodes: suspend (Collection<String>) -> Map<String, String?> = io::readMonitoring,
) {
    @Volatile private var cpuZones: List<String>? = null

    fun invalidate() { cpuZones = null }

    suspend fun read(): Float? {
        val cpu = cpuZones ?: Thermal.cpuZones(zones()).map { it.tempPath }.also { cpuZones = it }
        if (cpu.isEmpty()) return null
        val values = readNodes(cpu)
        return cpu.asSequence().mapNotNull { Parse.temperatureC(values[it]) }.maxOrNull()
    }
}
