package io.github.kernelpilot

import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.GpuAdapter
import io.github.kernelpilot.kernel.MediaTek
import io.github.kernelpilot.kernel.TunableRepository
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SamsungGedTest {
    private val kernel = FakeKernel()
    private val clock = "/sys/kernel/gpu/gpu_clock"
    private val minClock = "/sys/kernel/gpu/gpu_min_clock"
    private val maxClock = "/sys/kernel/gpu/gpu_max_clock"
    private val table = "/sys/kernel/gpu/gpu_freq_table"
    private val floor = "/sys/kernel/ged/hal/custom_boost_gpu_freq"
    private val ceiling = "/sys/kernel/ged/hal/custom_upbound_gpu_freq"
    private val count = "/sys/kernel/ged/hal/total_gpu_freq_level_count"
    private val opps = listOf("955000", "850000", "700000", "390000")
    private val writes = mutableListOf<Pair<String, String>>()

    @After fun cleanup() { kernel.cleanup() }

    private fun samsungNodes() {
        kernel.file(clock, "850000").file(minClock, "850000").file(maxClock, "955000")
            .file(table, opps.joinToString(" ")).file("/sys/kernel/gpu/gpu_governor", "Default", writable = false)
    }

    private fun gedNodes() {
        kernel.file(floor, "2").file(ceiling, "0").file(count, "4")
    }

    private fun write(path: String, value: String) =
        "printf '%s\\n' ${q(value)} > ${q(File(kernel.root, path.removePrefix("/")).path)}"

    private fun sysfsShell(overrideFloor: String? = null, failFloor: Boolean = false) = HostShell { script ->
        for ((ski, ged) in listOf(minClock to floor, maxClock to ceiling)) {
            val index = opps.indexOfFirst { script == write(ski, it) }
            if (index < 0) continue
            writes += ski to opps[index]
            if (ski == minClock && failFloor) return@HostShell "echo 'Permission denied' >&2; exit 13"
            val actual = overrideFloor?.takeIf { ski == minClock } ?: index.toString()
            return@HostShell write(ged, actual)
        }
        script
    }

    @Test fun selectsSkiOnlyForSamsungLegacyGedWithAValidSegmentTable() = runTest {
        samsungNodes()
        val io = kernel.io()
        assertEquals(GpuAdapter.EXYNOS, Gpu.discover(io)?.adapter)
        gedNodes()
        val nodes = requireNotNull(Gpu.discover(io))
        assertEquals(GpuAdapter.SAMSUNG_GED, nodes.adapter)
        assertEquals(opps.mapIndexed { index, frequency -> index to frequency.toLong() }.toMap(), nodes.gpuOpps)
        assertEquals(opps.reversed().map(String::toLong), nodes.hardwareFrequencies)

        kernel.file(count, "5")
        assertEquals(GpuAdapter.EXYNOS, Gpu.discover(io)?.adapter)
        kernel.file(count, "4").file(table, "390000 700000 850000 955000")
        assertEquals(GpuAdapter.EXYNOS, Gpu.discover(io)?.adapter)
        kernel.file(table, opps.joinToString(" ")).file(MediaTek.OPP, "[0] freq = 955000, volt = 78125")
        assertEquals(GpuAdapter.EXYNOS, Gpu.discover(io)?.adapter)
    }

    @Test fun readsRequestsSeparatelyFromInteractionBoostAndThermalCeiling() = runTest {
        samsungNodes()
        gedNodes()
        val shell = sysfsShell()
        val io = kernel.io(shell, direct = false)
        val nodes = requireNotNull(Gpu.discover(io))
        val specs = Gpu.controlSpecs(io, nodes)
        assertFalse(specs.any { it.id in setOf("mtk.ged.floor", "mtk.ged.cap", "gpu.gov") })
        val repo = TunableRepository(io)
        suspend fun live() = repo.load(specs).associateBy { it.spec.id }
        val before = live()
        val min = before.getValue("gpu.min").spec
        assertEquals("Min freq", min.label)
        assertEquals("Max freq", before.getValue("gpu.max").spec.label)
        assertEquals("Effective min freq", before.getValue("gpu.effective.min").spec.label)
        assertEquals("Effective max freq", before.getValue("gpu.effective.max").spec.label)
        assertEquals(Availability.WRITABLE, before.getValue(min.id).availability)
        assertEquals(opps.reversed(), before.getValue(min.id).choices)
        assertEquals("700000", before.getValue(min.id).value)
        assertEquals("850000", before.getValue("gpu.effective.min").value)
        assertEquals(850000L, Gpu.freqToSample(clock, kernel.read(clock)))

        assertEquals(WriteOutcome.Applied("700000"), repo.apply(min, "700000"))
        assertEquals("2", kernel.read(floor))
        assertEquals("0", kernel.read(ceiling))
        kernel.file(minClock, "700000").file(clock, "955000")
        assertEquals("700000", live().getValue(min.id).value)
        assertEquals("700000", live().getValue("gpu.effective.min").value)
        assertEquals(955000L, Gpu.freqToSample(clock, kernel.read(clock)))

        kernel.file(minClock, "955000").file(maxClock, "850000")
        val limited = live()
        assertEquals("700000", limited.getValue(min.id).value)
        assertEquals("955000", limited.getValue("gpu.max").value)
        assertEquals("850000", limited.getValue("gpu.effective.max").value)
        assertEquals("850000", limited.getValue("gpu.effective.min").value)
        val monitor = Gpu.monitorLimits(nodes, mapOf(minClock to "955000", maxClock to "850000"))
        assertEquals(850000L, monitor.minKhz)
        assertEquals(850000L, monitor.maxKhz)

        assertEquals(WriteOutcome.Applied("390000"), repo.apply(min, "390000"))
        assertEquals("3", kernel.read(floor))
        assertEquals("0", kernel.read(ceiling))
        assertEquals("390000", live().getValue(min.id).value)
        assertEquals("850000", live().getValue("gpu.effective.min").value)

        // Another client can change the shared request after the app's write succeeded.
        kernel.file(floor, "2")
        assertEquals("700000", live().getValue(min.id).value)
        assertEquals("850000", live().getValue("gpu.effective.min").value)
        assertEquals(listOf(minClock to "700000", minClock to "390000"), writes)
        assertFalse(shell.log.any { "chmod" in it })
    }

    @Test fun validatesAndReportsACompetingCustomRequestThroughGedReadback() = runTest {
        samsungNodes()
        gedNodes()
        kernel.file(ceiling, "2")
        val io = kernel.io(sysfsShell(overrideFloor = "3"))
        val min = Gpu.specs(io, requireNotNull(Gpu.discover(io))).single { it.id == "gpu.min" }
        val repo = TunableRepository(io)
        assertTrue(repo.apply(min, "850000") is WriteOutcome.Failed)
        assertTrue(repo.apply(min, "1") is WriteOutcome.Failed)
        assertTrue(writes.isEmpty())
        assertEquals(WriteOutcome.Overridden("700000", "390000"), repo.apply(min, "700000"))
        assertEquals("390000", repo.load(listOf(min)).single().value)
        assertEquals("2", kernel.read(ceiling))
        assertEquals(listOf(minClock to "700000"), writes)

        val deniedIo = kernel.io(sysfsShell(failFloor = true))
        assertEquals(WriteOutcome.Failed("Permission denied", 13),
            TunableRepository(deniedIo).apply(min, "700000"))
        assertEquals("3", kernel.read(floor))
    }

    @Test fun appliesExistingKhzBootValuesInRequestedLimitOrder() = runTest {
        samsungNodes()
        gedNodes()
        kernel.file(maxClock, "390000")
        val io = kernel.io(sysfsShell())
        val specs = Gpu.controlSpecs(io, requireNotNull(Gpu.discover(io))).associateBy { it.id }
        val max = specs.getValue("gpu.max")
        val min = specs.getValue("gpu.min")
        assertTrue(max.allowBoot && min.allowBoot)
        val repo = TunableRepository(io)
        val results = mutableListOf<WriteOutcome>()
        repo.applyAll(listOf(max to "700000", min to "700000")) { _, result -> results += result }
        assertEquals(listOf(minClock to "700000", maxClock to "700000"), writes)
        assertEquals("2", kernel.read(ceiling))

        repo.applyAll(listOf(min to "850000", max to "955000")) { _, result -> results += result }
        assertEquals(listOf(maxClock to "955000", minClock to "850000"), writes.takeLast(2))
        assertEquals("1", kernel.read(floor))
        assertEquals("0", kernel.read(ceiling))
        assertEquals(List(2) { WriteOutcome.Applied("700000") } +
            listOf(WriteOutcome.Applied("955000"), WriteOutcome.Applied("850000")), results)
    }

    @Test fun usesIndependentGedBottomFloorThatSurvivesPowerHalResets() = runTest {
        samsungNodes()
        gedNodes()
        val gedBridge = "/proc/ged"
        val bottomFreq = "/sys/module/ged/parameters/gpu_bottom_freq"
        val helper = File(kernel.root, "libkernelpilot_ged.so").apply { writeText("") }
        kernel.file(gedBridge, "").file(bottomFreq, "390000").file(floor, "3").file(minClock, "390000")

        val gedCalls = mutableListOf<Int>()
        var overrideBottom: String? = null
        var failHelper = false
        val helperPrefix = "${q(helper.absolutePath)} boost-gpu-freq "
        val shell = HostShell { script ->
            if (script.startsWith(helperPrefix)) {
                val level = script.removePrefix(helperPrefix).trim().toInt()
                gedCalls += level
                if (failHelper) return@HostShell "echo 'GED bridge rejected boost request (1)' >&2; exit 1"
                val oppIdx = (opps.size - 1) - level
                val khz = overrideBottom ?: opps[oppIdx]
                val custKhz = opps[kernel.read(floor).toInt()].toLong()
                val effective = maxOf(khz.toLong(), custKhz).toString()
                return@HostShell write(bottomFreq, khz) + "\n" + write(minClock, effective)
            }
            val maxIndex = opps.indexOfFirst { script == write(maxClock, it) }
            if (maxIndex >= 0) {
                writes += maxClock to opps[maxIndex]
                return@HostShell write(ceiling, maxIndex.toString())
            }
            script
        }

        val io = kernel.io(shell, direct = false, gedExecutable = helper)
        val nodes = requireNotNull(Gpu.discover(io))
        val specs = Gpu.controlSpecs(io, nodes)
        val repo = TunableRepository(io)
        suspend fun live() = repo.load(specs).associateBy { it.spec.id }

        val initial = live()
        val min = initial.getValue("gpu.min").spec
        val max = initial.getValue("gpu.max").spec
        assertEquals(Availability.WRITABLE, initial.getValue("gpu.min").availability)
        assertTrue(min.allowBoot && max.allowBoot)
        assertEquals("390000", initial.getValue("gpu.min").value)

        // Setting 850 MHz (opp index 1 of 4) sends inverted level (3 - 1 = 2) via /proc/ged.
        assertEquals(WriteOutcome.Applied("850000"), repo.apply(min, "850000"))
        assertEquals(listOf(2), gedCalls)
        assertEquals("850000", kernel.read(bottomFreq))
        assertEquals("850000", kernel.read(minClock))
        assertEquals("3", kernel.read(floor))

        // Simulate PowerHAL boost (opp 0 = 955 MHz) followed by release (opp 3 = 390 MHz):
        // g_bottom_freq_id keeps the user's 850 MHz floor intact and max control compares against it.
        kernel.file(floor, "0").file(minClock, "955000")
        assertEquals("850000", live().getValue("gpu.min").value)
        assertEquals("955000", live().getValue("gpu.effective.min").value)
        assertEquals(WriteOutcome.Applied("850000"), repo.apply(max, "850000"))
        assertTrue(repo.apply(max, "700000") is WriteOutcome.Failed)

        kernel.file(floor, "3").file(minClock, "850000")
        assertEquals("850000", live().getValue("gpu.min").value)
        assertEquals("850000", live().getValue("gpu.effective.min").value)

        // Clearing back to lowest freq sends level 0.
        assertEquals(WriteOutcome.Applied("390000"), repo.apply(min, "390000"))
        assertEquals(listOf(2, 0), gedCalls)
        assertEquals("390000", kernel.read(bottomFreq))

        // Boot/profile applyAll preserves raise and lower ordering across max and min.
        assertEquals(WriteOutcome.Applied("955000"), repo.apply(max, "955000"))
        val ordered = mutableListOf<WriteOutcome>()
        repo.applyAll(listOf(max to "700000", min to "700000")) { _, res -> ordered += res }
        repo.applyAll(listOf(min to "850000", max to "955000")) { _, res -> ordered += res }
        assertEquals(
            listOf(
                WriteOutcome.Applied("700000"), WriteOutcome.Applied("700000"),
                WriteOutcome.Applied("955000"), WriteOutcome.Applied("850000"),
            ),
            ordered,
        )

        // Overridden readback and ioctl errors are reported cleanly.
        overrideBottom = "700000"
        assertEquals(WriteOutcome.Overridden("850000", "700000"), repo.apply(min, "850000"))
        overrideBottom = null
        failHelper = true
        assertEquals(WriteOutcome.Failed("GED bridge rejected boost request (1)", 1), repo.apply(min, "850000"))

        // Non-root exposes NEEDS_ROOT; invalid gpu_bottom_freq falls back to gpu_min_clock.
        val noRootIo = kernel.io(HostShell(root = false), direct = true, gedExecutable = helper)
        val noRootMin = TunableRepository(noRootIo).load(Gpu.controlSpecs(noRootIo, nodes)).single { it.spec.id == "gpu.min" }
        assertEquals(Availability.NEEDS_ROOT, noRootMin.availability)
        assertEquals("700000", noRootMin.value)

        kernel.file(bottomFreq, "0")
        val fallbackMin = Gpu.controlSpecs(io, nodes).single { it.id == "gpu.min" }
        assertTrue(fallbackMin.requiresWritablePath)
        assertFalse(shell.log.any { "chmod" in it })
    }
}
