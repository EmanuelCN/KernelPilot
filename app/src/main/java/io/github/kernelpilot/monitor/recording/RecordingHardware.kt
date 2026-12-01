package io.github.kernelpilot.monitor.recording

import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.GpuNodes

/** Clock tables use the same units as the corresponding telemetry. */
internal fun recordingClockSteps(
    cpu: CpuTopology?, gpu: GpuNodes? = null, bus: Bus.Nodes? = null,
): Map<String, List<Long>> = buildMap {
    cpu?.clusters?.forEach { cluster ->
        put("freq.cluster.${cluster.cpus.joinToString(",")}", cluster.frequencies)
    }
    if (gpu != null) {
        put("freq.gpu", gpu.hardwareFrequencies)
        put("freq.gpuStack", gpu.stackOpps.values.distinct().sorted())
    }
    if (bus != null) {
        if (!bus.isBandwidth && !bus.isDvfsrc) put("freq.memory", bus.availableFrequencies.map(bus::normalise))
        bus.clocks.filterNot { it.bandwidth }.forEach { put("freq.bus.${it.domain.name}", it.supportedKhz) }
    }
}.filterValues { it.isNotEmpty() }
