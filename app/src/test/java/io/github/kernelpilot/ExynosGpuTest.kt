package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.Validation
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ExynosGpuTest {
    private val kernel = FakeKernel()
    private val drm = "/sys/class/drm/card0/device/gpu_busy_percent"

    @After fun cleanup() { kernel.cleanup() }

    @Test fun legacyMaliUsesOnlyFrequenciesFromTheVoltageTable() = runTest {
        val d = "/sys/devices/14ac0000.mali"
        kernel.file("$d/clock", "650")
            .file("$d/max_clock", "650")
            .file("$d/min_clock", "260")
            .file("$d/volt_table", "MHz uV\n650 950000\n455 870000\n260 805000\n455 880000\n400\n")
            .file("$d/highspeed_clock", "455")
            .file("$d/highspeed_load", "95")
            .file("$d/highspeed_delay", "2")
            .file("$d/utilization", "20 %")
            .file(drm, "99")
        val io = kernel.io(direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.MALI, nodes.adapter)
        assertEquals(listOf(260000L, 455000L, 650000L), nodes.hardwareFrequencies)
        assertEquals(650000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        assertFalse(drm in nodes.utilizationPaths)
        assertEquals(20f, Gpu.readBusy(nodes, io.readMany(nodes.utilizationPaths)))
        val repo = TunableRepository(io)
        val rows = repo.load(Gpu.controlSpecs(io, nodes)).associateBy { it.spec.id }
        val high = rows.getValue("gpu.mali.highspeed_clock")
        assertEquals("455 MHz", high.display)
        assertEquals(listOf("260", "455", "650"), high.choices)
        assertEquals(high.choices, rows.getValue("gpu.max").choices)
        assertTrue(repo.apply(high.spec, "950000") is WriteOutcome.Failed)
        assertTrue(repo.apply(high.spec, "650") is WriteOutcome.Applied)
        assertEquals("650", kernel.read("$d/highspeed_clock"))
        assertTrue(repo.validate(rows.getValue("gpu.mali.highspeed_load"), "101") is Validation.Invalid)
        assertTrue(repo.validate(rows.getValue("gpu.mali.highspeed_delay"), "6") is Validation.Invalid)
        assertFalse("gpu.gov" in rows)
    }

    @Test fun samsungGpuAndMaliExtrasCoexistWithoutDuplicatingLimits() = runTest {
        val ski = "/sys/kernel/gpu"
        val mali = "/sys/devices/platform/18500000.mali"
        kernel.file("$ski/gpu_clock", "0")
            .file("$ski/gpu_freq_table", "260000 455000 650000")
            .file("$ski/gpu_max_clock", "650000")
            .file("$ski/gpu_min_clock", "260000")
            .file("$mali/clock", "455")
            .file("$mali/max_clock", "650")
            .file("$mali/highspeed_clock", "455")
            .file("$mali/highspeed_load", "80", writable = false)
        val io = kernel.io()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.EXYNOS, nodes.adapter)
        assertEquals(455000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        val rows = TunableRepository(io).load(Gpu.specs(io, nodes))
        assertEquals("$ski/gpu_max_clock", rows.single { it.spec.id == "gpu.max" }.spec.path)
        assertEquals(listOf("260", "455", "650"), rows.single { it.spec.id == "gpu.mali.highspeed_clock" }.choices)
        assertEquals(Availability.READ_ONLY, rows.single { it.spec.id == "gpu.mali.highspeed_load" }.availability)
        assertFalse(rows.any { it.spec.id == "gpu.mali.highspeed_delay" })
    }

    @Test fun maliGovernorNamesRoundTripThroughTheDriversNumericSelector() = runTest {
        val d = "/sys/devices/platform/13900000.mali"
        val governor = "$d/dvfs_governor"
        val file = q(File(kernel.root, governor.removePrefix("/")).path)
        val options = "default\ninteractive\nstatic\n[Current Governor] "
        kernel.file("$d/scaling_cur_freq", "260000")
            .file("$d/dvfs_table", "260000 455000")
            .file("$d/hint_max_freq", "455000")
            .file("$d/hint_min_freq", "260000")
            .file(governor, options + "default")
        val shell = HostShell { script ->
            if (script == "printf '%s\\n' '1' > $file") "printf '%s' ${q(options + "interactive")} > $file" else script
        }
        val io = kernel.io(shell, direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        val repo = TunableRepository(io)
        val rows = repo.load(Gpu.specs(io, nodes)).associateBy { it.spec.id }
        assertEquals("gpu.mali.hint_min_freq", rows.getValue("gpu.mali.hint_max_freq").spec.pairId)
        val gov = rows.getValue("gpu.gov")
        assertEquals("default", gov.value)
        assertEquals(listOf("default", "interactive", "static"), gov.choices)
        assertEquals(WriteOutcome.Applied("interactive"), repo.apply(gov.spec, "interactive"))
        assertEquals(options + "interactive", kernel.read(governor))
    }

    @Test fun xclipseCombinesDevfreqControlsWithAValidatedLoadFallbackChain() = runTest {
        val d = "/sys/class/devfreq/13000000.sgpu"
        kernel.file("$d/cur_freq", "960000")
            .file("$d/available_frequencies", "420000 690000 960000")
            .file("$d/min_freq", "420000")
            .file("$d/max_freq", "960000")
            .file("$d/governor", "simple_ondemand")
            .file("$d/available_governors", "simple_ondemand performance")
            .file("$d/utilization", "0")
            .file("$d/load", "51%")
            .file("$d/busy_time", "15")
            .file("$d/total_time", "60")
            .file(drm, "37")
        val io = kernel.io(direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.XCLIPSE, nodes.adapter)
        assertEquals(960000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        assertEquals(listOf(420000L, 690000L, 960000L), nodes.hardwareFrequencies)
        val rows = TunableRepository(io).load(Gpu.specs(io, nodes)).associateBy { it.spec.id }
        assertEquals("420 MHz", rows.getValue("gpu.min").display)
        assertEquals(listOf("simple_ondemand", "performance"), rows.getValue("gpu.gov").choices)
        val values = io.readMany(nodes.utilizationPaths).toMutableMap()
        assertEquals(0f, Gpu.readBusy(nodes, values))
        values["$d/utilization"] = "denied"
        assertEquals(51f, Gpu.readBusy(nodes, values))
        values["$d/load"] = "104"
        assertEquals(25f, Gpu.readBusy(nodes, values))
        values["$d/total_time"] = "0"
        assertEquals(37f, Gpu.readBusy(nodes, values))
        values[drm] = "unknown"
        assertNull(Gpu.readBusy(nodes, values))
    }

    @Test fun nestedSgpuUsesInterfaceLimitsAndDrmWithoutAClassAlias() = runTest {
        val d = "/sys/devices/platform/13000000.sgpu/devfreq/13000000.sgpu"
        kernel.file("$d/cur_freq", "850000000")
            .file("$d/available_frequencies", "350000000 850000000")
            .file("$d/interface/max_freq", "850000")
            .file(drm, "77")
        val io = kernel.io(HostShell(root = false))
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.XCLIPSE, nodes.adapter)
        assertEquals("$d/cur_freq", nodes.curFreq)
        assertEquals(drm, nodes.busy)
        assertEquals(77f, Gpu.readBusy(nodes, io.readMany(nodes.utilizationPaths)))
        assertNull(nodes.minLimit)
        assertEquals(listOf("350000", "850000"), Gpu.specs(io, nodes).single().staticChoices)
    }

    @Test fun splitMaliControlsDoNotTreatAnUnpairedBusyCounterAsLoad() = runTest {
        val d = "/sys/devices/platform/17500000.mali"
        val df = "$d/devfreq/17500000.mali"
        kernel.file("$d/highspeed_load", "92")
            .file("$df/cur_freq", "0")
            .file("$df/target_freq", "600000000")
            .file("$df/available_frequencies", "260000000 600000000")
            .file("$df/hint_max_freq", "600000000")
            .file("$df/busy_time", "70")
            .file("$d/total_time", "100")
            .file(drm, "27")
        val io = kernel.io()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(0L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMany(nodes.frequencyPaths)))
        assertTrue(nodes.utilizationPaths.isEmpty())
        val specs = Gpu.specs(io, nodes).associateBy { it.id }
        assertEquals("$d/highspeed_load", specs.getValue("gpu.mali.highspeed_load").path)
        assertEquals("$df/hint_max_freq", specs.getValue("gpu.mali.hint_max_freq").path)
    }
}
