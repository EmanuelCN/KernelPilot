package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Parse

/** Samsung GED SKI writes kHz, while the legacy GED HAL exposes segment-relative request indices. */
internal object SamsungGed {
    private const val FLOOR = "/sys/kernel/ged/hal/custom_boost_gpu_freq"
    private const val CEILING = "/sys/kernel/ged/hal/custom_upbound_gpu_freq"
    private const val COUNT = "/sys/kernel/ged/hal/total_gpu_freq_level_count"

    suspend fun discover(io: KernelIo, nodes: GpuNodes, rawTable: String?): GpuNodes? {
        val frequencies = Parse.words(rawTable).map { it.toLongOrNull() ?: return null }
        if (frequencies.isEmpty() || frequencies.last() <= 0 ||
            frequencies.zipWithNext().any { (higher, lower) -> higher <= lower }) return null
        val raw = io.readMany(listOf(FLOOR, CEILING, COUNT))
        if (raw[COUNT]?.toIntOrNull() != frequencies.size ||
            index(raw[FLOOR]) !in frequencies.indices || index(raw[CEILING]) !in frequencies.indices ||
            io.exists(MediaTek.OPP) || io.exists(MediaTek.STACK_OPP)) return null
        val ascending = frequencies.reversed()
        return nodes.copy(adapter = GpuAdapter.SAMSUNG_GED, hardwareFrequencies = ascending,
            availableRaw = ascending, gpuOpps = frequencies.withIndex().associate { it.index to it.value })
    }

    fun effectiveFloor(combined: Long?, ceiling: Long?): Long? =
        if (combined != null && ceiling != null) minOf(combined, ceiling) else combined

    fun specs(nodes: GpuNodes): List<TunableSpec> {
        val minClock = requireNotNull(nodes.minLimit)
        val maxClock = requireNotNull(nodes.maxLimit)
        val choices = nodes.hardwareFrequencies.map(Long::toString)

        suspend fun requested(io: KernelIo, path: String): Long? = nodes.gpuOpps[index(io.read(path))]

        fun request(max: Boolean): TunableSpec {
            val path = if (max) maxClock else minClock
            val requestPath = if (max) CEILING else FLOOR
            val partnerPath = if (max) FLOOR else CEILING
            val note = if (max) "Select the highest frequency to clear the limit."
                else "Select the lowest frequency to clear the limit. Vendor software can change the setting."
            return TunableSpec(
                if (max) "gpu.max" else "gpu.min", path,
                if (max) "Max freq" else "Min freq", ValueKind.FREQ, "GPU",
                staticChoices = choices, order = 220, pairId = if (max) "gpu.min" else "gpu.max", isMax = max,
                freqUnit = FreqUnit.KHZ, note = note, readDependencies = listOf(requestPath),
                requiresWritablePath = true, reader = Reader { requested(it, requestPath)?.toString() },
                writer = Writer { io, _, input ->
                    val khz = input.toLong()
                    val partner = requested(io, partnerPath)
                        ?: return@Writer WriteOutcome.Failed("Could not read the other GPU frequency limit")
                    val crossesPartner = if (max) khz < partner else khz > partner
                    if (crossesPartner)
                        return@Writer WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                    io.writeVerified(path, input) { requested(io, requestPath)?.toString() }
                },
            )
        }

        val effectiveMax = TunableSpec("gpu.effective.max", maxClock, "Effective max freq", ValueKind.FREQ, "GPU",
            freqUnit = FreqUnit.KHZ, readOnly = true, allowBoot = false)
        val effectiveMin = TunableSpec("gpu.effective.min", minClock, "Effective min freq", ValueKind.FREQ, "GPU",
            freqUnit = FreqUnit.KHZ, readOnly = true, allowBoot = false, readDependencies = listOf(maxClock),
            reader = Reader { io ->
                val values = io.readMany(listOf(minClock, maxClock))
                effectiveFloor(clock(values[minClock]), clock(values[maxClock]))?.toString()
            })
        return listOf(request(max = true), request(max = false), effectiveMax, effectiveMin)
    }

    private fun clock(raw: String?): Long? = raw?.toLongOrNull()?.takeIf { it > 0 }

    private fun index(raw: String?): Int? = raw?.lineSequence()?.firstOrNull()?.trim()?.toIntOrNull()
}
