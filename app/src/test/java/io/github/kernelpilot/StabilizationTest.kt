package io.github.kernelpilot

import android.content.ContextWrapper
import io.github.kernelpilot.boot.BootGuard
import io.github.kernelpilot.boot.BootGuardState
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.data.AppProfile
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.SpecialParams
import io.github.kernelpilot.flash.BackupMeta
import io.github.kernelpilot.flash.FlashException
import io.github.kernelpilot.flash.FlashLog
import io.github.kernelpilot.flash.Flasher
import io.github.kernelpilot.flash.KernelUpdates
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.RootStream
import io.github.kernelpilot.flash.hex
import io.github.kernelpilot.kernel.Availability
import io.github.kernelpilot.kernel.Block
import io.github.kernelpilot.kernel.FreqUnit
import io.github.kernelpilot.kernel.Memory
import io.github.kernelpilot.kernel.TunableRepository
import io.github.kernelpilot.kernel.TunableSpec
import io.github.kernelpilot.kernel.ValueKind
import io.github.kernelpilot.kernel.migrateSaved
import io.github.kernelpilot.monitor.BatteryStatsParser
import io.github.kernelpilot.monitor.BatteryTracker
import io.github.kernelpilot.profiles.ProfileApplier
import io.github.kernelpilot.profiles.SpecialSettings
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random

/** Regression tests for the stabilisation pass (U01–U05, P01–P16). */
class StabilizationTest {
    private val k = FakeKernel()
    @After fun tearDown() { k.cleanup(); RootStream.launcher = listOf("su", "-c") }

    // ---------------------------------------------------------------- U02 loading and caching

    @Test fun batteryPowerUsesMicroampsEvenAtLowCurrent() {
        val battery = io.github.kernelpilot.monitor.BatteryNow(90f, 0, 0, null, 4500, -15_000)
        assertEquals(-0.0675, battery.watts!!, 0.0001)
        assertEquals(0.0, battery.copy(currentUa = 0).watts!!, 0.0)
        assertEquals(0.0675, battery.notificationWatts!!, 0.0001)
        assertNull(battery.copy(voltageMv = null).notificationWatts)
        assertNull(battery.copy(currentUa = null).notificationWatts)
        assertNull(battery.copy(currentUa = 15_000).notificationWatts)
        assertNull(battery.copy(plugged = 1).notificationWatts)
        assertEquals(0.0675, battery.copy(status = android.os.BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = 1, currentUa = 15_000).notificationWatts!!, 0.0001)
    }

    @Test fun discoveryAndLoadShareOneBatch() = runTest {
        for (i in 0 until 30) k.file("/proc/sys/vm/n$i", "$i")
        k.file("/proc/sys/vm/max_map_count", "1", writable = false)
        val shell = HostShell()
        val io = k.io(shell, direct = false)
        val items = io.batch { TunableRepository(io).load(Memory.vmSpecs(io)) }
        assertEquals(31, items.size)
        assertEquals("one metadata scan and one verified read batch", 2, shell.log.size)
        assertEquals(Availability.READ_ONLY, items.first { it.spec.id == "vm.max_map_count" }.availability)
    }

    @Test fun externalChangesAreSeenOnTheNextRefresh() = runTest {
        k.file("/proc/sys/vm/swappiness", "60")
        val io = k.io(HostShell(), direct = false)
        val repo = TunableRepository(io)
        val specs = Memory.vmSpecs(io)
        assertEquals("60", repo.load(specs).single().value)
        k.file("/proc/sys/vm/swappiness", "100") // e.g. a root terminal
        assertEquals("100", repo.load(specs).single().value)
        // Inside one batch values are deliberately memoised; a write still reads back fresh.
        io.batch {
            assertEquals("100", repo.load(specs).single().value)
            assertTrue(repo.apply(specs.single(), "30") is WriteOutcome.Applied)
            assertEquals("30", k.read("/proc/sys/vm/swappiness"))
        }
    }

    @Test fun globDirectoryReadsAnswerMissingNodesWithoutAnotherRoundTrip() = runTest {
        k.file("/sys/block/sda/queue/scheduler", "[mq-deadline] none").file("/sys/block/sda/queue/read_ahead_kb", "128")
            .file("/sys/block/sda/queue/iosched/fifo_batch", "16")
        val shell = HostShell()
        val io = k.io(shell, direct = false)
        io.batch {
            val scheduler = Block.ioschedSpecs(io, "sda")
            val specs = Block.queueSpecs(io, "sda") + scheduler
            TunableRepository(io).load(specs)
            assertEquals(listOf("io.sda.q.read_ahead_kb", "io.sda.iosched.mq-deadline.fifo_batch"), specs.map { it.id })
        }
        assertEquals(2, shell.log.size)
    }

    // ---------------------------------------------------------------- U04 graphs

    @Test fun niceTicksAndUnits() {
        assertEquals(25.0, ChartMath.niceStep(100.0, 4), 1e-9)
        assertEquals(listOf(0.0, 25.0, 50.0, 75.0, 100.0), ChartMath.axis(ChartUnit.PERCENT, 0.0, 100.0).ticks)
        val mib = ChartMath.axis(ChartUnit.BYTES_PER_SEC, 0.0, 8.0 * 1048576)
        assertEquals(" MiB/s", mib.suffix)
        assertEquals("8 MiB/s", ChartMath.label(mib, mib.ticks.last()))
        assertEquals(" GHz", ChartMath.axis(ChartUnit.KHZ, 0.0, 3_187_200.0).suffix)
        assertEquals(" MHz", ChartMath.axis(ChartUnit.KHZ, 0.0, 845_000.0).suffix)
        assertEquals("1.42 GHz", ChartMath.format(ChartUnit.KHZ, 1_420_000.0))
        val wholeMhz = ChartUnit.KHZ_WHOLE_MHZ
        val l3 = ChartMath.axis(wholeMhz, 307_200.0, 1_804_800.0)
        assertEquals(listOf(307_200.0, 1_056_000.0, 1_804_800.0), l3.ticks)
        assertEquals(listOf("307 MHz", "1056 MHz", "1805 MHz"), l3.ticks.map { ChartMath.label(l3, it) })
        assertEquals("1478 MHz", ChartMath.format(wholeMhz, 1_478_400.0))
        assertEquals("—", ChartMath.format(ChartUnit.PERCENT, Double.NaN))
        assertEquals("-512 B/s", ChartMath.format(ChartUnit.BYTES_PER_SEC, -512.0).replace(".00", ""))
    }

    @Test fun resumedChartStartsWithOneNewSample() {
        val ring = io.github.kernelpilot.monitor.Ring(3)
        ring.add(1000, 25f)
        ring.add(2000, 50f)
        val replay = ring.snapshot()
        ring.clear()
        ring.add(20_000, 75f)
        assertEquals(listOf(1000L, 2000L), replay.times.toList())
        assertEquals(listOf(20_000L), ring.snapshot().times.toList())
        assertEquals(listOf(false), ring.snapshot().breaks.toList())
    }

    @Test fun chartFillsItsWindowAsSamplesArrive() {
        assertEquals(6_250L, ChartMath.windowStart(10_000, 9_000, 30_000))
        assertEquals(5_000L, ChartMath.windowStart(15_000, 5_000, 30_000))
        assertEquals(10_000L, ChartMath.windowStart(40_000, 5_000, 30_000))
    }

    @Test fun flatMemorySeriesScrollsUntilAnActualGap() {
        val ring = io.github.kernelpilot.monitor.Ring(4)
        ring.add(1000L, 62f)
        ring.add(2000L, 62f)
        ring.add(3000L, Float.NaN)
        ring.add(6000L, 62f)
        val series = ring.snapshot()

        assertTrue(ChartMath.canScrollFrom(series, 1000L))
        assertEquals(62.0, ChartMath.valueAt(series, 0, 1500.0), 0.0)
        assertFalse(ChartMath.canScrollFrom(series, 2000L))
        assertFalse(ChartMath.canScrollFrom(series, 3000L))
        assertFalse(ChartMath.canScrollFrom(series, 6000L))
    }

    @Test fun movingChartKeepsLeftEdgeAndDoesNotInterpolateAcrossGaps() {
        val ring = io.github.kernelpilot.monitor.Ring(3)
        ring.add(1000, 10f)
        ring.add(4000, 40f)
        ring.add(5000, 50f)
        val previous = ring.snapshot()
        ring.add(6000, Float.NaN)
        val current = ring.snapshot()
        val moving = ChartMath.keepLeftEdge(current, previous)

        assertEquals(listOf(1000L, 4000L, 5000L, 6000L), moving.times.toList())
        assertEquals(listOf(false, true, false, false), moving.breaks.toList())
        assertEquals(-1, ChartMath.sampleAtOrBefore(moving, 999.5))
        assertEquals(10.0, ChartMath.valueAt(moving, ChartMath.sampleAtOrBefore(moving, 3000.0), 3000.0), 0.0)
        assertEquals(45.0, ChartMath.valueAt(moving, ChartMath.sampleAtOrBefore(moving, 4500.0), 4500.0), 0.0)
        assertEquals(50.0, ChartMath.valueAt(moving, ChartMath.sampleAtOrBefore(moving, 5500.0), 5500.0), 0.0)
        assertTrue(ChartMath.valueAt(moving, 3, 6000.0).isNaN())
    }

    @Test fun frequencyRangeKeepsConfiguredLimitsAndVisibleHistory() {
        assertEquals(800_000.0..1_600_000.0, ChartMath.frequencyRange(800_000, 1_600_000, 900_000.0, 1_200_000.0))
        assertEquals(500_000.0..2_000_000.0, ChartMath.frequencyRange(800_000, 1_600_000, 500_000.0, 2_000_000.0))
        val fixed = ChartMath.frequencyRange(800_000, 800_000, Double.NaN, Double.NaN)
        assertTrue(800_000.0 in fixed && fixed.start < fixed.endInclusive)
    }

    @Test fun ringRetainsTimestampsAndGapsAcrossWraparound() {
        val ring = io.github.kernelpilot.monitor.Ring(3)
        ring.add(1000, 25f)
        ring.add(2000, 50f)
        ring.add(5000, 80f)
        ring.add(6000, Float.POSITIVE_INFINITY)
        ring.add(5999, 100f)
        val history = ring.snapshot()
        assertEquals(listOf(2000L, 5000L, 6000L), history.times.toList())
        assertEquals(listOf(false, true, false), history.breaks.toList())
        assertTrue(history.values.last().isNaN())
    }

    @Test fun autoScaleHasFloorAndHysteresis() {
        val floor = 64.0 * 1024
        // Idle trickle: the floor keeps 200 B/s from filling the chart.
        val idle = ChartMath.autoMax(ChartUnit.BYTES_PER_SEC, 200.0, null, floor)
        assertTrue(idle >= floor)
        // Grows at once ...
        val burst = ChartMath.autoMax(ChartUnit.BYTES_PER_SEC, 30.0 * 1048576, idle, floor)
        assertTrue(burst >= 30.0 * 1048576)
        // ... holds while the data use a fair part of it ...
        assertEquals(burst, ChartMath.autoMax(ChartUnit.BYTES_PER_SEC, 20.0 * 1048576, burst, floor), 0.0)
        // ... and shrinks only when the data drop well below it.
        assertTrue(ChartMath.autoMax(ChartUnit.BYTES_PER_SEC, 1.0 * 1048576, burst, floor) < burst)
        // Constant and empty data still give a usable range.
        assertTrue(ChartMath.autoMax(ChartUnit.MBPS, 0.0, null, 100.0) >= 100.0)
        assertEquals(listOf(0.0), ChartMath.ticks(0.0, 0.0, 1.0))
    }

    // ---------------------------------------------------------------- U05 battery usage

    @Test fun batteryUsageCurrentAndroidLayout() {
        // BatteryUsageStats.dump(pw, "  ") on Android 12+: UID lines sit at the heading's own indent.
        val usage = """
            |    Estimated power use (mAh):
            |      Capacity: 4614, Computed drain: 486, actual drain: 461-507
            |      Global
            |        screen: 156 apps: 156 duration: 3h 12m
            |          (screen on)
            |        screen: 150 apps: 150 duration: 3h 0m
            |        cpu: 80.5 apps: 70.1 duration: 2h 1m
            |    UID u0a221: 166 fg: 140 bg: 26.1
            |          cpu=40.0 (fg) screen=120
            |    UID 1000: 31.2
            |    UID u0i12: 0.75
            |    UID u0ai3: 0.25
            |    UID u10a5: 3.0
            |    User 10: 1.0
            |
            |  Per-app mobile ms per packet:
            |    Uid u0a5: 3.2 (2 packets over 5ms) 1x
        """.trimMargin()
        val r = BatteryStatsParser.parse(usage)
        assertEquals(listOf(10221 to 166.0, 1000 to 31.2, 1010005 to 3.0, BatteryStatsParser.ISOLATED to 1.0), r.perUid.map { it.first to it.second })
        assertEquals(156.0, r.components["Screen"]!!, 1e-9)
        assertEquals(80.5, r.components["CPU"]!!, 1e-9)
    }

    @Test fun batteryUsageLegacyLocaleDecimalComma() {
        val r = BatteryStatsParser.parse("  Estimated power use (mAh):\n    Capacity: 3000, Computed drain: 1,5\n    Uid u0a12: 12,5 ( cpu=1,0 )\n    Screen: 7,25\n")
        assertEquals(listOf(10012 to 12.5), r.perUid)
        assertEquals(7.25, r.components["Screen"]!!, 1e-9)
    }

    // ---------------------------------------------------------------- P03 / P08 flashing

    private fun file(bytes: ByteArray) = File.createTempFile("img", ".bin").apply { writeBytes(bytes); deleteOnExit() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).hex()

    @Test fun readbackHashesExactLengthAndDrainsTheRest() {
        RootStream.launcher = listOf("sh", "-c")
        val mib = 1 shl 20
        val data = Random(1).nextBytes(3 * mib)
        val dev = file(data)
        for (len in listOf(mib, mib + 1, 2 * mib - 7, 3 * mib)) // aligned, unaligned (~1 MiB left in the pipe), exact end
            assertEquals("length $len", sha(data.copyOf(len)), Flasher.deviceSha256(dev.path, len.toLong()))
        // A longer device than the image: only the image's bytes count.
        assertEquals(sha(data.copyOf(mib + 4096)), Flasher.deviceSha256(dev.path, (mib + 4096).toLong()))
    }

    @Test fun readbackReportsPrematureEof() {
        RootStream.launcher = listOf("sh", "-c")
        val dev = file(ByteArray(100_000))
        val e = runCatching { Flasher.deviceSha256(dev.path, 200_000) }.exceptionOrNull()
        assertTrue("got $e", e is FlashException && e.message!!.contains("Short read"))
    }

    @Test fun backupOnlyPartitionsAreRejectedBeforeAnyWrite() = runBlocking {
        val shell = HostShell()
        val flasher = Flasher(ContextWrapper(null), shell)
        RootStream.launcher = listOf("false") // any root process would fail the test below
        val img = file(ByteArray(4096))
        val vbmeta = Partition("vbmeta", "_a", "/dev/block/by-name/vbmeta_a", 65536)
        val e = runCatching { flasher.flashImage(img, vbmeta, FlashLog(null)) }.exceptionOrNull()
        assertTrue("got $e", e is FlashException && e.message!!.contains("backup-only"))
        val meta = BackupMeta("x", 0, "vbmeta", "_a", 65536, "0".repeat(64))
        val r = runCatching { flasher.restore(img.parentFile!!, meta, PartitionLayout("/dev", true, false, "_a", listOf(vbmeta)), FlashLog(null)) }.exceptionOrNull()
        assertTrue("got $r", r is FlashException && r.message!!.contains("backup-only"))
        assertTrue("no root command ran", shell.log.isEmpty())
    }

    // ---------------------------------------------------------------- P06 units

    @Test fun gpuHzSelectionPersistsInNodeUnits() = runTest {
        val n = "/sys/class/kgsl/kgsl-3d0/devfreq/max_freq"
        k.file(n, "585000000")
        val spec = TunableSpec("gpu.max", n, "Max", ValueKind.FREQ, staticChoices = listOf("305000000", "585000000", "680000000"))
        val out = TunableRepository(k.io()).apply(spec, "680000000")
        assertTrue(out is WriteOutcome.Applied)
        assertEquals("680000000", k.read(n))
        // Old builds saved the kHz readback; it maps back only when one supported value matches.
        assertEquals("680000000", spec.migrateSaved("680000"))
        assertEquals("680000000", spec.migrateSaved("680000000"))
        assertEquals("123", spec.migrateSaved("123"))
        val cpu = TunableSpec("cpu.max", "/x", "Max", ValueKind.FREQ, staticChoices = listOf("2016000"), freqUnit = FreqUnit.KHZ)
        assertEquals("2016", cpu.migrateSaved("2016"))
        assertTrue(TunableRepository(k.io()).apply(spec, spec.migrateSaved("305000")) is WriteOutcome.Applied)
        assertEquals("305000000", k.read(n))
    }

    // ---------------------------------------------------------------- P07 zram

    private fun zramShell(): HostShell {
        val swaps = File(k.root, "proc/swaps").path
        val funcs = """
            swapoff() { grep -v zram0 '$swaps' > '$swaps.t'; mv '$swaps.t' '$swaps'; }
            swapon() { echo '/dev/block/zram0 partition 4194300 0 32767' >> '$swaps'; }
            mkswap() { :; }
            zreset() { echo 0 > "${'$'}1/disksize"; echo 'lzo [lz4] zstd' > "${'$'}1/comp_algorithm"; }
            zalg() { case " lzo lz4 zstd " in *" ${'$'}1 "*) echo "lzo lz4 zstd" | sed "s/${'$'}1/[${'$'}1]/" > "${'$'}2/comp_algorithm";; *) return 1;; esac; }
        """.trimIndent()
        return HostShell { s -> funcs + "\n" + s.replace(Regex("echo 1 > '([^']*)/reset'"), "zreset '$1'").replace(Regex("echo ('[^']*') > '([^']*)/comp_algorithm'"), "zalg $1 '$2'") }
    }

    private fun zram(on: Boolean) {
        k.file("/sys/block/zram0/disksize", "4294967296").file("/sys/block/zram0/comp_algorithm", "lzo [lz4] zstd").file("/sys/block/zram0/reset", "")
            .file("/proc/swaps", "Filename Type Size Used Priority\n" + if (on) "/dev/block/zram0 partition 4194300 0 32767\n" else "")
    }

    @Test fun zramBootOrderKeepsRequestedDisabledState() = runTest {
        zram(on = true)
        val io = k.io(zramShell())
        val specs = Memory.zramSpecs(io).associateBy { it.id }
        assertEquals(listOf("zram.algorithm", "zram.size", "zram.enabled"), specs.values.sortedBy { it.order }.map { it.id })
        // Saved: off, 2 GiB, zstd; applied in boot order.
        val results = ArrayList<WriteOutcome>()
        TunableRepository(io).applyAll(listOf(specs["zram.enabled"]!! to "0", specs["zram.size"]!! to "2147483648", specs["zram.algorithm"]!! to "zstd")) { _, o -> results += o }
        assertTrue(results.toString(), results.all { it is WriteOutcome.Applied })
        assertFalse("explicitly disabled zram must stay off", k.read("/proc/swaps").contains("zram0"))
        assertEquals("2147483648", k.read("/sys/block/zram0/disksize"))
        assertEquals("lzo lz4 [zstd]", k.read("/sys/block/zram0/comp_algorithm"))
    }

    @Test fun zramAlgorithmChangeKeepsSizeAndState() = runTest {
        zram(on = false)
        val io = k.io(zramShell())
        val repo = TunableRepository(io)
        val algo = Memory.zramSpecs(io).first { it.id == "zram.algorithm" }
        assertTrue(repo.apply(algo, "zstd") is WriteOutcome.Applied)
        assertEquals("4294967296", k.read("/sys/block/zram0/disksize"))
        assertFalse(k.read("/proc/swaps").contains("zram0"))
        zram(on = true)
        assertTrue(repo.apply(algo, "zstd") is WriteOutcome.Applied)
        assertTrue(k.read("/proc/swaps").contains("zram0"))
        assertEquals("4294967296", k.read("/sys/block/zram0/disksize"))
        // Enabling with a size turns swap on; resizing while on keeps it on.
        val specs = Memory.zramSpecs(io).associateBy { it.id }
        assertTrue(repo.apply(specs["zram.size"]!!, "1073741824") is WriteOutcome.Applied)
        assertTrue(k.read("/proc/swaps").contains("zram0"))
        assertTrue(repo.apply(specs["zram.enabled"]!!, "0") is WriteOutcome.Applied)
        assertTrue(repo.apply(specs["zram.enabled"]!!, "1") is WriteOutcome.Applied)
        assertTrue(k.read("/proc/swaps").contains("zram0"))
    }

    // ---------------------------------------------------------------- P04 / P05 / P13 profiles

    private val settingsDir: File = Files.createTempDirectory("android").toFile()

    private fun android(initial: Map<String, String> = mapOf(
        "global.wifi_on" to "1", "global.low_power" to "0", "secure.location_mode" to "3",
        "system.accelerometer_rotation" to "1", "system.user_rotation" to "0",
        "system.screen_brightness_mode" to "1", "system.screen_brightness" to "143",
        "phys.size" to "1080x2400", "phys.density" to "420",
    )): HostShell {
        initial.forEach { (f, v) -> File(settingsDir, f).writeText(v + "\n") }
        val d = settingsDir.path
        val funcs = """
            settings() { case "${'$'}1" in get) cat "$d/${'$'}2.${'$'}3" 2>/dev/null || echo null;; put) echo "${'$'}4" > "$d/${'$'}2.${'$'}3";; esac; }
            wm() { if [ "${'$'}2" = reset ]; then rm -f "$d/wm.${'$'}1"; elif [ -n "${'$'}2" ]; then echo "${'$'}2" > "$d/wm.${'$'}1"; else echo "Physical ${'$'}1: ${'$'}(cat $d/phys.${'$'}1)"; [ -f "$d/wm.${'$'}1" ] && echo "Override ${'$'}1: ${'$'}(cat $d/wm.${'$'}1)"; fi; }
            svc() { if [ "${'$'}2" = enable ]; then echo 1 > "$d/global.wifi_on"; else echo 0 > "$d/global.wifi_on"; fi; }
        """.trimIndent()
        return HostShell { s -> funcs + "\n" + s }
    }

    private fun setting(name: String) = File(settingsDir, name).readText().trim()

    private fun kernelForProfiles(): List<TunableSpec> {
        k.file("/proc/sys/vm/swappiness", "60").file("/proc/sys/vm/dirty_ratio", "20").file("/proc/sys/kernel/sched_boost", "0")
        return listOf(
            TunableSpec("vm.swappiness", "/proc/sys/vm/swappiness", "swappiness", ValueKind.INT),
            TunableSpec("vm.dirty_ratio", "/proc/sys/vm/dirty_ratio", "dirty_ratio", ValueKind.INT),
            TunableSpec("sched.sched_boost", "/proc/sys/kernel/sched_boost", "sched_boost", ValueKind.INT),
        )
    }

    private fun applier(shell: HostShell, specs: List<TunableSpec>) = ProfileApplier(TunableRepository(k.io(shell)), shell, { specs }, sdk = 28)

    @Test fun kernelOnlyProfileNeverTouchesAndroidSettings() = runTest {
        val shell = android(); val specs = kernelForProfiles()
        val a = applier(shell, specs)
        a.apply(AppProfile("A", kernel = mapOf("vm.swappiness" to "100")))
        a.restore()
        assertEquals("60", k.read("/proc/sys/vm/swappiness"))
        assertTrue(shell.log.none { it.contains("settings put") || it.contains("svc wifi") || it.contains("wm size") })
        assertEquals("1", setting("system.accelerometer_rotation")); assertEquals("1", setting("system.screen_brightness_mode"))
    }

    @Test fun switchingProfilesRestoresEverySettingWithOverlapAndDisjointSets() = runTest {
        val shell = android(); val specs = kernelForProfiles()
        val a = applier(shell, specs)
        a.apply(AppProfile("A", kernel = mapOf("vm.swappiness" to "100", "vm.dirty_ratio" to "30")))
        assertEquals("30", k.read("/proc/sys/vm/dirty_ratio"))
        a.apply(AppProfile("B", kernel = mapOf("vm.swappiness" to "10", "sched.sched_boost" to "1")))
        assertEquals("A's exclusive setting does not leak into B", "20", k.read("/proc/sys/vm/dirty_ratio"))
        assertEquals("10", k.read("/proc/sys/vm/swappiness")); assertEquals("1", k.read("/proc/sys/kernel/sched_boost"))
        a.restore()
        assertEquals("original kept across A -> B, not B's value", "60", k.read("/proc/sys/vm/swappiness"))
        assertEquals("0", k.read("/proc/sys/kernel/sched_boost")); assertEquals("20", k.read("/proc/sys/vm/dirty_ratio"))
        assertEquals(emptySet<String>() to emptySet<SpecialSettings.Field>(), a.pending)
        // Repeating the cycle is idempotent.
        repeat(2) { a.apply(AppProfile("A", kernel = mapOf("vm.swappiness" to "100"))); a.restore() }
        assertEquals("60", k.read("/proc/sys/vm/swappiness"))
    }

    @Test fun brightnessAndRotationModesAreRestored() = runTest {
        val shell = android(); val specs = kernelForProfiles()
        val a = applier(shell, specs)
        a.apply(AppProfile("Game", special = SpecialParams(brightnessPercent = 50, orientation = 1)))
        assertEquals("0", setting("system.screen_brightness_mode")); assertEquals("127", setting("system.screen_brightness"))
        assertEquals("0", setting("system.accelerometer_rotation")); assertEquals("1", setting("system.user_rotation"))
        a.apply(AppProfile("Reader", special = SpecialParams(wifi = false)))
        assertEquals("leaving Game restored its groups", "1", setting("system.screen_brightness_mode"))
        assertEquals("143", setting("system.screen_brightness")); assertEquals("1", setting("system.accelerometer_rotation"))
        assertEquals("0", setting("global.wifi_on"))
        a.restore()
        assertEquals("1", setting("global.wifi_on"))
        assertFalse("untouched resolution override is never created or reset", File(settingsDir, "wm.size").exists())
        assertTrue(shell.log.none { Regex("wm size (reset|\\d)|put secure location_mode|put global low_power|wm density (reset|\\d)").containsMatchIn(it) })
    }

    @Test fun failedRestoreKeepsTheBaselineForRetry() = runTest {
        val shell = android(); val specs = kernelForProfiles()
        val a = applier(shell, specs)
        a.apply(AppProfile("A", kernel = mapOf("sched.sched_boost" to "1")))
        File(k.root, "proc/sys/kernel/sched_boost").setWritable(false, false) // the node becomes read-only (e.g. vendor lock)
        a.restore()
        assertEquals(setOf("sched.sched_boost"), a.pending.first)
        File(k.root, "proc/sys/kernel/sched_boost").setWritable(true, false)
        a.restore()
        assertEquals("0", k.read("/proc/sys/kernel/sched_boost"))
        assertTrue(a.pending.first.isEmpty())
    }

    // ---------------------------------------------------------------- P11 battery persistence

    @Test fun notificationOnlyTicksNeverWriteTheSession() = runTest {
        val f = File.createTempFile("battery", ".json").apply { delete() }
        val store = JsonStore(f, BatterySession.serializer(), BatterySession())
        var now = 1_000L
        val t = BatteryTracker(store) { now to now }
        repeat(100) { now += 5_000; t.onTick(batteryEnabled = false, level = 80f, screenOn = true, charging = false) }
        assertEquals(0, store.writes); assertFalse(f.exists())
        // Battery monitor on: accounting every tick, disk at most once a minute plus boundaries.
        repeat(11) { now += 5_000; t.onTick(true, 80.9f - it * 0.08f, screenOn = true, charging = false) }
        assertEquals(1, store.writes)
        t.onTick(true, 78f, screenOn = false, charging = false, boundary = true)
        assertEquals(2, store.writes)
        now += 61_000; t.onTick(true, 77f, screenOn = false, charging = false)
        assertEquals(3, store.writes)
        now += 1_000; t.onTick(true, 77f, screenOn = false, charging = false); t.flush()
        assertEquals(4, store.writes)
        t.flush(); assertEquals("nothing new, nothing written", 4, store.writes)
    }

    // ---------------------------------------------------------------- P12 boot guard

    @Test fun bootGuardDistinguishesCancellationFromBootLoops() {
        val on = BootGuardState(enabled = true, inProgress = false, strikes = 0)
        // Successful apply then stable.
        assertEquals(on, BootGuard.onStable(BootGuard.beforeWrites(BootGuard.onBoot(on).first)))
        // Cancelled before applying, three boots in a row: never a strike, never disabled.
        var s = on
        repeat(3) { val (b, go) = BootGuard.onBoot(s); assertTrue(go); s = BootGuard.onCancelled(b) }
        assertEquals(on, s)
        // Genuine interruption: writes started, device rebooted before the observation ended.
        val crashed = BootGuard.beforeWrites(BootGuard.onBoot(on).first)
        val (unprotected, allowed) = BootGuard.onBoot(crashed.copy(strikes = 1), protection = false)
        assertTrue(allowed)
        assertEquals(on, BootGuard.beforeWrites(unprotected, protection = false))
        val (after1, go1) = BootGuard.onBoot(crashed)
        assertTrue(go1); assertEquals(1, after1.strikes); assertFalse(after1.inProgress)
        // Cancelled on the next boot: the earlier strike stays, nothing new is added.
        val cancelled = BootGuard.onCancelled(after1)
        assertEquals(1, BootGuard.onBoot(cancelled).first.strikes)
        // Second consecutive interrupted apply disables the feature.
        val (after2, go2) = BootGuard.onBoot(BootGuard.beforeWrites(after1))
        assertFalse(go2); assertFalse(after2.enabled); assertEquals(2, after2.strikes)
    }

    // ---------------------------------------------------------------- P15 version matching

    @Test fun kernelVersionMatchingIsBoundaryAware() {
        val running = "5.10.198-android12-9-MyKernel-r4-gki #1 SMP PREEMPT"
        assertTrue(KernelUpdates.versionMatches(running, "r4"))
        assertTrue(KernelUpdates.versionMatches("4.19.157-perf-MyKernel_r4_final", "r4"))
        assertTrue(KernelUpdates.versionMatches("6.1.75-KSU-v2.1.0", "v2.1.0"))
        assertFalse(KernelUpdates.versionMatches("5.10.198-MyKernel-r42", "r4"))
        assertFalse(KernelUpdates.versionMatches("5.12.0-generic", "12"))
        assertFalse(KernelUpdates.versionMatches("6.1.120-x", "12"))
        assertFalse(KernelUpdates.versionMatches("6.1.75-beta4", "4"))
        assertFalse(KernelUpdates.versionMatches("6.1.75-v2.1.0", "v2.1"))
        assertFalse(KernelUpdates.versionMatches("6.1.75 (a+b)", ""))
        assertTrue(KernelUpdates.versionMatches("6.1.75-Kernel-(a+b)", "(a+b)"))
    }
}
