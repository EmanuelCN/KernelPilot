package io.github.kernelpilot.kernel

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Parse

/** Samsung GED SKI writes kHz, while the legacy GED HAL exposes segment-relative request indices. */
internal object SamsungGed {
    private const val FLOOR = "/sys/kernel/ged/hal/custom_boost_gpu_freq"
    private const val CEILING = "/sys/kernel/ged/hal/custom_upbound_gpu_freq"
    private const val COUNT = "/sys/kernel/ged/hal/total_gpu_freq_level_count"
    internal const val GED_BRIDGE = "/proc/ged"
    internal const val BOTTOM_FREQ = "/sys/module/ged/parameters/gpu_bottom_freq"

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

    suspend fun specs(io: KernelIo, nodes: GpuNodes): List<TunableSpec> {
        val minClock = requireNotNull(nodes.minLimit)
        val maxClock = requireNotNull(nodes.maxLimit)
        val choices = nodes.hardwareFrequencies.map(Long::toString)
        val validFreqs = nodes.hardwareFrequencies.toSet()
        val oppByKhz = nodes.gpuOpps.entries.associate { (idx, khz) -> khz to idx }
        val maxLevel = nodes.gpuOpps.size - 1

        suspend fun requested(access: KernelIo, path: String): Long? = nodes.gpuOpps[index(access.read(path))]
        suspend fun bottomFloor(access: KernelIo): Long? = clock(access.read(BOTTOM_FREQ))?.takeIf { it in validFreqs }

        val useBottomFloor = io.hasGedHelper && io.exists(GED_BRIDGE) && bottomFloor(io) != null

        fun maxSpec(): TunableSpec = TunableSpec(
            "gpu.max", maxClock, "Max freq", ValueKind.FREQ, "GPU",
            staticChoices = choices, order = 220, pairId = "gpu.min", isMax = true,
            freqUnit = FreqUnit.KHZ, note = "Select the highest frequency to clear the limit.",
            readDependencies = listOf(CEILING), requiresWritablePath = true,
            reader = Reader { requested(it, CEILING)?.toString() },
            writer = Writer { access, _, input ->
                val khz = input.toLongOrNull()
                    ?: return@Writer WriteOutcome.Failed("GPU operating point is unavailable")
                val partner = if (useBottomFloor) bottomFloor(access) else requested(access, FLOOR)
                if (partner == null) {
                    return@Writer WriteOutcome.Failed("Could not read the other GPU frequency limit")
                }
                if (khz < partner) {
                    return@Writer WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                }
                access.writeVerified(maxClock, input) { requested(access, CEILING)?.toString() }
            },
        )

        fun minSpec(): TunableSpec {
            if (!useBottomFloor) {
                return TunableSpec(
                    "gpu.min", minClock, "Min freq", ValueKind.FREQ, "GPU",
                    staticChoices = choices, order = 220, pairId = "gpu.max", isMax = false,
                    freqUnit = FreqUnit.KHZ,
                    note = "Select the lowest frequency to clear the limit. Vendor software can change the setting.",
                    readDependencies = listOf(FLOOR), requiresWritablePath = true,
                    reader = Reader { requested(it, FLOOR)?.toString() },
                    writer = Writer { access, _, input ->
                        val khz = input.toLongOrNull()
                            ?: return@Writer WriteOutcome.Failed("GPU operating point is unavailable")
                        val partner = requested(access, CEILING)
                            ?: return@Writer WriteOutcome.Failed("Could not read the other GPU frequency limit")
                        if (khz > partner) {
                            return@Writer WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                        }
                        access.writeVerified(minClock, input) { requested(access, FLOOR)?.toString() }
                    },
                )
            }
            return TunableSpec(
                "gpu.min", minClock, "Min freq", ValueKind.FREQ, "GPU",
                staticChoices = choices, order = 220, pairId = "gpu.max", isMax = false,
                freqUnit = FreqUnit.KHZ,
                note = "Select the lowest frequency to clear the limit. Uses the GED bottom floor so vendor power boosts do not reset it; thermal and max limits still apply.",
                readDependencies = listOf(BOTTOM_FREQ), requiresWritablePath = false,
                reader = Reader { bottomFloor(it)?.toString() },
                writer = Writer { access, _, input ->
                    val khz = input.toLongOrNull()
                    val oppIdx = khz?.let(oppByKhz::get)
                        ?: return@Writer WriteOutcome.Failed("GPU operating point is unavailable")
                    val partner = requested(access, CEILING)
                        ?: return@Writer WriteOutcome.Failed("Could not read the other GPU frequency limit")
                    if (khz > partner) {
                        return@Writer WriteOutcome.Failed("Minimum GPU frequency must be at or below the maximum")
                    }
                    // ged_dvfs_set_bottom_gpu_freq maps 0 -> lowest OPP (maxLevel) and maxLevel -> OPP 0.
                    val bottomLevel = maxLevel - oppIdx
                    access.writeGedBottomFloor(bottomLevel, input) { bottomFloor(access)?.toString() }
                },
            )
        }

        val effectiveMax = TunableSpec("gpu.effective.max", maxClock, "Effective max freq", ValueKind.FREQ, "GPU",
            freqUnit = FreqUnit.KHZ, readOnly = true, allowBoot = false)
        val effectiveMin = TunableSpec("gpu.effective.min", minClock, "Effective min freq", ValueKind.FREQ, "GPU",
            freqUnit = FreqUnit.KHZ, readOnly = true, allowBoot = false, readDependencies = listOf(maxClock),
            reader = Reader { access ->
                val values = access.readMany(listOf(minClock, maxClock))
                effectiveFloor(clock(values[minClock]), clock(values[maxClock]))?.toString()
            })
        return listOf(maxSpec(), minSpec(), effectiveMax, effectiveMin)
    }

    private fun clock(raw: String?): Long? = raw?.toLongOrNull()?.takeIf { it > 0 }

    private fun index(raw: String?): Int? = raw?.lineSequence()?.firstOrNull()?.trim()?.toIntOrNull()
}
