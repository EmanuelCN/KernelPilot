package io.github.kernelpilot.ui

import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Cgroups
import io.github.kernelpilot.kernel.Cpu
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.KernelInfo
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.Misc
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.TunableSpec

internal val kernelSearchSections = listOf("cpu", "gpu", "mem", "ddr", "sched", "misc", "eem", "ppm", "corectl")

/** The index and the destination models use the same discovery rules and stable section IDs. */
internal suspend fun AppGraph.kernelSectionSpecs(section: String): List<TunableSpec> = when {
    section == "cpu" -> topology().clusters.flatMap(Cpu::freqSpecs) + kernelSectionSpecs("cgroups")
    section == "cgroups" -> Cgroups.specs(io, Cgroups.Category.CPUSETS)
    section == "gpu" -> Gpu.controlSpecs(io, monitor.gpuNodes())
    section == "mem" -> Memory.specs(io)
    section == "ddr" -> Bus.specs(io, monitor.busNodes())
    section == "sched" -> Sched.specs(io) + Cgroups.schedulerSpecs(io)
    section == "misc" -> Misc.specs(io, KernelInfo.atLeast(5, 18))
    section == "eem" -> Eem.specs(io)
    section == "ppm" -> MediaTek.ppmSpecs(io)
    section == "corectl" -> topology().let { Cpu.hotplugSpecs(io, it) + Cpu.coreCtlSpecs(io, it) }
    section.startsWith("gov_") -> topology().clusters.firstOrNull { it.key == section.removePrefix("gov_") }
        ?.let { Cpu.governorSpecs(io, it) }.orEmpty()
    section.startsWith("iotun_") -> Block.deviceSpecs(io, section.removePrefix("iotun_"))
    else -> emptyList()
}

internal fun isKernelSearchSection(section: String): Boolean =
    section in kernelSearchSections || section == "cgroups" ||
        section.startsWith("gov_") || section.startsWith("iotun_")
