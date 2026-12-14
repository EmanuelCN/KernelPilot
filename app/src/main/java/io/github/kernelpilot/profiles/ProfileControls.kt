package io.github.kernelpilot.profiles

import android.os.SystemClock
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.onLane
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.Tunable
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.kernel.XiaomiThermalProfiles
import io.github.kernelpilot.ui.SectionCache

/** The configurator and foreground service share discovery plans, with live values read on demand. */
internal enum class ProfileControls {
    CPU, GPU, BUS, THERMAL, IO;

    private val cacheKey get() = "profile:controls:$name"

    fun cached(graph: AppGraph, rooted: Boolean): List<Tunable>? =
        graph.sections[cacheKey]?.takeIf {
            it.rooted == rooted && it.checkedAt >= 0 && SystemClock.elapsedRealtime() - it.checkedAt in 0 until 2500L
        }?.items

    suspend fun load(graph: AppGraph, rooted: Boolean): List<Tunable> = refresh(graph, rooted, readValues = true).items

    suspend fun specs(graph: AppGraph): List<TunableSpec> = refresh(graph, graph.priv.isRoot, readValues = false).specs

    private suspend fun refresh(graph: AppGraph, rooted: Boolean, readValues: Boolean): SectionCache.Entry =
        onLane(Lane.DISCOVERY) {
            graph.sections.load(cacheKey) {
                val now = SystemClock.elapsedRealtime()
                val identity = graph.sections.identity()
                val generation = graph.sections.generation
                val plan = graph.sections[cacheKey]?.takeIf {
                    it.rooted == rooted && it.identity == identity && now - it.at in 0 until SectionCache.MAX_AGE_MS
                }
                if (plan != null && (!readValues || plan.checkedAt >= 0 && now - plan.checkedAt in 0 until 2500L)) return@load plan
                graph.io.batch {
                    var specs = plan?.specs ?: discover(graph)
                    var items = if (readValues) graph.tunables.load(specs) else emptyList()
                    val readable = plan?.items.orEmpty().filter { it.raw != null }.mapTo(HashSet()) { it.spec.id }
                    val vanished = items.any { it.raw == null && it.spec.id in readable }
                    if (vanished) graph.io.fresh {
                        specs = discover(graph)
                        items = graph.tunables.load(specs)
                    }
                    SectionCache.Entry(
                        specs, emptyMap(), items.filter(::visible),
                        at = if (vanished) now else plan?.at ?: now,
                        checkedAt = if (readValues) SystemClock.elapsedRealtime() else -1L,
                        rooted = rooted, identity = identity,
                    ).also { if (graph.priv.isRoot == rooted) graph.sections.put(cacheKey, it, generation) }
                }
            }
        }

    private suspend fun discover(graph: AppGraph): List<TunableSpec> = when (this) {
        CPU -> {
            val topology = graph.topology()
            topology.clusters.flatMap(Cpu::freqSpecs) + Cpu.hotplugSpecs(graph.io, topology)
        }
        GPU -> Gpu.controlSpecs(graph.io, graph.monitor.gpuNodes()).filter { isGpu(it.id) }
        BUS -> Bus.specs(graph.io, graph.monitor.busNodes()).filter { it.kind == ValueKind.FREQ }
        THERMAL -> listOfNotNull(XiaomiThermalProfiles.profileSpec(graph.io))
        IO -> Block.profileSchedulerSpecs(graph.io)
    }.filter { (it.allowBoot || it.perAppOnly) && !it.readOnly && !it.deferred && !it.writeOnly }

    private fun visible(t: Tunable) = t.availability == Availability.WRITABLE && t.value != null &&
        (this != BUS || t.value in t.choices) && (this != IO || Block.hasActiveScheduler(t))

    companion object {
        private val kernelId = Regex("""cpu\.(?:[^.]+\.(?:min|max|gov)|\d+\.online)""")
        fun isGpu(id: String) = id.startsWith("gpu.") || id.startsWith("mtk.ged.") ||
            id.startsWith("mtk.gpu.") || id.startsWith("mtk.stack.") || id.startsWith("samsung.ged.")

        fun forId(id: String): ProfileControls? = when {
            id == XiaomiThermalProfiles.tunableId -> THERMAL
            Block.isSchedulerId(id) -> IO
            kernelId.matches(id) -> CPU
            isGpu(id) -> GPU
            else -> null
        }
    }
}
