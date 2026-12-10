package io.github.kernelpilot.monitor.recording

import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.CpuTopology
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.monitor.BusSample
import io.github.kernelpilot.monitor.UfsSample

internal fun BusSample.recordingMetrics(): Map<String, Double> = buildMap {
    curKhz?.let { put(if (bandwidth) "bandwidth.memory" else "freq.memory", it.toDouble()) }
    dataRate?.let { put("rate.memory", it.toDouble()) }
    for ((domain, value) in clocks) {
        val unit = if (domain in bandwidthDomains) "bandwidth" else "freq"
        put("$unit.bus.${domain.name}", value.toDouble())
    }
}

internal fun List<UfsSample>.recordingMetrics(): Map<String, Double> = buildMap {
    val drives = this@recordingMetrics
    if (drives.size == 1) {
        put("freq.ufs", drives.first().clockKhz.toDouble())
    } else {
        drives.forEach { drive -> put("freq.ufs.${drive.device}", drive.clockKhz.toDouble()) }
    }
}

/** Clock tables use the same units as the corresponding telemetry. */
internal fun recordingClockSteps(
    cpu: CpuTopology?, gpu: GpuNodes? = null, bus: Bus.Nodes? = null, ufsHosts: List<Ufs.Host> = emptyList(),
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
    if (ufsHosts.size == 1) {
        val host = ufsHosts.first()
        val steps = host.supportedKhz.ifEmpty { listOfNotNull(host.hardwareMinKhz, host.hardwareMaxKhz).distinct().sorted() }
        put("freq.ufs", steps)
    } else {
        ufsHosts.forEach { host ->
            val steps = host.supportedKhz.ifEmpty { listOfNotNull(host.hardwareMinKhz, host.hardwareMaxKhz).distinct().sorted() }
            put("freq.ufs.${host.device}", steps)
        }
    }
}.filterValues { it.isNotEmpty() }
