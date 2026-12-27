package io.github.kernelpilot

import io.github.kernelpilot.update.AppUpdates

import android.content.Context
import android.os.Build
import android.provider.Settings.Global
import android.util.AtomicFile
import android.util.Log
import android.os.SystemClock
import androidx.core.content.edit
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.shell.LibsuPrivileged
import io.github.kernelpilot.data.BootConfig
import io.github.kernelpilot.data.CustomTunables
import io.github.kernelpilot.data.validBackupValue
import io.github.kernelpilot.data.DisplayRateController
import io.github.kernelpilot.data.GovernorProfiles
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.KernelSourceConfig
import io.github.kernelpilot.data.ProfilesConfig
import io.github.kernelpilot.data.PropConfig
import io.github.kernelpilot.data.PersistentNodeGuard
import io.github.kernelpilot.data.QuickTiles
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.SettingsBackup
import io.github.kernelpilot.kernel.BackgroundCleanup
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CleanupCounts
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.kernel.KernelModules
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.MemoryFlush
import io.github.kernelpilot.kernel.Misc
import io.github.kernelpilot.kernel.PropertyEditor
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.monitor.Monitor
import io.github.kernelpilot.monitor.recording.PerformanceRecorder
import io.github.kernelpilot.monitor.BatteryUsage
import io.github.kernelpilot.monitor.BatteryStatsAccess
import io.github.kernelpilot.monitor.ChargingDiscovery
import io.github.kernelpilot.monitor.ChargingHardware
import io.github.kernelpilot.flash.BootSlotControl
import io.github.kernelpilot.flash.Flasher
import io.github.kernelpilot.scripts.Scripts
import io.github.kernelpilot.flash.FlashOps
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.ui.DestinationPrefetch
import io.github.kernelpilot.ui.SectionCache
import io.github.kernelpilot.ui.screens.PropertyBrowserState
import io.github.kernelpilot.ui.search.AppSearchIndex
import io.github.kernelpilot.ui.screens.dashboardFacts
import io.github.kernelpilot.ui.screens.dashboardKernelVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import io.github.kernelpilot.data.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Process-wide singletons. Plain constructor wiring; no DI framework needed at this size. */
class AppGraph(context: Context) {
    val app: Context = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val priv = LibsuPrivileged()
    internal val displayRates by lazy { DisplayRateController(priv, settings, app) }
    private val startupKernel = runCatching { File("/proc/version").bufferedReader().use { it.readLine() } }.getOrNull()
    private val kernelIdentity = listOf(Build.FINGERPRINT, Build.VERSION.INCREMENTAL,
        System.getProperty("os.version"), startupKernel
    ).joinToString("\u0000")
    val nodeGuard = PersistentNodeGuard(File(app.filesDir, "node-safety.json"), kernelIdentity)
    // Debug builds can read a fixture tree pushed with run-as (app/src/debug/fixtures) so the
    // emulator renders representative hardware through the real readers. Release builds and
    // debug builds without the tree read the real kernel; writes still need root either way.
    private val fixturePrefix = if (BuildConfig.DEBUG) File(app.filesDir, "fixture").takeIf { File(it, "sys").isDirectory }?.path.orEmpty() else ""
    private val monitorExecutable = if (Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a" && android.os.Process.is64Bit()) {
        File(app.applicationInfo.nativeLibraryDir, "libkernelpilot_monitor.so").takeIf(File::isFile)
    } else null
    private val gedExecutable = File(app.applicationInfo.nativeLibraryDir, "libkernelpilot_ged.so").takeIf(File::isFile)
    val io = KernelIo(
        priv,
        prefix = fixturePrefix,
        guard = nodeGuard,
        monitorExecutable = monitorExecutable,
        gedExecutable = gedExecutable,
    )
    val tunables = TunableRepository(io)
    internal val memoryFlush by lazy {
        MemoryFlush(io) {
            if (fixturePrefix.isEmpty()) BackgroundCleanup.request(app, priv) else CleanupCounts(null, null)
        }
    }
    internal val prefetch = DestinationPrefetch()
    internal val kernelModules = KernelModules.Repository(priv)
    val settings = Settings(app)
    internal val appUpdates by lazy { AppUpdates(app, settings) }
    val sections = SectionCache(File(app.cacheDir, "kernel-sections-v4.json"), scope) {
        val moduleNames = File("/sys/module").list()?.sorted()?.joinToString(",").orEmpty()
        "$kernelIdentity\u0000$bootCount\u0000$moduleNames"
    }
    val batteryUsage = BatteryUsage(priv, adb = { BatteryStatsAccess.adbGranted(app) })
    internal val chargingDiscovery = ChargingDiscovery(ChargingHardware(io)::detect)
    private val bootctlExecutable = File(app.applicationInfo.nativeLibraryDir, "libkernelpilot_bootctl.so").takeIf(File::isFile)
    val flasher = Flasher(app, priv)
    val flashOps = FlashOps(app, scope) { flasher.logsDir }
    val bootSlots = BootSlotControl(
        priv,
        flashBusy = { flashOps.current.value?.running == true },
        aidlHelperPath = bootctlExecutable?.absolutePath,
    )

    private fun file(name: String) = File(app.filesDir, name)
    val boot = JsonStore(file("boot.json"), BootConfig.serializer(), BootConfig())
    val custom = JsonStore(file("custom_tunables.json"), CustomTunables.serializer(), CustomTunables())
    val props = JsonStore(file("props.json"), PropConfig.serializer(), PropConfig())
    val governorProfiles = JsonStore(file("governor_profiles.json"), GovernorProfiles.serializer(), GovernorProfiles())
    val profiles = JsonStore(file("profiles.json"), ProfilesConfig.serializer(), ProfilesConfig())
    val tiles = JsonStore(file("tiles.json"), QuickTiles.serializer(), QuickTiles())
    val scripts = Scripts(app, tiles)
    val kernelSource = JsonStore(file("kernel_source.json"), KernelSourceConfig.serializer(), KernelSourceConfig())

    internal val settingsBackup = SettingsBackup(this)

    private val topoMutex = Mutex()
    @Volatile private var topo: CpuTopology? = null
    fun cachedTopology(): CpuTopology? = topo
    private var topoRoot = false
    private var topoIdentity: String? = null
    private var topoAt = 0L

    @Serializable
    private data class TopologyCache(val identity: String, val topology: CpuTopology)

    private val bootCount by lazy { runCatching { Global.getInt(app.contentResolver, Global.BOOT_COUNT) }.getOrDefault(-1) }

    /** Keep stable topology across launches of the same boot and root access tier. Limits are read live. */
    suspend fun topology(refresh: Boolean = false): CpuTopology = topoMutex.withLock {
        val now = SystemClock.elapsedRealtime()
        val root = priv.isRoot
        val identity = sections.identity()
        val cached = topo
        if (!refresh && cached != null && topoRoot == root && topoIdentity == identity &&
            (cached.clusters.isNotEmpty() || now - topoAt < 60_000)) return@withLock cached
        val discovered = withContext(Dispatchers.IO) {
            val file = AtomicFile(File(app.cacheDir, if (root) "cpu-topology-root-v2.json" else "cpu-topology-v2.json"))
            val stored = if (!refresh && bootCount >= 0) runCatching {
                AppJson.decodeFromString<TopologyCache>(file.readFully().decodeToString())
            }.getOrNull()?.takeIf { it.identity == identity }?.topology else null
            stored ?: Cpu.topology(io).also { topology ->
                if (bootCount >= 0 && priv.isRoot == root && topology.clusters.isNotEmpty()) {
                    val snapshot = AppJson.encodeToString(TopologyCache.serializer(), TopologyCache(identity, topology))
                    runCatching {
                        val output = file.startWrite()
                        try {
                            output.write(snapshot.encodeToByteArray())
                            file.finishWrite(output)
                        } catch (e: java.io.IOException) {
                            file.failWrite(output)
                        }
                    }
                }
            }
        }
        topo = discovered
        topoRoot = root
        topoIdentity = identity
        topoAt = now
        discovered
    }

    val monitor = Monitor(io, scope, discoverGpu = { refresh ->
        onLane(Lane.DISCOVERY) { sections.provider("gpu-v2", priv.isRoot, GpuNodes.serializer(), refresh) { Gpu.discover(io) } }
    }, discoverBus = { refresh ->
        onLane(Lane.DISCOVERY) { sections.provider("bus-v3", priv.isRoot, Bus.Nodes.serializer(), refresh) { Bus.discover(io) } }
    }) { topology() }
    internal val activityVisible = MutableStateFlow(false)
    internal val recorder by lazy { PerformanceRecorder(this) }
    val kernelVersion = dashboardKernelVersion(scope, io, startupKernel.takeIf { fixturePrefix.isEmpty() })
    val dashboard = dashboardFacts()
    val processes = monitor.processes(settings.flow(Settings.procSampleMs), app.packageManager)

    /** Kept warm so Live monitor opens on its saved tab in its first frame. */
    val liveMonitorStartTab = settings.flow(Settings.liveMonitorStartTab).stateIn(scope, SharingStarted.Eagerly, 0)
    internal val settingsSnapshot = settings.observe { it }.stateIn(scope, SharingStarted.Eagerly, null)
    internal val formatKernelTweakNames = settings.flow(Settings.formatKernelTweakNames)
        .stateIn(scope, SharingStarted.Eagerly, Settings.formatKernelTweakNames.default)

    init {
        // Everything discovered without root (or with root that is now gone) is wrong now: GPU,
        // bus and thermal nodes, I/O devices, topology and settings sections are found again.
        val initiallyGranted = priv.isRoot
        scope.launch {
            var granted = initiallyGranted
            priv.state.map { it == RootState.GRANTED }.distinctUntilChanged().collect { next ->
                if (next == granted) return@collect
                granted = next
                io.invalidateMonitoring()
                monitor.invalidate()
                sections.clear()
                bootSlots.invalidateCapabilities()
                chargingDiscovery.invalidate()
            }
        }
    }

    private val propertySession by lazy {
        if (bootCount < 0) java.util.UUID.randomUUID().toString() else "$kernelIdentity\u0000$bootCount"
    }
    internal val propertyEditor = PropertyEditor(io, props) { propertySession }
    internal val propertyBrowser = PropertyBrowserState()
    internal val search = AppSearchIndex(this)

    /**
     * On return to the app, look for root again when it may have appeared without a prompt: KernelSU
     * and APatch reveal `su` only once the app is allowed in their manager. A denial is not retried
     * here (Magisk would prompt every time); the Grant button asks again.
     */
    fun onForeground() {
        scope.launch { priv.onForeground() }
    }

    // Local to this kernel. Neither imported settings nor subsequent writes redefine Reset.
    private val originals by lazy {
        app.getSharedPreferences("tunable_originals", Context.MODE_PRIVATE).also {
            val identity = kernelIdentity.replace('\u0000', '\n')
            if (it.getString("kernel", null) != identity)
                it.edit {
                    clear()
                    putString("kernel", identity)
                }
        }
    }

    internal suspend fun originalValue(spec: TunableSpec, current: String?): String? = withContext(Dispatchers.IO) {
        val key = "${spec.id}:${spec.path}"
        synchronized(originals) {
            originals.getString(key, null) ?: current?.takeIf(::validBackupValue)?.also {
                originals.edit { putString(key, it) }
            }
        }
    }

    fun customSpec(path: String, label: String) =
        TunableSpec("custom:$path", path, label, ValueKind.TEXT, "Custom tunables", order = 900,
            deferred = true, allowBoot = false)

    internal suspend fun memoryHardwareSpecs(): List<TunableSpec> =
        Bus.specs(io, monitor.busNodes()) + Ufs.specs(io, monitor.ufsHosts())

    /**
     * Every setting the app can persist, freshly discovered on the running kernel. Boot apply and
     * profiles resolve saved ids against this list; ids that no longer resolve are skipped.
     */
    suspend fun discoverAll(): List<TunableSpec> = io.batch {
        val t = topology(refresh = true)
        val list = ArrayList<TunableSpec>()
        t.clusters.forEach { c -> list += Cpu.freqSpecs(c); list += Cpu.governorSpecs(io, c) }
        list += Cpu.hotplugSpecs(io, t)
        list += Cpu.coreCtlSpecs(io, t)
        list += Gpu.controlSpecs(io, monitor.gpuNodes())
        list += memoryHardwareSpecs()
        io.list("/sys/block").forEach { d ->
            val scheduler = Block.ioschedSpecs(io, d)
            list += Block.schedulerIfPresent(io, d)
            list += Block.queueSpecs(io, d)
            list += scheduler
        }
        list += Memory.specs(io)
        list += Sched.specs(io)
        list += Misc.specs(io, KernelInfo.atLeast(5, 18))
        list += MediaTek.ppmSpecs(io)
        list += Cgroups.specs(io)
        custom.value.items.forEach { list += customSpec(it.path, it.label) }
        list
    }
}

/** Holds only the application context, which lives as long as the process. */
@android.annotation.SuppressLint("StaticFieldLeak")
lateinit var graph: AppGraph
    private set

fun initGraph(context: Context) { if (!::graph.isInitialized) graph = AppGraph(context) }
