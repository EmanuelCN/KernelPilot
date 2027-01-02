package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.kernel.GedActiveTime
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.GpuNodes
import io.github.kernelpilot.monitor.Monitor
import io.github.kernelpilot.ui.screens.dashboardState
import io.github.kernelpilot.ui.screens.resumeDashboardGpu
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaTekGpuLoadTest {
    private val kernel = FakeKernel()
    private val hal = "/sys/kernel/ged/hal"
    private val utilization = "$hal/gpu_utilization"
    private val totals = "$hal/gpu_sum_loading"
    private val oppLog = "$hal/opp_logs"
    private val module = "/sys/module/ged/parameters/gpu_loading"
    private val mali = "/proc/mtk_mali/gpu_utilization"
    private val active = "ACTIVE=47 3D/TA/COMPUTE=42/15/3 OPP_IDX=2 MFG_PWR=1"

    @After fun cleanup() { kernel.cleanup() }

    @Test fun rootedFirmwareLoadUsesPassiveReadingsBeforeTouchingMaliCounters() = runTest {
        val status = """
            [GPUFREQ-DEBUG] Current Status of GPUFREQ
            [GPU   OPP]      Index:  2, Freq: 1250000, Volt:  90000, Vsram:  90000
            [STACK OPP]      Index:  4, Freq:  970000, Volt:  85000, Vsram:  85000
        """.trimIndent()
        kernel.file(Gpu.STATUS, status).file(utilization, "0 0 100")
            .file(totals, "2100 70").file(module, "38")
            .handler(mali, FakeKernel.Handler.Slow(1), active)
        val io = kernel.io(kernel.shell(), direct = false)
        val discovered = requireNotNull(Gpu.discover(io))
        val nodes = Json.decodeFromString<GpuNodes>(Json.encodeToString(discovered))
        assertEquals(GpuAdapter.MEDIATEK_GED, nodes.adapter)
        val reader = Gpu.LoadReader(nodes)
        suspend fun sample() = reader.read(io.readMonitoring(reader.paths), io::readMonitoring)
        assertEquals(listOf(utilization, totals), reader.paths)
        assertEquals(0f, sample())
        kernel.file(utilization, "71 0 81")
        assertEquals(71f, sample())
        assertEquals(1250000L, Gpu.readClockKhz(nodes, nodes.frequencyPaths, io.readMonitoring(nodes.frequencyPaths)))
        assertEquals(970000L, Gpu.stackClock(status))
        kernel.file(utilization, "4294967295 0 0")
        assertEquals(38f, sample())
        kernel.file(totals, "2750 80")
        assertEquals(65f, sample())
        assertEquals(0, kernel.readsOf(mali))
        kernel.file(module, "101")
        assertEquals(47f, sample())
        assertEquals(1, kernel.readsOf(mali))
        kernel.file(utilization, "22 0 78")
        assertEquals(22f, sample())
        kernel.file(utilization, "").file(totals, "3000 100")
        assertEquals(12.5f, sample())
        assertEquals(1, kernel.readsOf(mali))
    }

    @Test fun overlayAndDashboardSeeActivityBetweenZeroSnapshotsAndThenRealIdle() = runTest {
        val clock = "$hal/current_freqency"
        kernel.file(clock, "9 390000").file(utilization, "0 0 100").file(totals, "1000 100")
            .file(module, "0").handler(mali, FakeKernel.Handler.Slow(1), active)
        val io = kernel.io(kernel.shell(), direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        val monitor = Monitor(io, backgroundScope, { nodes }, { null }) { error("unexpected CPU probe") }
        val card = monitor.gpuReadings.dashboardState(backgroundScope, null, monitor.intervalMs, ::resumeDashboardGpu)
        val dashboard = async { card.filterNotNull().take(3).toList() }
        val overlay = mutableListOf<Float?>()
        monitor.overlayGpu.filterNotNull().take(3).collect { sample ->
            overlay += sample.load
            when (overlay.size) {
                1 -> kernel.file(clock, "1 1200000").file(totals, "7400 200")
                2 -> kernel.file(totals, "7400 300")
            }
        }
        assertEquals(listOf(0f, 64f, 0f), overlay)
        val displayed = dashboard.await()
        assertEquals(overlay, displayed.map { it.load })
        assertEquals(listOf(390000L, 1200000L, 1200000L), displayed.map { it.freqKhz })
        assertEquals(0, kernel.readsOf(mali))
    }

    @Test fun repeatedGedZeroChecksMaliWhenTheFirmwareCountersAreFrozen() = runTest {
        kernel.file(utilization, "0 0 100").file(totals, "0 0").file(module, "0")
            .handler(mali, FakeKernel.Handler.Slow(1), active)
        val io = kernel.io(kernel.shell(), direct = false)
        val reader = Gpu.LoadReader(requireNotNull(Gpu.discover(io)))
        suspend fun sample() = reader.read(io.readMonitoring(reader.paths), io::readMonitoring)
        assertEquals(0f, sample())
        assertEquals(0, kernel.readsOf(mali))
        assertEquals(47f, sample())
        kernel.file(mali, "ACTIVE=0 3D/TA/COMPUTE=0/0/0 OPP_IDX=1 MFG_PWR=1")
        assertEquals(0f, sample())
        kernel.file(mali, "GPU DVFS doesn't be enabled")
        assertEquals(0f, sample())
        kernel.file(utilization, "28 0 72")
        assertEquals(28f, sample())
        assertEquals(3, kernel.readsOf(mali))
    }

    private fun report(time: Long, top: Long, base: Long, high: Boolean = false) = """
        Last TS: $time
        GPU Freq(MHz)  Time(ms)
        ${if (high) "*" else " "}1200    $top
        ${if (high) " " else "*"} 390    $base
    """.trimIndent()

    @Test fun activeTimeAcrossFrequenciesCanRecoverAStuckFirmwareSample() = runTest {
        kernel.file(utilization, "0 0 100").file(totals, "0 0").file(module, "0")
            .file(oppLog, report(5000, 100, 50))
        val io = kernel.io(direct = false)
        val reader = Gpu.LoadReader(requireNotNull(Gpu.discover(io)))
        assertFalse(oppLog in reader.paths)
        suspend fun sample() = reader.read(io.readMonitoring(reader.paths), io::readMonitoring)
        assertEquals(0f, sample())
        assertEquals(0f, sample())
        kernel.file(oppLog, report(6000, 400, 200, high = true))
        assertEquals(45f, sample())
        kernel.file(oppLog, report(7000, 400, 200, high = true))
        assertEquals(0f, sample())
        kernel.file(utilization, "86 0 14")
        assertEquals(86f, sample())
        kernel.file(utilization, "0 0 100").file(oppLog, report(9000, 1700, 210))
        assertEquals(0f, sample())
        assertEquals(0f, sample())
    }

    @Test fun repeatedDevfreqZeroCanUseTheModuleWithoutGedHal() = runTest {
        kernel.file("/sys/class/devfreq/48000000.mali/cur_freq", "880000000")
            .file("/sys/class/devfreq/48000000.mali/utilization", "0").file(module, "0")
        val io = kernel.io(HostShell(root = false))
        val reader = Gpu.LoadReader(requireNotNull(Gpu.discover(io)))
        suspend fun sample() = reader.read(io.readMonitoring(reader.paths)) { error("already batched") }
        assertEquals(0f, sample())
        kernel.file(module, "39")
        assertEquals(39f, sample())
        kernel.file(module, "0")
        assertEquals(0f, sample())
    }

    @Test fun activeTimeRejectsClockChangesResetsAndUnrelatedCounters() {
        val raw = report(5000, 100, 50)
        val last = requireNotNull(GedActiveTime.parse(raw))
        for (invalid in listOf("Not Supported.", "1200 100\n390 50", raw.replace("Time(ms)", "Time(us)"),
            raw.replace("1200", "xyz"), raw.replace("5000", "0"), "$raw\nbad row")) {
            assertNull(GedActiveTime.parse(invalid))
        }
        for (next in listOf(report(5000, 105, 50), report(4000, 105, 50), report(6000, 90, 150),
            report(6000, 1100, 51), report(6000, 110, 50).replace("1200", "900"))) {
            assertNull(requireNotNull(GedActiveTime.parse(next)).percentSince(last))
        }
        assertEquals(100f, requireNotNull(GedActiveTime.parse(report(6000, 1100, 50))).percentSince(last))
    }

    @Test fun gpuReadoutKeepsSmallPositiveMeasurementsDistinctFromIdleAndMissing() {
        assertEquals("—", Format.gpuLoad(null))
        assertEquals("0%", Format.gpuLoad(0f))
        assertEquals("<1%", Format.gpuLoad(0.25f))
        assertEquals("1%", Format.gpuLoad(1f))
        assertEquals("64%", Format.gpuLoad(64.2f))
    }

    @Test fun cumulativeLoadNeedsConsecutiveSamplesInTheSameSession() = runTest {
        kernel.file(totals, "0 0")
        val nodes = requireNotNull(Gpu.discover(kernel.io(HostShell(root = false))))
        assertEquals(GpuAdapter.MEDIATEK_GED, nodes.adapter)
        assertNull(Gpu.parseBusy(nodes, "50"))
        val reader = Gpu.LoadReader(nodes)
        suspend fun sample(text: String?) = reader.read(mapOf(totals to text)) { error("unexpected fallback") }
        assertNull(sample("450 10"))
        assertTrue(reader.hasBaseline)
        assertEquals(52.5f, sample("660 14"))
        assertNull(sample("660 14"))
        assertEquals(0f, sample("660 24"))
        assertEquals(100f, sample("1660 34"))
        assertNull(sample("1 1"))
        assertNull(sample("103 2"))
        assertNull(sample("102 3"))
        assertNull(sample("103 4 ms"))
        assertFalse(reader.hasBaseline)
        assertNull(sample("500 10"))
        assertNull(sample(null))
        assertNull(sample("9223372036854775808 200000000000000000"))
        assertEquals(40f, sample("9223372036854775888 200000000000000002"))
        val resumed = Gpu.LoadReader(nodes)
        assertNull(resumed.read(mapOf(totals to "9223372036854775908 200000000000000003")) { error("unexpected fallback") })
    }

    @Test fun maliOnlyReportsActiveAndNeverAnEngineOrOperatingPointIndex() = runTest {
        val shell = HostShell(root = false)
        val io = kernel.io(shell, direct = false)
        assertNull(Gpu.discover(io))
        kernel.file(mali, active)
        shell.grant()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(listOf(mali), nodes.utilizationPaths)
        assertEquals(47f, Gpu.readBusy(nodes, io.readMonitoring(nodes.utilizationPaths)))
        for (invalid in listOf("GPU DVFS doesn't be enabled", "3D/TA/COMPUTE=2/3/4 OPP_IDX=1",
            "INACTIVE=19", "ACTIVE=-1", "ACTIVE=101", "ACTIVE=17x", "denied: 13")) {
            assertNull(Gpu.parseBusy(nodes, invalid))
        }
    }

    @Test fun sharedMonitorReprobesClockOnlyMetadataAndPublishesTheRecoveredLoad() = runTest {
        kernel.file("$hal/current_freqency", "5 630000")
        val io = kernel.io(direct = false)
        val cached = requireNotNull(Gpu.discover(io))
        assertTrue(cached.utilizationPaths.isEmpty())
        kernel.file(mali, active)
        val probes = mutableListOf<Boolean>()
        val monitor = Monitor(io, backgroundScope, { refresh ->
            probes += refresh
            if (refresh) Gpu.discover(io) else cached
        }, { null }) { error("GPU sampling does not require CPU topology") }
        val readings = monitor.gpuReadings.take(4).toList().map { requireNotNull(it) }
        assertEquals(listOf(false, true), probes)
        assertTrue(readings.all { it.freqKhz == 630000L })
        assertEquals(listOf(null, null, null, 47f), readings.map { it.load })
        assertNull(readings.last().utilizationIssue)
        assertEquals(47f, monitor.overlayGpu.first()?.load)
        assertEquals(47f, monitor.gpu.first()?.load)
    }

    @Test fun moduleCanSupplyUnprivilegedLoadWithoutDevfreqOrClock() = runTest {
        kernel.file(module, "32")
        val io = kernel.io(HostShell(root = false))
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.MEDIATEK_GED, nodes.adapter)
        assertTrue(nodes.frequencyPaths.isEmpty())
        assertEquals(32f, Gpu.readBusy(nodes, io.readMonitoring(nodes.utilizationPaths)))
        assertNull(Gpu.parseBusy(nodes, "0 100 0"))
    }

    @Test fun gedClockCanCoexistWithLoadOnTheMaliDevice() = runTest {
        val df = "/sys/class/devfreq/48000000.mali"
        kernel.file("$hal/current_freqency", "5 630000").file("$df/cur_freq", "390000000")
            .file("$df/device/utilization", "37 %").file("$df/device/busy_time", "40")
            .file("$df/total_time", "100")
        val io = kernel.io()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.MEDIATEK_GED, nodes.adapter)
        assertEquals(listOf("$df/device/utilization"), nodes.utilizationPaths)
        assertEquals(37f, Gpu.readBusy(nodes, io.readMonitoring(nodes.utilizationPaths)))
        kernel.file("$df/device/total_time", "200").file("$df/device/utilization", "invalid")
        val updated = requireNotNull(Gpu.discover(io))
        assertEquals(20f, Gpu.readBusy(updated, io.readMonitoring(updated.utilizationPaths)))
    }

    @Test fun samsungGedKeepsItsOwnFrequencyControlsAndReadsHalLoad() = runTest {
        kernel.file("/sys/kernel/gpu/gpu_clock", "700000")
            .file("/sys/kernel/gpu/gpu_min_clock", "400000")
            .file("/sys/kernel/gpu/gpu_max_clock", "900000")
            .file("/sys/kernel/gpu/gpu_freq_table", "900000 700000 400000")
            .file("$hal/total_gpu_freq_level_count", "3")
            .file("$hal/custom_boost_gpu_freq", "2")
            .file("$hal/custom_upbound_gpu_freq", "0")
            .file(utilization, "58 0 42")
        val io = kernel.io()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.SAMSUNG_GED, nodes.adapter)
        assertEquals(58f, Gpu.readBusy(nodes, io.readMonitoring(nodes.utilizationPaths)))
        assertEquals("/sys/kernel/gpu/gpu_max_clock", nodes.maxLimit)
    }
}
