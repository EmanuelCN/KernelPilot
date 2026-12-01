package io.github.kernelpilot.monitor.recording

import android.content.Intent
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.monitor.PresentationHistory
import io.github.kernelpilot.monitor.cpuTemperature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

internal enum class RecordingPhase { IDLE, STARTING, RECORDING, SAVING }

internal data class RecorderStatus(
    val target: RecordingTarget? = null,
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val elapsedMs: Long = 0,
    val fps: Float? = null,
    val lastEnd: RecordingEnd? = null,
    val enabled: Boolean = false,
    val systemPanel: Boolean = false,
) {
    val busy get() = phase != RecordingPhase.IDLE
}

internal class PerformanceRecorder(private val graph: AppGraph) {
    val store by lazy { RecordingStore(graph.app) }
    private val current = MutableStateFlow(RecorderStatus())
    val status = current.asStateFlow()
    private var stop: CompletableDeferred<Stop>? = null
    private var attached = false

    internal data class Stop(val timeNs: Long, val reason: RecordingEnd)

    val battery = flow {
        while (true) {
            val before = System.nanoTime()
            val battery = BatteryReader.batteryIntent(graph.app)?.let(BatteryReader::state)?.let {
                it.copy(currentUa = BatteryReader.readCurrent(graph.app, it))
            }
            emit(before to battery)
            delay((1000 - (System.nanoTime() - before) / MILLI_NS).coerceAtLeast(100))
        }
    }.flowOn(Dispatchers.IO).shareIn(graph.scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    // Commands come from the foreground service on the main thread. A session remains
    // alive in the process scope until its journal is finalized, including on dismissal.
    fun attach() {
        if (attached) return
        attached = true
        current.value = current.value.copy(enabled = true)
    }

    fun detach(reason: RecordingEnd) {
        attached = false
        if (current.value.busy) stop(reason)
        current.value = current.value.copy(enabled = false)
    }

    fun toggle() {
        val state = current.value
        if (!attached) return
        if (state.phase == RecordingPhase.RECORDING || state.phase == RecordingPhase.STARTING) {
            stop(RecordingEnd.SAVED)
        } else if (state.phase == RecordingPhase.IDLE) {
            start()
        }
    }

    fun stop(reason: RecordingEnd) {
        val signal = stop ?: return
        if (signal.complete(Stop(System.nanoTime(), reason))) {
            current.value = current.value.copy(phase = RecordingPhase.SAVING, fps = null)
        }
    }

    private fun start() {
        val signal = CompletableDeferred<Stop>()
        stop = signal
        val requested = System.nanoTime()
        val boot = SystemClock.elapsedRealtimeNanos()
        val wallTime = System.currentTimeMillis()
        current.value = RecorderStatus(phase = RecordingPhase.STARTING, enabled = true)
        graph.scope.launch(Dispatchers.Main.immediate) {
            val end = kotlinx.coroutines.withContext(Dispatchers.IO) {
                try {
                    record(requested, boot, wallTime, signal)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e("PerformanceRecorder", "Recording failed", e)
                    RecordingEnd.ERROR
                }
            }
            current.value = current.value.copy(phase = RecordingPhase.IDLE, fps = null, elapsedMs = 0,
                lastEnd = end, enabled = attached, systemPanel = false)
            stop = null
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun record(
        start: Long, boot: Long, wallTime: Long, signal: CompletableDeferred<Stop>,
    ): RecordingEnd {
        val foreground = ForegroundAppSource(graph.priv)
        val first = foreground.read()
        val pkg = first.packageName?.takeUnless { it == graph.app.packageName || first.systemPanel }
            ?: return RecordingEnd.FOCUS_UNAVAILABLE
        val pm = graph.app.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        @Suppress("DEPRECATION")
        val label = runCatching {
            (pm.queryIntentActivities(launcher, 0).firstOrNull()?.loadLabel(pm)
                ?: pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0))).toString()
        }.getOrDefault(pkg)
        val target = RecordingTarget(pkg, label)
        val source = AppFrameSource(graph.priv, pkg)
        current.update { status -> if (status.phase == RecordingPhase.STARTING) status.copy(target = target) else status }
        val topology = graph.topology()
        if (signal.isCompleted) return signal.await().reason
        val clusterNames = topology.clusters.associate { it.cpus.joinToString(",") to it.name }
        val id = store.begin(target, wallTime, "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE}",
            start, boot, cpuClusterNames = clusterNames, clockStepsKhz = recordingClockSteps(topology))
        val accumulator = FrameAccumulator(start)
        var live = PresentationHistory()
        val queue = Channel<TelemetryPoint>(256, BufferOverflow.DROP_OLDEST)
        var confirmed = start
        var duration = 0L
        var lastSource: String? = null
        var end = RecordingEnd.ERROR
        try {
            coroutineScope {
                val telemetry = launch { collectTelemetry(start, topology, queue) }
                var unknownSince: Long? = null
                var panelOpen = false
                var nextCoverageStart = start
                val journal = ArrayList<FrameBatch>(8)
                val deferredTelemetry = ArrayList<TelemetryPoint>()
                var journalSource: String? = null
                var lastWrite = start
                fun flush(through: Long) {
                    while (true) deferredTelemetry.add(queue.tryReceive().getOrNull() ?: break)
                    val ready = deferredTelemetry.filter { it.timeNs <= through - start }.distinctBy { it.timeNs }
                    deferredTelemetry.removeAll { it.timeNs <= through - start }
                    store.append(id, journal, journalSource, ready)
                    journal.clear()
                    journalSource = null
                    lastWrite = through
                }
                fun publish(cutoff: Long, fps: Float?, paused: Boolean = false) {
                    if (!signal.isCompleted) current.update { previous ->
                        if (previous.phase == RecordingPhase.SAVING) previous else previous.copy(
                            target = target, phase = RecordingPhase.RECORDING,
                            elapsedMs = (cutoff - start).coerceAtLeast(0) / MILLI_NS, fps = fps, systemPanel = paused,
                        )
                    }
                }
                suspend fun capture(component: String, limit: Long) {
                    val read = source.read(component, start, limit)
                    val batch = read?.let {
                        accumulator.append(maxOf(it.fromNs, nextCoverageStart), limit, it.presents,
                            lastSource != null && lastSource != it.source)
                    }
                    if (batch != null) {
                        lastSource = read.source
                        journal += batch
                        journalSource = if (journalSource == null || journalSource == read.source) read.source
                            else "Mixed presentation providers"
                    }
                    if (limit - lastWrite >= SECOND_NS) flush(limit)
                    val fps = if (batch != null) live.fps(read.source, batch.frames.map { it.timeNs }, limit - start) else null
                    publish(limit, fps)
                }
                try {
                    while (isActive) {
                        val cycle = System.nanoTime()
                        val stopRequest = if (signal.isCompleted) signal.await() else null
                        val focus = foreground.read()
                        val switched = focus.packageName != null && focus.packageName != pkg
                        if (stopRequest != null) {
                            end = stopRequest.reason
                            if (end == RecordingEnd.SAVED && !switched) {
                                duration = (stopRequest.timeNs - start).coerceAtLeast(0)
                                if (!panelOpen && !focus.systemPanel && focus.component != null) {
                                    delay(((stopRequest.timeNs + FENCE_MARGIN_NS - System.nanoTime()) / MILLI_NS).coerceAtLeast(0))
                                    capture(focus.component, stopRequest.timeNs)
                                }
                            } else if (end == RecordingEnd.SAVED) end = RecordingEnd.APP_SWITCH
                            break
                        }
                        if (switched) {
                            end = RecordingEnd.APP_SWITCH
                            break
                        }
                        if (focus.systemPanel) {
                            // SystemUI can hide the app completely. Keep this session running,
                            // but leave a gap so time under the shade cannot create a false dip.
                            panelOpen = true
                            unknownSince = null
                            if (cycle - lastWrite >= SECOND_NS) flush(cycle)
                            publish(cycle, null, paused = true)
                        } else if (focus.component == null) {
                            if (unknownSince == null) unknownSince = cycle
                            if (cycle - checkNotNull(unknownSince) >= SECOND_NS) {
                                end = RecordingEnd.FOCUS_UNAVAILABLE
                                break
                            }
                        } else {
                            unknownSince = null
                            if (panelOpen) {
                                panelOpen = false
                                nextCoverageStart = cycle
                                live = PresentationHistory()
                            }
                            val limit = (cycle - FENCE_MARGIN_NS).coerceAtLeast(start)
                            confirmed = limit
                            if (limit > nextCoverageStart) capture(focus.component, limit)
                        }
                        val wait = (source.intervalMs - (System.nanoTime() - cycle) / MILLI_NS).coerceAtLeast(25)
                        select<Unit> { signal.onAwait {}; onTimeout(wait) {} }
                    }
                } finally {
                    if (duration == 0L) duration = (confirmed - start).coerceAtLeast(0)
                    telemetry.cancel()
                    flush(start + duration)
                }
            }
        } finally {
            store.finish(id, duration, end, lastSource, recordingClockSteps(
                topology, graph.monitor.cachedGpuNodes(), graph.monitor.cachedBusNodes(),
            ))
        }
        return end
    }

    private suspend fun collectTelemetry(start: Long, topology: CpuTopology, samples: Channel<TelemetryPoint>) = coroutineScope {
        fun emit(values: Map<String, Double>, now: Long = System.nanoTime()) {
            if (now >= start && values.isNotEmpty()) samples.trySend(TelemetryPoint(now - start, values))
        }
        launch {
            graph.monitor.recordingCpu.collect { cpu ->
                emit(buildMap {
                    metric("load.cpu", cpu.totalLoad)
                    metric("freq.cpu", cpu.cores.filter { it.online }.mapNotNull { it.freqKhz }.average())
                    topology.clusters.forEach { cluster ->
                        val cpuIds = cluster.cpus.joinToString(",")
                        val cores = cpu.cores.filter { it.cpu in cluster.cpus && it.online }
                        metric("freq.cluster.$cpuIds", cores.mapNotNull { it.freqKhz }.average())
                        metric("load.cluster.$cpuIds", cores.mapNotNull { it.load }.average())
                    }
                })
            }
        }
        launch {
            graph.monitor.gpuReadings.collect { gpu ->
                if (gpu != null) emit(buildMap {
                    metric("load.gpu", gpu.load)
                    metric("freq.gpu", gpu.freqKhz)
                    metric("freq.gpuStack", gpu.stackKhz)
                    if (gpu.hasRequestedFloor) {
                        metric("freq.gpuFloor", gpu.minKhz)
                        metric("freq.gpuCeiling", gpu.maxKhz)
                        metric("freq.gpuThermalCeiling", gpu.thermalMaxKhz)
                    }
                })
            }
        }
        launch {
            graph.monitor.memoryReadings.collect { memory ->
                emit(buildMap {
                    memory.totalKb?.let { total -> memory.availKb?.let { metric("memory.ram", (total - it) * 1024) } }
                    memory.swapTotalKb?.let { total -> memory.swapFreeKb?.let { metric("memory.swap", (total - it) * 1024) } }
                })
            }
        }
        launch {
            graph.monitor.recordingSwaps.collect { snapshot ->
                val zram = snapshot.devices.filter { it.kind == io.github.kernelpilot.monitor.SwapKind.ZRAM }
                if (zram.isNotEmpty()) emit(mapOf("memory.zram" to zram.sumOf { it.usedKb }.toDouble() * 1024))
            }
        }
        launch {
            graph.monitor.recordingBus.collect { bus ->
                if (bus != null) emit(buildMap {
                    metric(if (bus.bandwidth) "bandwidth.memory" else "freq.memory", bus.curKhz)
                    metric("rate.memory", bus.dataRate)
                    bus.clocks.forEach { (domain, value) ->
                        val unit = if (domain in bus.bandwidthDomains) "bandwidth" else "freq"
                        metric("$unit.bus.${domain.name}", value)
                    }
                })
            }
        }
        launch {
            graph.monitor.thermal.collect { thermal ->
                emit(buildMap {
                    metric("temp.cpu", thermal.cpuTemperature())
                    metric("temp.gpu", thermal.zones.filter { it.zone.category == Thermal.Category.GPU }
                        .mapNotNull { it.celsius }.maxOrNull())
                })
            }
        }
        launch {
            battery.collect { (time, sample) ->
                emit(buildMap {
                    if (sample == null) {
                        put("battery.missing", 1.0)
                    } else {
                        metric("battery.level", sample.level)
                        metric("temp.battery", sample.tempC)
                        if (sample.plugged == 0 && (sample.status == BatteryManager.BATTERY_STATUS_DISCHARGING ||
                                sample.status == BatteryManager.BATTERY_STATUS_NOT_CHARGING)) {
                            metric("battery.power", sample.watts?.takeIf { it <= 0 }?.let { -it })
                        }
                    }
                }, time)
            }
        }
    }

    private fun MutableMap<String, Double>.metric(key: String, value: Number?) {
        value?.toDouble()?.takeIf(Double::isFinite)?.let { put(key, it) }
    }

    private companion object { const val FENCE_MARGIN_NS = 50_000_000L }
}
