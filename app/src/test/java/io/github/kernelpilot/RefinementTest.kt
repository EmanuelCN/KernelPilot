package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.GlInfo
import io.github.kernelpilot.kernel.Gpu
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.Sched
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.monitor.KernelLogStream
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.monitor.TemperatureOrder
import io.github.kernelpilot.monitor.ThermalReading
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefinementTest {
    @Test fun poppRequiresTheLegacyStoreAndTheWriteModeBit() = runBlocking {
        val dir = "/sys/class/kgsl/kgsl-3d0"
        val path = "$dir/popp"
        val kernel = FakeKernel()
            .file("$dir/gpuclk", "500000000")
            .file(path, "0")
        val shell = kernel.shell()
        val io = kernel.io(shell)
        val repo = TunableRepository(io)
        suspend fun popp() = repo.load(Gpu.specs(io, requireNotNull(Gpu.discover(io))))
            .single { it.spec.id == "gpu.kgsl.popp" }

        val noStore = popp()
        assertEquals(Availability.READ_ONLY, noStore.availability)
        assertFalse(noStore.showsBootControl(armed = true))
        kernel.file("/proc/kallsyms", "00000000 t kgsl_popp_store\n")
        val withStore = popp()
        assertEquals(Availability.WRITABLE, withStore.availability)
        assertTrue(withStore.showsBootControl(armed = false))
        kernel.file(path, "0", writable = false)
        assertEquals(Availability.READ_ONLY, popp().availability)
        val probe = shell.log.last { "kgsl_popp_store" in it }
        val nextCommand = shell.run("$probe\necho shell-still-running")
        assertEquals("shell-still-running", nextCommand.text)
    }

    @Test fun memoryAndSchedulerLabelsKeepTheirRawIdentities() = runBlocking {
        val vmPath = "/proc/sys/vm/numa_stat"
        val schedPath = "/proc/sys/kernel/sched_rr_timeslice_ms"
        val kernel = FakeKernel().file(vmPath, "1").file(schedPath, "100")
        val io = kernel.io()
        val vm = Memory.vmSpecs(io).single()
        val sched = Sched.specs(io).single()
        assertEquals("NUMA stat", vm.label)
        assertEquals("vm.numa_stat", vm.id)
        assertEquals(vmPath, vm.path)
        assertEquals("Sched RR timeslice ms", sched.label)
        assertEquals("sched.sched_rr_timeslice_ms", sched.id)
        assertEquals(schedPath, sched.path)
    }

    @Test fun glVersionHidesTheEntireAdrenoGitBuildBlockAndKeepsTheDate() {
        val adreno = "V@0676.74 (GIT@331d135022, I2ffb9e077a, 1752229857) (Date:07/11/25)"
        assertEquals("OpenGL ES 3.2 · V@0676.74 · 07/11/25",
            GlInfo.displayVersion("OpenGL ES 3.2 $adreno"))
        assertEquals("OpenGL ES 3.1 · V@512.3",
            GlInfo.displayVersion("OpenGL ES 3.1 V@512.3 (GIT@abc123)"))
    }

    @Test fun glVersionHidesMaliBuildDetailsAfterKnownDottedReleaseMarkers() {
        assertEquals("OpenGL ES 3.2 v1.r32p1-01rel0",
            GlInfo.displayVersion("OpenGL ES 3.2 v1.r32p1-01rel0.abcdef1234567890"))
        assertEquals("OpenGL ES 3.2 v1.r36p0-01eac0",
            GlInfo.displayVersion("OpenGL ES 3.2 v1.r36p0-01eac0.vendor_build"))
        assertEquals("OpenGL ES 3.2 v1.r49p1-03bet0",
            GlInfo.displayVersion("OpenGL ES 3.2 v1.r49p1-03bet0.4fc328bba6e40f10f4bc96d62f5ee40a"))
        assertEquals("OpenGL ES 3.0 r7p0-03dev1",
            GlInfo.displayVersion("OpenGL ES 3.0 r7p0-03dev1.vendor_revision"))
    }

    @Test fun glVersionKeepsRawMaliWhenNoKnownDottedReleaseMarkerMatches() {
        for (raw in listOf(
            "OpenGL ES 3.2 v1.r44p0-01rel0 abcdef1234567890",
            "OpenGL ES 3.0 v2.r52p0-01custom0.vendor.build",
            "OpenGL ES 3.0 v1.r5p1",
        )) assertEquals(raw, GlInfo.displayVersion(raw))
        val opaque = "OpenGL ES 3.2 Vendor release git@abcdef123456"
        assertEquals(opaque, GlInfo.displayVersion(opaque, "Mali-G710"))
    }

    @Test fun glVersionPreservesOtherDriverDetails() {
        val opaqueBuild = "Vendor build abcdef1234567890abcdef1234567890"
        assertEquals("OpenGL ES 3.2 · $opaqueBuild", GlInfo.displayVersion("OpenGL ES 3.2 $opaqueBuild"))
        assertEquals("OpenGL ES 3.2 · v1.vendor49-99vendor0.a1b2c3d",
            GlInfo.displayVersion("OpenGL ES 3.2 v1.vendor49-99vendor0.a1b2c3d"))
        assertEquals("OpenGL ES 3.2 · Mesa 25.1", GlInfo.displayVersion("OpenGL ES 3.2 Mesa 25.1"))
        assertEquals("OpenGL ES 3.2", GlInfo.displayVersion("OpenGL ES 3.2"))
        val unknown = "GLES 3.2 Vendor build (1234567)"
        assertEquals(unknown, GlInfo.displayVersion(unknown))
        assertNull(GlInfo.displayVersion(" "))
        assertNull(GlInfo.displayVersion(null))
    }

    @Test fun ioAndGpuLabelsAreReadableAndKeepTheirRawIdentities() = runBlocking {
        val ahead = "/sys/block/sda/queue/read_ahead_kb"
        val batch = "/sys/block/sda/queue/iosched/fifo_batch"
        val clock = "/sys/class/kgsl/kgsl-3d0/force_clk_on"
        val io = FakeKernel()
            .file(ahead, "128")
            .file(batch, "16")
            .file("/sys/block/sda/queue/scheduler", "[mq-deadline] none")
            .file("/sys/class/kgsl/kgsl-3d0/gpuclk", "500000000")
            .file(clock, "0")
            .io()
        val queue = Block.queueSpecs(io, "sda").single()
        val scheduler = Block.ioschedSpecs(io, "sda").single()
        val gpu = Gpu.specs(io, requireNotNull(Gpu.discover(io))).single { it.path == clock }

        assertEquals(listOf("Read ahead KB", "FIFO batch", "Force clock on"), listOf(queue.label, scheduler.label, gpu.label))
        assertEquals(listOf(ahead, batch, clock), listOf(queue.path, scheduler.path, gpu.path))
        assertEquals(listOf("io.sda.q.read_ahead_kb", "io.sda.iosched.mq-deadline.fifo_batch", "gpu.kgsl.force_clk_on"),
            listOf(queue.id, scheduler.id, gpu.id))
    }

    @Test fun sensorCategoriesDoNotConfuseBatterySocAndSocTemperature() {
        fun zone(type: String) = Thermal.Zone(0, type, "")
        assertEquals(Thermal.Category.CPU, zone("cpuss-0").category)
        assertEquals(Thermal.Category.GPU, zone("gpuss-0").category)
        assertEquals(Thermal.Category.MEMORY, zone("ddr").category)
        assertEquals(Thermal.Category.SOC, zone("soc_max").category)
        assertEquals(Thermal.Category.BATTERY, zone("socd").category)
        assertEquals(Thermal.Unit.PERCENT, zone("socd").unit)
        assertEquals(Thermal.Unit.MILLIVOLTS, zone("vbat").unit)
        assertEquals(Thermal.Unit.MILLIAMPS, zone("pm8550b-ibat-lvl0").unit)
        assertEquals(Thermal.Unit.LEVEL, zone("pm8550-bcl-lvl0").unit)
        assertEquals(Thermal.Category.POWER, zone("pm8550b_tz").category)
        assertEquals(Thermal.Category.MODEM, zone("sdr1_pa").category)
        assertEquals(Thermal.Category.OTHER, zone("tsens_tz_sensor1").category)
    }

    @Test fun temperatureOrderIsStableAndKeepsUnavailableReadingsLast() {
        fun reading(id: Int, celsius: Float?) = ThermalReading(Thermal.Zone(id, "ddr", ""), celsius)
        val values = listOf(reading(0, 34f), reading(1, null), reading(2, 25f), reading(3, 34f))
        fun ids(order: TemperatureOrder) = order.readings(values).map { it.zone.index }
        assertEquals(listOf(0, 1, 2, 3), ids(TemperatureOrder.DEFAULT))
        assertEquals(listOf(2, 0, 3, 1), ids(TemperatureOrder.ASCENDING))
        assertEquals(listOf(0, 3, 2, 1), ids(TemperatureOrder.DESCENDING))
    }

    @Test fun displayedOverlayEndpointsUseExactOpacity() {
        assertEquals(0f, PerfMonService.windowOpacity(0f))
        assertEquals(0f, PerfMonService.windowOpacity(0.004f))
        assertEquals(0.005f, PerfMonService.windowOpacity(0.005f))
        assertEquals(0.1f, PerfMonService.windowOpacity(0.1f))
        assertEquals(1f, PerfMonService.windowOpacity(0.99999f))
        assertEquals(1f, PerfMonService.windowOpacity(0.995f))
        assertEquals(0.587f, PerfMonService.windowOpacity(0.587f))
    }

    @Test fun dmesgWatermarkUsesKmsgMicroseconds() {
        assertEquals(23_882_663_244L, KernelLogStream.historyTimeUs("23882.663244"))
        assertEquals(10_120_000L, KernelLogStream.historyTimeUs("10.12"))
        assertNull(KernelLogStream.historyTimeUs(""))
        assertNull(KernelLogStream.historyTimeUs("10"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun kernelLogPublishesAnAtomicTailAsSoonAsTheWatermarkArrives() = runTest {
        val old = Parse.KmsgRecord(10, 100, 6, "old")
        val newest = Parse.KmsgRecord(11, 200, 6, "tail")
        val events = flow {
            emit(KernelLogStream.Event.History(newest.timeUs))
            emit(KernelLogStream.Event.Records(listOf(old)))
            emit(KernelLogStream.Event.Records(listOf(newest)))
            awaitCancellation()
        }

        val first = KernelLogStream.batchRecords(events, afterSequence = null).first()
        assertTrue(first.initial)
        assertEquals(listOf(old, newest), first.records)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun kernelLogAcknowledgesACachedTailAndOnlyAppendsNewSequences() = runTest {
        val cached = Parse.KmsgRecord(10, 100, 6, "cached")
        val live = Parse.KmsgRecord(11, 200, 6, "live")
        val events = flowOf(
            KernelLogStream.Event.History(cached.timeUs),
            KernelLogStream.Event.Records(listOf(cached)),
            KernelLogStream.Event.Records(listOf(live)),
        )

        val batches = KernelLogStream.batchRecords(events, afterSequence = cached.seq).toList()
        assertEquals(listOf(true, false), batches.map { it.initial })
        assertEquals(listOf(emptyList(), listOf(live)), batches.map { it.records })
    }
}
