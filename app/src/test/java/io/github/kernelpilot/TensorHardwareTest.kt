package io.github.kernelpilot

import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.FreqUnit
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TensorHardwareTest {
    private val k = FakeKernel()
    @After fun tearDown() { k.cleanup() }

    @Test fun pixel10PowerVrGpuDiscoversLiveClockFallbacksLimitsAndControls() = runTest {
        val dir = "/sys/class/devfreq/34f00000.gpu0"
        k.file("$dir/cur_freq", "396000000")
            .file("$dir/target_freq", "691000000")
            .file("$dir/min_freq", "396000000")
            .file("$dir/max_freq", "1100000000")
            .file("$dir/available_frequencies", "396000000 576000000 691000000 998000000 1100000000")
            .file("$dir/governor", "pixel_dvfs")
            .file("$dir/available_governors", "pixel_dvfs performance powersave")
            .file("$dir/trans_stat", "     From  :   To\n* 576000000:         1         0       100\n")
            .file("$dir/capacity_headroom", "20")
            .file("$dir/polling_interval", "10")
            .file("$dir/vote_manager/thermal_max_freq", "998000000")
            .file("$dir/vote_manager/soft_max_freq", "998000000")
            .file("$dir/vote_manager/soft_min_freq", "396000000")
            .file("$dir/device/apm_latency_ms", "1")
            .file("$dir/device/power_state/current", "ON")
            .file("$dir/device/of_node/compatible", "google,lga-gpu\u0000img,gpu\u0000")
        val io = k.io(direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.PIXEL_POWERVR, nodes.adapter)
        assertEquals("34f00000.gpu0", nodes.name)
        assertEquals("$dir/cur_freq", nodes.curFreq)
        assertEquals("$dir/vote_manager/thermal_max_freq", nodes.thermalLimit)
        assertEquals(listOf(396_000L, 576_000L, 691_000L, 998_000L, 1_100_000L), nodes.hardwareFrequencies)

        // Primary cur_freq wins when positive.
        assertEquals(396_000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))

        // Falls back to target_freq when cur_freq temporarily returns 0.
        k.file("$dir/cur_freq", "0")
        assertEquals(691_000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))

        // Falls back to active trans_stat row when both cur_freq and target_freq are 0.
        k.file("$dir/target_freq", "0")
        assertEquals(576_000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))

        // Cleanly reports 0 kHz when power-gated with no active fallback.
        k.file("$dir/trans_stat", "Total transition : 0\n")
        assertEquals(0L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))

        // Thermal vote_manager ceiling is reflected in monitorLimits.
        val limits = Gpu.monitorLimits(nodes, io.readMany(listOfNotNull(nodes.minLimit, nodes.maxLimit, nodes.thermalLimit)))
        assertEquals(396_000L, limits.minKhz)
        assertEquals(998_000L, limits.maxKhz)
        assertEquals(998_000L, limits.thermalMaxKhz)

        // PowerVR controls appear cleanly in GPU settings.
        val specs = TunableRepository(io).load(Gpu.controlSpecs(io, nodes)).associateBy { it.spec.id }
        assertTrue(specs.keys.containsAll(listOf(
            "gpu.gov", "gpu.min", "gpu.max",
            "gpu.pvr.thermal_max", "gpu.pvr.soft_max", "gpu.pvr.soft_min",
            "gpu.pvr.capacity_headroom", "gpu.pvr.polling_interval", "gpu.pvr.apm_latency", "gpu.pvr.power_state",
        )))
        assertEquals(Availability.READ_ONLY, specs.getValue("gpu.pvr.thermal_max").availability)
        assertEquals("998 MHz", specs.getValue("gpu.pvr.thermal_max").display)
        assertEquals(Availability.READ_ONLY, specs.getValue("gpu.pvr.power_state").availability)
        assertEquals("ON", specs.getValue("gpu.pvr.power_state").display)
    }

    @Test fun pixel11PowerVrUsesDeviceKilohertzClockWhenDevfreqCurFreqMissing() = runTest {
        val dir = "/sys/class/devfreq/34f00000.gpu0"
        k.file("$dir/device/cur_freq", "691000")
            .file("$dir/device/available_frequencies", "460000 556000 691000 825000")
            .file("$dir/min_freq", "460000000")
            .file("$dir/max_freq", "825000000")
            .file("$dir/vote_manager/powerhint_min_freq", "0")
        val io = k.io(direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.PIXEL_POWERVR, nodes.adapter)
        assertEquals(listOf(460_000L, 556_000L, 691_000L, 825_000L), nodes.hardwareFrequencies)
        assertEquals(691_000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
    }

    @Test fun pixel8MaliDiscoversPlatformDeviceAndExtras() = runTest {
        val dir = "/sys/devices/platform/1f000000.mali"
        k.file("$dir/cur_freq", "521000")
            .file("$dir/scaling_min_freq", "151000")
            .file("$dir/scaling_max_freq", "890000")
            .file("$dir/available_frequencies", "151000 521000 890000")
            .file("$dir/utilization", "22")
            .file("$dir/governor", "quickstep")
            .file("$dir/available_governors", "basic quickstep")
            .file("$dir/dvfs_period", "10")
            .file("$dir/capacity_headroom", "15")
        val io = k.io(direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.PIXEL_MALI, nodes.adapter)
        assertEquals(521_000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        k.file("$dir/cur_freq", "0")
        assertEquals(0L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        val specs = Gpu.specs(io, nodes).associateBy { it.id }
        assertNotNull(specs["gpu.mali.dvfs_period"])
        assertNotNull(specs["gpu.mali.capacity_headroom"])
    }

    @Test fun pixel8IntBusIdentifiesMaxFreqFromAvailableTableOrBoundsAndCurFreqFallback() = runTest {
        val mif = "/sys/class/devfreq/17000010.devfreq_mif"
        val intBus = "/sys/class/devfreq/17000020.devfreq_int"
        val dsu = "/sys/class/devfreq/17000090.devfreq_dsu"
        k.file("$mif/cur_freq", "1014000")
            .file("$mif/available_frequencies", "421000 1014000 3733000")
            .file("$mif/exynos_data/exynos_devfreq_get_freq", "   1014000 Khz")
            .file("$intBus/exynos_data/exynos_devfreq_get_freq", "   533000 Khz")
            .file("$intBus/cur_freq", "533000")
            .file("$intBus/available_frequencies", "100000 200000 400000 533000 666000")
            .file("$intBus/min_freq", "100000")
            .file("$intBus/max_freq", "666000")
            .file("$dsu/cur_freq", "1548000")
            .file("$dsu/available_frequencies", "820000 1548000 1800000")
        val io = k.io(direct = false)
        val nodes = requireNotNull(Bus.discover(io))
        val clocks = nodes.clocks.associateBy { it.domain }
        val internal = clocks.getValue(Bus.ClockDomain.INT)
        assertEquals(666_000L, internal.maxKhz)
        assertEquals(100_000L, internal.minKhz)
        assertEquals(listOf(100_000L, 200_000L, 400_000L, 533_000L, 666_000L), internal.supportedKhz)
        assertEquals(533_000L, internal.current(io.readMany(internal.paths)))

        val dsuClock = clocks.getValue(Bus.ClockDomain.L3)
        assertEquals(1_800_000L, dsuClock.maxKhz)
        assertEquals(820_000L, dsuClock.minKhz)
        assertEquals(1_548_000L, dsuClock.current(io.readMany(dsuClock.paths)))

        // Even when exynos_devfreq_get_freq and available_frequencies are absent (e.g. non-root),
        // cur_freq + max_freq still identify INT live and max frequency.
        val k2 = FakeKernel()
        try {
            k2.file("$mif/cur_freq", "1014000")
                .file("$intBus/cur_freq", "400000")
                .file("$intBus/max_freq", "666000")
                .file("$intBus/min_freq", "100000")
            val io2 = k2.io(direct = false)
            val intOnly = requireNotNull(Bus.discover(io2)).clocks.single { it.domain == Bus.ClockDomain.INT }
            assertEquals("$intBus/cur_freq", intOnly.path)
            assertEquals(666_000L, intOnly.maxKhz)
            assertEquals(100_000L, intOnly.minKhz)
            assertEquals(400_000L, intOnly.current(io2.readMany(intOnly.paths)))
        } finally {
            k2.cleanup()
        }
    }

    @Test fun pixel10And11MemoryHardwareDiscoversGmcDsuAndFabricInHertz() = runTest {
        // Pixel 10 (Laguna): gmc_freq + fabhbw_freq + 200c0780.dsufreq
        val gmc = "/sys/class/devfreq/gmc_freq"
        val fab = "/sys/class/devfreq/fabhbw_freq"
        val dsu = "/sys/class/devfreq/200c0780.dsufreq"
        k.file("$gmc/cur_freq", "1536000000")
            .file("$gmc/min_freq", "998000000")
            .file("$gmc/max_freq", "3686000000")
            .file("$gmc/available_frequencies", "998000000 1536000000 3686000000")
            .file("$fab/cur_freq", "480000000")
            .file("$fab/available_frequencies", "333000000 480000000 666000000")
            .file("$dsu/cur_freq", "1324000000")
            .file("$dsu/available_frequencies", "844000000 1324000000 2188000000")
        val io = k.io(direct = false)
        val p10 = requireNotNull(Bus.discover(io))
        assertEquals("DDR", p10.name)
        assertEquals(FreqUnit.HZ, p10.frequencyUnit)
        assertEquals(1_536_000L, p10.current(io.readMany(p10.currentPaths)))
        assertEquals(998_000L, p10.hardwareMin)
        assertEquals(3_686_000L, p10.hardwareMax)
        val p10Clocks = p10.clocks.associateBy { it.domain }
        assertEquals(480_000L, p10Clocks.getValue(Bus.ClockDomain.INT).current(io.readMany(p10Clocks.getValue(Bus.ClockDomain.INT).paths)))
        assertEquals(666_000L, p10Clocks.getValue(Bus.ClockDomain.INT).maxKhz)
        assertEquals(1_324_000L, p10Clocks.getValue(Bus.ClockDomain.L3).current(io.readMany(p10Clocks.getValue(Bus.ClockDomain.L3).paths)))
        assertEquals(2_188_000L, p10Clocks.getValue(Bus.ClockDomain.L3).maxKhz)

        // Pixel 11 (Malibu): gmc_clamp with fw_freq fallback + fabhbw_clamp + dsu_target
        val k11 = FakeKernel()
        try {
            val gmc11 = "/sys/class/devfreq/gmc_clamp"
            val fab11 = "/sys/class/devfreq/fabhbw_clamp"
            val dsu11 = "/sys/class/devfreq/dsu_target"
            k11.file("$gmc11/cur_freq", "0")
                .file("$gmc11/fw_freq", "2400000000")
                .file("$gmc11/available_frequencies", "1374000000 2400000000 4224000000")
                .file("$fab11/cur_freq", "427000000")
                .file("$fab11/available_frequencies", "267000000 427000000 711000000")
                .file("$dsu11/cur_freq", "1843000000")
                .file("$dsu11/available_frequencies", "883000000 1843000000 1920000000")
            val io11 = k11.io(direct = false)
            val p11 = requireNotNull(Bus.discover(io11))
            assertEquals("DDR", p11.name)
            assertEquals(2_400_000L, p11.current(io11.readMany(p11.currentPaths)))
            assertEquals(4_224_000L, p11.hardwareMax)
            val p11Rows = TunableRepository(io11).load(Bus.specs(io11, p11)).associateBy { it.spec.id }
            assertEquals("2400 MHz", p11Rows.getValue("ddr.current").display)
            assertEquals(Availability.READ_ONLY, p11Rows.getValue("ddr.current").availability)
            val p11Clocks = p11.clocks.associateBy { it.domain }
            assertEquals(711_000L, p11Clocks.getValue(Bus.ClockDomain.INT).maxKhz)
            assertEquals(1_920_000L, p11Clocks.getValue(Bus.ClockDomain.L3).maxKhz)
        } finally {
            k11.cleanup()
        }
    }
}
