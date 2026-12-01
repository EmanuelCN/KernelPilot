@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.kernelpilot.monitor

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.ReadIssue
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.kernel.Processes
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.Wakelocks
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    val residentBytes: Long?, val history: Series,
)
data class ZswapSample(val poolBytes: Long?, val storedBytes: Long?, val history: Series)
data class SwapSnapshot(val devices: List<SwapSample>, val zswapEnabled: Boolean)
/** [history] holds the current frequency in kHz or bandwidth vote in MiB/s. */
data class BusSample(
    val name: String, val curKhz: Long?, val maxKhz: Long?, val minKhz: Long?, val bandwidth: Boolean,
    val history: Series, val dataRate: Long? = null, val clocks: Map<Bus.ClockDomain, Long> = emptyMap(),
    val devfreqMin: Long? = null, val devfreqMax: Long? = null,
    val clockHistories: Map<Bus.ClockDomain, Series> = emptyMap(),
    val bandwidthDomains: Set<Bus.ClockDomain> = emptySet(),
    val reportedVote: Boolean = false,
)
data class IoSample(val busy: Float?, val readBps: Double?, val writeBps: Double?, val readHistory: Series, val writeHistory: Series)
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
    private val discoverGpu: suspend () -> GpuNodes?,
    private val discoverBus: suspend () -> Bus.Nodes?,
    private val topology: suspend () -> CpuTopology,
) {

    /** Global refresh interval in ms (Settings / PerfMon). */
    val intervalMs = MutableStateFlow(1000L)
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
                var cadence = firstIntervalMs?.coerceAtMost(interval) ?: interval
                while (true) {
                    val start = SystemClock.elapsedRealtime()
                    emit(block())
                    delay((cadence - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(100L))
                    cadence = interval
                }
            }
        }.onStart { onResume() } // Clear chart history after a pause while the numeric snapshot still replays.
            .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 1500, replayExpirationMillis = 0), replay = 1)

    /** Forgets discovered nodes (root access changed what is visible); the next sample finds them again. */
    fun invalidate() {
        gpuResolved = false; busResolved = false; zones = null; ioDevs = null
    }

    // ---- CPU ----
    private val coreRings = HashMap<Int, Ring>()
    private val coreFrequencies = HashMap<Int, Ring>()
    private var prevCpuAt: Long? = null
    private var prevStat: Map<String, Parse.CpuTimes> = emptyMap()

    val cpu: SharedFlow<CpuSample> = ticker(firstIntervalMs = 250, onResume = {
        coreRings.clear()
        coreFrequencies.clear()
        prevCpuAt = null
        prevStat = emptyMap()
    }) {
        val topo = topology()
        val cpus = topo.possible
        val limitPaths = topo.clusters.flatMap { listOf("${it.dir}/scaling_min_freq", "${it.dir}/scaling_max_freq") }
        val paths = cpus.flatMap { listOf(Cpu.curFreqPath(it), Cpu.onlinePath(it)) } + limitPaths + "/proc/stat"
        val v = io.readMany(paths)
        val now = SystemClock.elapsedRealtime()
        val interval = intervalMs.value
        val stat = Parse.procStat(v["/proc/stat"])
        val previous = if (prevCpuAt?.let { now - it <= interval * 5 / 2 } == true) prevStat else emptyMap()
        val cores = cpus.map { c ->
            val freq = v[Cpu.curFreqPath(c)]?.toLongOrNull()?.takeIf { it > 0 }
            val online = v[Cpu.onlinePath(c)]?.trim()?.let { it == "1" } ?: (freq != null || c == 0)
            val load = if (online) Parse.load(previous["cpu$c"], stat["cpu$c"]) else null
            val ring = coreRings.getOrPut(c) { Ring(30) }
            val clocks = coreFrequencies.getOrPut(c) { Ring(30) }
            val current = freq.takeIf { online }
            ring.add(now, load ?: Float.NaN, interval)
            clocks.add(now, current?.toFloat() ?: Float.NaN, interval)
            val cluster = topo.clusterOf(c)
            val min = cluster?.let { v["${it.dir}/scaling_min_freq"]?.toLongOrNull()?.takeIf { it > 0 } ?: it.minKhz ?: it.frequencies.firstOrNull() }
            val max = cluster?.let { v["${it.dir}/scaling_max_freq"]?.toLongOrNull()?.takeIf { it > 0 } ?: it.maxKhz ?: it.frequencies.lastOrNull() }
            CoreSample(c, online, current, load, ring.snapshot(), clocks.snapshot(), min, max)
        }
        val total = Parse.load(previous["cpu"], stat["cpu"])
        prevStat = stat
        prevCpuAt = now
        val clusterMax = topo.clusters.map { cluster ->
            cluster.name to v["${cluster.dir}/scaling_max_freq"]?.toLongOrNull()?.takeIf { it > 0 }
        }
        CpuSample(cores, total, clusterMax)
    }

    // ---- GPU ----
    @Volatile private var gpuNodes: GpuNodes? = null
    @Volatile private var gpuWasRoot = false

    fun cachedGpuNodes(): GpuNodes? = gpuNodes.takeIf { gpuWasRoot == io.priv.isRoot }
    @Volatile private var gpuResolved = false
    private var gpuResolvedAt = 0L
    private val gpuMutex = Mutex()
    suspend fun gpuNodes(): GpuNodes? = gpuMutex.withLock {
        val root = io.priv.isRoot
        val now = SystemClock.elapsedRealtime()
        if (!gpuResolved || gpuWasRoot != root || now - gpuResolvedAt >= 60_000L) {
            gpuNodes = discoverGpu()
            gpuWasRoot = root
            gpuResolvedAt = now
            gpuResolved = true
        }
        gpuNodes
    }

    private val gpuRing = Ring(60)
    private val gpuFrequencies = Ring(60)
    val gpu: SharedFlow<GpuSample?> = ticker(onResume = {
        gpuRing.clear()
        gpuFrequencies.clear()
    }) {
        val n = gpuNodes() ?: return@ticker null
        val primaryPaths = if (n.adapter == GpuAdapter.KGSL) listOfNotNull(n.curFreq) else n.frequencyPaths
        val v = io.readMany(primaryPaths + n.utilizationPaths +
            listOfNotNull(n.maxLimit, n.minLimit, n.thermalLimit, n.gmuConstraints))
        val load = n.utilizationPaths.firstNotNullOfOrNull { Gpu.parseBusy(n, it, v[it]) }
        val stackClock = Gpu.stackClock(v[Gpu.STATUS])
        val split = Gpu.hasStackDomain(n, v[Gpu.STATUS])
        val clocks = if (split) n.frequencyPaths.filter { it == Gpu.STATUS } else n.frequencyPaths
        val frequency = if (n.adapter == GpuAdapter.KGSL) Gpu.readKgslClock(io, n, v[n.curFreq])
            else clocks.firstNotNullOfOrNull { Gpu.freqToSample(it, v[it]) }
        val stack = if (split) stackClock
            ?: n.frequencyPaths.firstNotNullOfOrNull { if (Gpu.isGedClock(it)) Gpu.freqToSample(it, v[it]) else null } else null
        fun issue(paths: List<String>, fallback: ReadIssue?): ReadIssue =
            when {
                paths.any { !v[it].isNullOrBlank() && v[it] != "0" } -> ReadIssue.INVALID
                fallback != null -> fallback
                paths.isEmpty() -> ReadIssue.MISSING
                else -> ReadIssue.IO
            }
        val limits = Gpu.monitorLimits(n, v)
        val now = SystemClock.elapsedRealtime()
        gpuRing.add(now, load ?: Float.NaN, intervalMs.value)
        gpuFrequencies.add(now, frequency?.toFloat() ?: Float.NaN, intervalMs.value)
        GpuSample(load, frequency, limits.maxKhz, limits.minKhz, gpuRing.snapshot(),
            if (frequency == null) issue(clocks, n.frequencyIssue) else null,
            if (load == null) issue(n.utilizationPaths, n.utilizationIssue) else null, gpuFrequencies.snapshot(),
            stackKhz = stack, stackMaxKhz = limits.stackMaxKhz, stackMinKhz = limits.stackMinKhz,
            supportedMinKhz = n.hardwareFrequencies.firstOrNull(), supportedMaxKhz = n.hardwareFrequencies.lastOrNull(),
            hasRequestedFloor = n.hasRequestedFloor, thermalMaxKhz = limits.thermalMaxKhz)

    }

    // ---- Memory ----
    private val memRing = Ring(60)
    private val zswapRing = Ring(60)
    val memory: SharedFlow<MemSample> = ticker(onResume = { memRing.clear(); zswapRing.clear() }) {
        val m = Parse.meminfo(io.read("/proc/meminfo"))
        val total = m["MemTotal"]; val avail = m["MemAvailable"] ?: m["MemFree"]?.let { it + (m["Cached"] ?: 0) }
        memRing.add(SystemClock.elapsedRealtime(), if (total != null && avail != null && total > 0) (total - avail).toFloat() / total * 100f else Float.NaN, intervalMs.value)
        val pool = m["Zswap"]?.times(1024)
        val stored = m["Zswapped"]?.times(1024)
        val zswap = if (pool != null || stored != null) {
            zswapRing.add(SystemClock.elapsedRealtime(), pool?.toFloat() ?: Float.NaN, intervalMs.value)
            ZswapSample(pool, stored, zswapRing.snapshot())
        } else null
        MemSample(total, avail, m["SwapTotal"], m["SwapFree"], memRing.snapshot(), zswap)
    }

    private val swapRings = SwapKind.entries.associateWith { Ring(60) }
    val swaps: SharedFlow<SwapSnapshot> = ticker(onResume = { swapRings.values.forEach(Ring::clear) }) {
        val zswapEnabled = "/sys/module/zswap/parameters/enabled"
        val values = io.readMany(listOf("/proc/swaps", zswapEnabled))
        val entries = Parse.swapDevices(values["/proc/swaps"])
        val zramStats = entries.filter { it.kind == Parse.SwapDevice.Kind.ZRAM }
            .associate { it.path to "/sys/block/" + it.path.substringAfterLast('/') + "/mm_stat" }
        val compressed = io.readMany(zramStats.values)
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
            val resident = group.mapNotNull { Parse.longs(compressed[zramStats[it.path]]).getOrNull(2) }
                .takeIf { it.size == group.size }?.sum()
            ring.add(now, used * 100f / size, intervalMs.value)
            SwapSample(kind, size, used, resident, ring.snapshot())
        }
        SwapSnapshot(devices, values[zswapEnabled].equals("Y", true))
    }

    // ---- DDR bus ----
    @Volatile private var busNodes: Bus.Nodes? = null

    fun cachedBusNodes(): Bus.Nodes? = busNodes
    @Volatile private var busResolved = false
    private var busWasRoot = false
    private var busResolvedAt = 0L
    private val busMutex = Mutex()
    suspend fun busNodes(): Bus.Nodes? = busMutex.withLock {
        val root = io.priv.isRoot
        val now = SystemClock.elapsedRealtime()
        if (!busResolved || busWasRoot != root || now - busResolvedAt >= 60_000L) {
            busNodes = discoverBus()
            busResolved = true
            busWasRoot = root
            busResolvedAt = now
        }
        busNodes
    }

    private val busRing = Ring(60)
    private val busClockRings = Bus.ClockDomain.entries.associateWith { Ring(60) }
    private var busSeriesSource: String? = null
    val bus: SharedFlow<BusSample?> = ticker(onResume = {
        busRing.clear()
        busClockRings.values.forEach(Ring::clear)
    }) {
        val n = busNodes() ?: return@ticker null
        val v = io.readMany(n.currentPaths + listOfNotNull(n.max, n.min, n.dataRatePath) + n.clocks.flatMap { it.paths })
        val cur = n.current(v)
        val dataRate = Bus.parseDataRate(v[n.dataRatePath])
        val (reportedMin, reportedMax) = n.devfreqBounds(v)
        val min = if (n.isMif) n.hardwareMin else reportedMin ?: n.hardwareMin.takeUnless { n.isDvfsrc }
        val max = if (n.isMif) n.hardwareMax else reportedMax ?: n.hardwareMax.takeUnless { n.isDvfsrc }
        val now = SystemClock.elapsedRealtime()
        val seriesSource = if (dataRate != null || n.isDvfsrc || n.cur == n.dataRatePath) n.dataRatePath else n.cur
        if (seriesSource != busSeriesSource) {
            busSeriesSource = seriesSource
            busRing.clear()
        }
        busRing.add(now, (dataRate ?: cur)?.toFloat() ?: Float.NaN, intervalMs.value)
        val clocks = n.clocks.mapNotNull { clock -> clock.current(v)?.let { clock.domain to it } }.toMap()
        val histories = n.clocks.associate { clock ->
            val ring = busClockRings.getValue(clock.domain)
            ring.add(now, clocks[clock.domain]?.toFloat() ?: Float.NaN, intervalMs.value)
            clock.domain to ring.snapshot()
        }
        BusSample(n.name, cur, max, min, n.isBandwidth, busRing.snapshot(), dataRate, clocks, reportedMin, reportedMax, histories,
            n.clocks.filter { it.bandwidth }.mapTo(mutableSetOf()) { it.domain }, reportedVote = n.isVote)
    }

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
        Parse.diskStats(io.read("/proc/diskstats")).takeIf { it.isNotEmpty() }?.let { return it }
        val devices = ioDevs ?: io.list("/sys/block").filter(Parse::isMonitoredDisk).also { ioDevs = it }
        val values = io.readMany(devices.map { "/sys/block/$it/stat" })
        return devices.mapNotNull { name ->
            Parse.blockStat(values["/sys/block/$name/stat"])?.let { name to it }
        }.toMap()
    }

    // ---- Thermal ----
    @Volatile private var zones: List<Thermal.Zone>? = null
    suspend fun thermalZones(): List<Thermal.Zone> = zones ?: Thermal.zones(io).also { zones = it }
    val thermal: SharedFlow<ThermalSample> = ticker(minIntervalMs = 1000) {
        val z = thermalZones()
        val v = io.readMany(z.map { it.tempPath })
        ThermalSample(z.map { zone ->
            val raw = v[zone.tempPath]
            if (zone.unit == Thermal.Unit.CELSIUS) ThermalReading(zone, Parse.temperatureC(raw))
            else ThermalReading(zone, null, raw?.trim()?.toIntOrNull())
        })
    }

    private val cpuTemperatureReader = CpuTemperatureReader(io, ::thermalZones)

    /** Hottest CPU zone, for the temperature notification and PerfMon. */
    suspend fun cpuTemperature(): Float? = cpuTemperatureReader.read()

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
        sampleMs.combine(rootAccess) { ms, granted -> ms to granted }
            .flatMapLatest { (ms, granted) ->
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
                    val interval = ms.coerceAtLeast(500)
                    while (true) {
                        val start = SystemClock.elapsedRealtime()
                        val priming = procPrevTotal == null
                        val sample = sampleProcesses(pm, start)
                        if (sample.available || priming) emit(sample)
                        val window = if (priming && sample.available) 500L else interval
                        delay((window - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(100))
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
) {
    @Volatile private var cpuZones: List<Thermal.Zone>? = null

    fun invalidate() { cpuZones = null }

    suspend fun read(): Float? {
        val cpu = cpuZones ?: Thermal.cpuZones(zones()).also { cpuZones = it }
        if (cpu.isEmpty()) return null
        val values = io.readMany(cpu.map { it.tempPath })
        return cpu.mapNotNull { Parse.temperatureC(values[it.tempPath]) }.maxOrNull()
    }
}
