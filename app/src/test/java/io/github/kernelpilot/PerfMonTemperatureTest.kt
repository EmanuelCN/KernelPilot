package io.github.kernelpilot

import io.github.kernelpilot.kernel.Thermal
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
}
