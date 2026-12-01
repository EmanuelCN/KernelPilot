package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.migrateSaved
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class QualcommGpuTest {
    @Test fun gmuUsesNativeFloorAndNonthermalCeilingWithExactOpps() = runTest {
        val kernel = FakeKernel()
        try {
            val gpu = "/sys/class/kgsl/kgsl-3d0"
            val floor = "$gpu/min_clock_mhz"
            val ceiling = "$gpu/max_pwrlevel"
            val thermal = "$gpu/max_clock_mhz"
            kernel.file("$gpu/gpu_available_frequencies", "1100000000 725500000 426800000 0")
                .file(floor, "426").file("$gpu/min_pwrlevel", "2")
                .file(ceiling, "0").file(thermal, "725").file("$gpu/max_gpuclk", "725500000")
                .file("$gpu/devfreq/cur_freq", "426800000")
            val io = kernel.io(direct = false)
            val nodes = requireNotNull(Gpu.discover(io))
            val specs = Gpu.specs(io, nodes).associateBy { it.id }
            val min = specs.getValue("gpu.min")
            val max = specs.getValue("gpu.max")
            assertEquals(floor, min.path)
            assertEquals(ceiling, max.path)
            assertEquals("$gpu/min_pwrlevel", specs.getValue("gpu.kgsl.min_pwrlevel").path)
            assertEquals(ceiling, specs.getValue("gpu.kgsl.max_pwrlevel").path)
            assertEquals("725500000", min.migrateSaved("725500"))
            assertEquals("426800000", TunableRepository(io).load(listOf(min)).single().value)
            val repo = TunableRepository(io)
            assertEquals(WriteOutcome.Applied("725500000"), repo.apply(min, "725500000"))
            assertEquals("725", kernel.read(floor))
            assertEquals(WriteOutcome.Applied("725500000"), repo.apply(max, "725500000"))
            assertEquals("1", kernel.read(ceiling))
            assertEquals("725", kernel.read(thermal))
            val limits = Gpu.monitorLimits(nodes, mapOf(floor to "725", ceiling to "0", nodes.thermalLimit!! to "426800000"))
            assertEquals(725500L, limits.minKhz)
            assertEquals(426800L, limits.maxKhz)
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun gmuCeilingCanFallBelowTheStoredFloorWithoutChangingTheRequest() = runTest {
        val kernel = FakeKernel()
        try {
            val gpu = "/sys/class/kgsl/kgsl-3d0"
            val gmu = "/sys/bus/platform/devices/test-gmu/dcvs/gpu_maxclk_constraints"
            kernel.file("$gpu/gpu_available_frequencies", "1100000000 800000000 300000000")
                .file("$gpu/min_clock_mhz", "800").file("$gpu/gpuclk", "300000000")
                .file("$gpu/max_pwrlevel", "0").file("$gpu/max_gpuclk", "1100000000")
                .file(gmu, "gpuclk: 300000000\naggregated_max_gpuclk: 300000000\nthermal_gpuclk: 1100000000")
            val io = kernel.io(direct = false)
            val nodes = requireNotNull(Gpu.discover(io))
            assertEquals(gmu, nodes.gmuConstraints)
            assertTrue(nodes.hasRequestedFloor)
            val values = io.readMany(listOfNotNull(nodes.curFreq, nodes.minLimit, nodes.maxLimit, nodes.thermalLimit, gmu))
            val limits = Gpu.monitorLimits(nodes, values)
            assertEquals(300000L, Gpu.freqToSample("$gpu/gpuclk", values[nodes.curFreq]))
            assertEquals(800000L, limits.minKhz)
            assertEquals(300000L, limits.maxKhz)
            assertEquals(1100000L, limits.thermalMaxKhz)
            assertEquals(1100000L, Gpu.monitorLimits(nodes, values + (gmu to "invalid")).maxKhz)
            assertEquals("800", kernel.read("$gpu/min_clock_mhz"))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun kgslFindsNumberedDevfreqWhenTheClassClockIsUnavailable() = runTest {
        val kernel = FakeKernel()
        try {
            val gpu = "/sys/class/kgsl/kgsl-3d0"
            val devfreq = "/sys/class/devfreq/devfreq3"
            kernel.file("$gpu/max_gpuclk", "670000000")
                .file("$devfreq/name", "soc:qcom,kgsl-3d0").file("$devfreq/cur_freq", "587000000")
                .file("/sys/class/devfreq/devfreq1/name", "kgsl-busmon")
                .file("/sys/class/devfreq/devfreq1/cur_freq", "1555000")
            val nodes = requireNotNull(Gpu.discover(kernel.io()))
            assertEquals("$devfreq/cur_freq", nodes.curFreq)
            assertTrue(nodes.frequencyFallbacks.isEmpty())
            assertEquals(587000L, Gpu.freqToSample(requireNotNull(nodes.curFreq), kernel.read(requireNotNull(nodes.curFreq))))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun kgslKeepsReportedIdleZeroAndFallsBackOnlyWhenTheReadingIsInvalid() = runTest {
        val kernel = FakeKernel()
        try {
            val gpu = "/sys/class/kgsl/kgsl-3d0"
            val primary = "$gpu/gpuclk"
            val devfreq = "$gpu/devfreq/cur_freq"
            kernel.file(primary, "0").file(devfreq, "587000000")
            val shell = kernel.shell()
            val io = kernel.io(shell, direct = false)
            val nodes = requireNotNull(Gpu.discover(io))
            assertEquals(primary, nodes.curFreq)

            val readsBeforeZero = shell.log.size
            val idle = Gpu.readKgslClock(io, nodes, "0")
            assertEquals(0L, idle)
            assertEquals("0 MHz", Format.gpuClock(idle))
            assertEquals(readsBeforeZero, shell.log.size)
            assertEquals(670000L, Gpu.readKgslClock(io, nodes, "670000000"))
            assertEquals(587000L, Gpu.readKgslClock(io, nodes, null))
            assertEquals(587000L, Gpu.readKgslClock(io, nodes, "invalid"))
            assertEquals("—", Format.gpuClock(null))
        } finally {
            kernel.cleanup()
        }
    }

    @Test fun readOnlyDevfreqDoesNotHideNativeCeiling() = runTest {
        val kernel = FakeKernel()
        try {
            val gpu = "/sys/class/kgsl/kgsl-3d0"
            kernel.file("$gpu/gpu_available_frequencies", "1000000000 500000000")
                .file("$gpu/devfreq/max_freq", "1000000000", writable = false)
                .file("$gpu/max_pwrlevel", "0")
            assertEquals("$gpu/max_pwrlevel", Gpu.discover(kernel.io())?.maxLimit)
        } finally {
            kernel.cleanup()
        }
    }
}
