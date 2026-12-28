package io.github.kernelpilot

import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.monitor.CpuTemperatureReader
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PerfMonTemperatureTest {
    private fun selected(vararg types: String) = Thermal.cpuZones(types.mapIndexed { i, type ->
        Thermal.Zone(i, type, "/sys/class/thermal/thermal_zone$i/temp")
    }).map { it.type }

    @Test fun selectsSm8850JunctionsAheadOfBoardThermistorAndTripThresholds() {
        val junctions = (0..5).flatMap { core -> (0..1).map { "cpu-0-$core-$it" } } +
            (0..1).flatMap { core -> (0..1).map { "cpu-1-$core-$it" } } + "cpu-0-0-0-thermal"
        assertEquals(junctions, selected("cpu_therm", *junctions.toTypedArray(),
            "cpu-hw-trip", "cpu-hw-trip-0", "CPU_HW_TRIP_1", "cpu0_hw_trip_2", "gpu-cpu-skin"))
    }

    @Test fun preservesConventionalAndSm8550VendorZones() {
        val junctions = listOf("cpu0-thermal", "cpu3-top-thermal", "cpu3-bottom-thermal",
            "cpuss-0", "cpu-1-11")
        assertEquals(junctions, selected(*junctions.toTypedArray(), "cpu_therm"))
        assertEquals(listOf("cpu_therm"), selected("cpu_therm", "cpu-hw-trip-0", "soc_max"))
        assertEquals(emptyList<String>(), selected("cpu-hw-trip", "cpu_hw_trip_0", "cpu-trip-thermal"))
    }

    @Test fun exynosClusterAndGpuSensorsUseTheSameCategoriesAsTheMonitor() {
        val cpu = listOf("LITTLE", "MIDL", "MIDH", "BIG", "mid0", "MID1_THERMAL", "midl-thermal")
        assertEquals(cpu, selected(*cpu.toTypedArray(), "G3D", "MIF", "soc_max", "midnight", "big-trip"))
        for (type in cpu) assertEquals(Thermal.Category.CPU, Thermal.Zone(0, type, "").category)
        for (type in listOf("G3D", "g3d_thermal")) {
            assertEquals(Thermal.Category.GPU, Thermal.Zone(0, type, "").category)
        }
    }

    @Test fun dimensityCoreSensorsTakePriorityOverSocAndExcludeSharedBlocks() {
        for (cores in listOf(
            listOf("cpu-little-core0", "cpu-medium-core4-0", "cpu-big-core7-1"),
            listOf("cpu-little0-2-0", "cpu-medium6-1-2", "cpu-big7-4-3"),
        )) {
            assertEquals(cores, selected("soc_max", "cpu_therm", *cores.toTypedArray(), "cpu-dsu0",
                "cpu-dsu-4-1", "cpu-cme-1-0", "cpu-big7-4-3-crit", "gpu0"))
        }
        for (type in listOf("gpu0", "gpu1", "gpu2", "GPU0-thermal")) {
            assertEquals(Thermal.Category.GPU, Thermal.Zone(0, type, "").category)
        }
        assertEquals(Thermal.Category.OTHER, Thermal.Zone(0, "gpu0-crit", "").category)
    }

    @Test fun blockedThermalListingProbesOnlyBoundedNamedZonesAndReadsHottestCluster() = runTest {
        val kernel = FakeKernel()
        try {
            fun sensor(index: Int, name: String, raw: Int) {
                val dir = "/sys/class/thermal/thermal_zone$index"
                kernel.file("$dir/type", name).file("$dir/temp", raw.toString())
            }
            sensor(0, "BIG", 44000)
            sensor(3, "G3D", 83000)
            sensor(4, "", 54000)
            sensor(63, "MIDH", 59000)
            sensor(64, "LITTLE", 67000)
            val shell = HostShell { if (it.startsWith("ls -1 ")) "exit 1" else it }
            val io = kernel.io(shell, direct = false)
            val zones = Thermal.zones(io)
            assertEquals(listOf(0, 3, 63), zones.map { it.index })
            assertEquals(59f, requireNotNull(CpuTemperatureReader(io, zones = { zones }).read()), 0f)
            assertEquals(listOf(0, 3, 4, 63, 64), Thermal.zones(kernel.io()).map { it.index })
        } finally {
            kernel.cleanup()
        }
    }
}
