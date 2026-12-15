package io.github.kernelpilot

import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.kernel.Processes
import io.github.kernelpilot.kernel.Wakelocks
import io.github.kernelpilot.kernel.freqToKhz
import io.github.kernelpilot.monitor.FpsSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParseTest {
    @Test fun systemSuspendIncludesOnlyKernelWakeupSources() {
        val report = """
            |wlan driver|---|Kernel|Inactive|7|250ms|60ms|9|2|
            |system service|717|Native|Active|1|900ms|900ms|---|
            |invalid|---|Kernel|Active|1|888|100ms|---|
        """.trimIndent()
        assertEquals(listOf(Wakelocks.Source("wlan driver", 250, 7)), Wakelocks.parseSystemSuspend(report))
    }

    @Test fun focusedWindowComponentHandlesAndroidDumpsysFormats() {
        val component = io.github.kernelpilot.monitor.FpsSource.Companion::focusedComponent
        assertEquals("com.example/.MainActivity", component("mCurrentFocus=Window{ac231 u0 com.example/.MainActivity}"))
        assertEquals("com.example/com.example.Game\$Inner", component("mCurrentFocus=Window{b1 u10 com.example/com.example.Game\$Inner}"))
        assertEquals("com.example/.Game", component("mFocusedApp=ActivityRecord{abc u0 com.example/.Game t4}"))
        org.junit.Assert.assertNull(component("mCurrentFocus=null"))
        org.junit.Assert.assertNull(component("mCurrentFocus=Window{f5 u0 NotificationShade}"))
    }

    @Test fun fpsSupportsModernLayersAndPresentedGfxFrames() {
        val layers = FpsSource.focusedLayers("com.example/.Game", listOf(
            "RequestedLayerState{ActivityRecord{a u0 com.example/.Game t4}#1 parentId=0}",
            "RequestedLayerState{VRI-com.example/com.example.Game#2 parentId=1}",
            "RequestedLayerState{SurfaceView[com.example/com.example.Game](BLAST)#3 parentId=2}",
            "RequestedLayerState{VRI-KernelPilot PerfMon com.example#4 parentId=1}",
        ))
        assertEquals(listOf("SurfaceView[com.example/com.example.Game](BLAST)#3", "VRI-com.example/com.example.Game#2"), layers)
        val frames = listOf("Flags,IntendedVsync,DisplayPresentTime,",
            "0,9000000000,9500000000,", "0,9200000000,9500000000,", "0,9500000000,9800000000,",
            "0,9900000000,0,", "1,9950000000,9990000000,")
        assertEquals(10f / 3f, FpsSource.fpsFromGfxInfo(frames, 10_000_000_000L)!!, 0.001f)
    }

    @Test fun zramAlgorithmsReflectActiveChoicesAcrossDevices() {
        assertEquals("lz4", Parse.zramAlgorithms(listOf("lzo [lz4] zstd", "lz4")))
        assertEquals("lz4, zstd", Parse.zramAlgorithms(listOf("[lz4] zstd", "lz4 [zstd]")))
        assertNull(Parse.zramAlgorithms(listOf("[lz4]", null)))
        assertNull(Parse.zramAlgorithms(listOf("lz4 zstd")))
        assertNull(Parse.zramAlgorithms(emptyList()))
    }

    @Test fun zramCompressionUsesTotalPayloadBytesAndExcludesAllocatorOverhead() {
        val stats = Parse.zramStats(listOf("  8192 2048 4096 0 0", "24576 12288 16384 0 0"))!!
        assertEquals(20480L, stats.residentBytes)
        assertEquals(56.25f, stats.compressionSavingsPercent!!, 0.001f)
        assertEquals(65f, Parse.zramStats(listOf("1000000000 350000000 360000000"))!!.compressionSavingsPercent)
        assertEquals(75f, Parse.zramStats(listOf("1000000000 250000000 260000000"))!!.compressionSavingsPercent)
        assertEquals(0f, Parse.zramStats(listOf("4096 4096 4096"))!!.compressionSavingsPercent)
        assertEquals(100f, Parse.zramStats(listOf("4096 0 0"))!!.compressionSavingsPercent)
    }

    @Test fun zramCompressionNeedsCompleteNonemptyCounters() {
        assertNull(Parse.zramStats(listOf("0 0 0"))!!.compressionSavingsPercent)
        assertNull(Parse.zramStats(listOf("4096 1024 4096", null)))
        assertNull(Parse.zramStats(listOf("4096 1024")))
        assertNull(Parse.zramStats(listOf("4096 8192 8192"))!!.compressionSavingsPercent)
        val invalid = Parse.zramStats(listOf("4096 - 8192 0"))!!
        assertEquals(8192L, invalid.residentBytes)
        assertNull(invalid.compressionSavingsPercent)
    }

    @Test fun swapsSeparateBackingDevicesFromCompressedSwap() {
        val parsed = Parse.swapDevices("""
            Filename Type Size Used Priority
            /dev/block/zram0 partition 300000 200000 100
            /dev/block/zram1 partition 100000 90000 80
            /dev/block/vbswap0 partition 100000 33333 10
            /data/swapfile file 100000 10 -1
        """.trimIndent())
        assertEquals(listOf("ZRAM", "ZRAM", "VBSWAP", "SWAP"), parsed.map { it.kind.name })
        assertEquals(290000L, parsed.take(2).sumOf { it.usedKb })
    }

    @Test fun bracketChoiceSingleAndMultiQueue() {
        assertEquals("mq-deadline" to listOf("mq-deadline", "kyber", "none"), Parse.bracketChoice("[mq-deadline] kyber none"))
        assertEquals("cfq" to listOf("noop", "deadline", "cfq"), Parse.bracketChoice("noop deadline [cfq]\n"))
        assertEquals("lz4" to listOf("lzo", "lzo-rle", "lz4", "zstd"), Parse.bracketChoice("lzo lzo-rle [lz4] zstd"))
        assertEquals(null to emptyList<String>(), Parse.bracketChoice(null))
        assertEquals(null to listOf("a", "b"), Parse.bracketChoice("a b"))
        assertEquals("none" to listOf("none"), Parse.bracketChoice("none\n"))
    }

    @Test fun cpuListRoundTrip() {
        assertEquals(listOf(0, 1, 2, 3, 5, 7, 8), Parse.cpuList("0-3,5,7-8"))
        assertEquals(listOf(0, 1, 2, 4, 5, 6), Parse.cpuList("0 1 2, 4 - 6\n"))
        assertEquals(listOf(4), Parse.cpuList("4\n"))
        assertEquals(emptyList<Int>(), Parse.cpuList(""))
        assertEquals(emptyList<Int>(), Parse.cpuList("3-1"))
        assertEquals("0-3,5,7-8", Parse.toCpuList(listOf(8, 7, 5, 3, 2, 1, 0)))
        assertEquals("", Parse.toCpuList(emptyList()))
    }

    @Test fun timeInStateUnitsAreTicks() {
        val t = Parse.timeInState("300000 100\n403200 250\nbad line\n")
        assertEquals(listOf(300000L to 100L, 403200L to 250L), t)
    }

    @Test fun procStatLoadAndCounterReset() {
        val a = Parse.procStat("cpu  100 0 100 800 0 0 0 0 0 0\ncpu0 50 0 50 400 0 0 0 0 0 0")
        val b = Parse.procStat("cpu  200 0 200 1000 0 0 0 0 0 0\ncpu0 100 0 100 600 0 0 0 0 0 0")
        assertEquals(50f, Parse.load(a["cpu"], b["cpu"])!!, 0.01f)
        // A core that was hotplugged comes back with smaller counters: no bogus value.
        assertNull(Parse.load(b["cpu0"], a["cpu0"]))
        assertNull(Parse.load(null, b["cpu"]))
    }

    @Test fun thermalUnitsAreNormalised() {
        assertEquals(45.5f, Parse.temperatureC("45500")!!, 0.01f)
        assertEquals(45.5f, Parse.temperatureC("455")!!, 0.01f)
        assertEquals(45f, Parse.temperatureC("45")!!, 0.01f)
        assertEquals(-5f, Parse.temperatureC("-5000")!!, 0.01f)
        assertNull(Parse.temperatureC("999999")) // implausible
        assertNull(Parse.temperatureC("N/A"))
    }

    @Test fun kmsgRecords() {
        val r = Parse.kmsg("6,17197,14187277633,-;servicemanager: Caller(pid=2272)")!!
        assertEquals(17197L, r.seq); assertEquals(14187277633L, r.timeUs); assertEquals(6, r.priority)
        assertEquals("servicemanager: Caller(pid=2272)", r.message)
        assertNull(Parse.kmsg(" SUBSYSTEM=acpi"))
    }

    @Test fun gpuBusyFormats() {
        assertEquals(37f, Parse.kgslBusyPercent("37 %")!!, 0.01f)
        assertEquals(25f, Parse.gpubusy("250 1000")!!, 0.01f)
        assertNull(Parse.gpubusy("0 0"))
        assertEquals(12f, Parse.firstNumber("12 88 0")!!, 0.01f)
        assertEquals(600000L, Parse.lastNumber("3 600000"))
    }

    @Test fun frequencyUnitsByMagnitude() {
        assertEquals(680_000L, freqToKhz(680_000_000L)) // Hz (devfreq, kgsl)
        assertEquals(680_000L, freqToKhz(680_000L))     // kHz (cpufreq, Pixel mali)
        assertEquals(680_000L, freqToKhz(680L))         // MHz (Exynos gpu_clock)
        assertEquals(4_224_000L, freqToKhz(4_224_000L)) // DDR kHz
    }

    @Test fun meminfoAndProps() {
        val m = Parse.meminfo("MemTotal:        7412236 kB\nMemAvailable:    930000 kB\nSwapTotal: 3706112 kB")
        assertEquals(7412236L, m["MemTotal"]); assertEquals(930000L, m["MemAvailable"])
        assertEquals(listOf("ro.a" to "1", "x.y" to ""), Parse.getprop("[ro.a]: [1]\n[x.y]: []\n"))
    }

    @Test fun sizesAndDurations() {
        assertEquals(2L * 1024 * 1024 * 1024, Parse.sizeBytes("2G"))
        assertEquals(512L * 1024 * 1024, Parse.sizeBytes("512m"))
        assertNull(Parse.sizeBytes("lots"))
        assertEquals("1 day 6h 35m 31s", Format.duration(((24 + 6) * 3600 + 35 * 60 + 31) * 1000L))
        assertEquals("0s", Format.duration(0))
        assertEquals("—", Format.duration(null))
    }

    @Test fun compactDurationsKeepSecondsThroughRollovers() {
        assertEquals("3d 7h 58m 39s", Format.duration(287_919_000, compact = true))
        assertEquals("1d 17h 35m 44s", Format.duration(149_744_000, compact = true))
        assertEquals("1d 0h 00m 00s", Format.duration(86_400_000, compact = true))
        assertEquals("7h 58m 09s", Format.duration(28_689_000, compact = true))
        assertEquals("0s", Format.duration(0, compact = true))
        assertEquals("—", Format.duration(null, compact = true))
    }

    @Test fun diskStatsOnlyAggregateWholeDrives() {
        val raw = """
            8 0 sda 100 0 2000 50 300 0 4000 60 0 900 110
            8 1 sda1 100 0 2000 50 300 0 4000 60 0 900 110
            259 0 nvme0n1 11 0 13 0 17 0 19 0 0 23
            7 0 loop0 11 0 13 0 17 0 19 0 0 23
        """.trimIndent()
        assertEquals(mapOf("sda" to Parse.BlockStat(2000, 4000, 900),
            "nvme0n1" to Parse.BlockStat(13, 19, 23)), Parse.diskStats(raw))
    }

    @Test fun swapSpaceUsesTheNamedDeviceOnly() {
        val raw = """
            Filename Type Size Used Priority
            /dev/block/zram0 partition 4096 1024 100
            /extra-swap file 8192 6144 10
        """.trimIndent()
        assertEquals(4096L to 3072L, Parse.swapSpace(raw, "zram0"))
        assertNull(Parse.swapSpace(raw, "zram1"))
    }

    @Test fun blockStatFields() {
        val s = Parse.blockStat("  100 0 2000 50 300 0 4000 60 0 900 110 0 0 0 0")!!
        assertEquals(2000L, s.sectorsRead); assertEquals(4000L, s.sectorsWritten); assertEquals(900L, s.ioTicksMs)
        assertNull(Parse.blockStat("1 2 3"))
    }

    @Test fun processStatWithSpacesInName() {
        val line = "1234 (Binder: 12_3) S 1 0 0 0 0 0 0 0 0 0 150 50 0 0 20 0 10 0 100 1000000 2048 0"
        val s = Processes.parseStat(line)!!
        assertEquals(1234, s.pid); assertEquals("Binder: 12_3", s.name); assertEquals(200L, s.ticks); assertEquals(2048L, s.rssPages)
        val rows = Processes.rows(1000, 2000, mapOf(1234 to s.copy(ticks = 100L)), listOf(s), 4096)
        assertEquals(10f, rows.single().cpu, 0.01f)
        assertEquals(1, rows.single().parentPid)
        assertEquals(10, rows.single().threads)
        assertEquals("S", rows.single().state)
        val reused = Processes.rows(1000, 2000, mapOf(1234 to s.copy(ticks = 100L, startTicks = s.startTicks - 1)),
            listOf(s), 4096)
        assertEquals(0f, reused.single().cpu, 0.01f)
    }

    @Test fun wakelocksDebugfs() {
        val raw = "name\t\tactive_count\tevent_count\twakeup_count\texpire_count\tactive_since\ttotal_time\tmax_time\n" +
            "wlan\t10\t10\t0\t0\t0\t112000\t5000\n"
        assertEquals(listOf(Wakelocks.Source("wlan", 112000, 10)), Wakelocks.parseDebugfs(raw))
    }

    @Test fun fpsUsesActualPresentsOverElapsedTime() {
        val now = 10_000_000_000L
        val lines = listOf("16666666") + (0 until 60).map { "0 ${now - it * 16_666_666L} 0" } + listOf("0 ${Long.MAX_VALUE} 0", "0 ${now - 5_000_000_000L} 0")
        assertEquals(60f, FpsSource.fpsFromLatency(lines, now)!!, 0.5f)
        assertEquals(0f, FpsSource.fpsFromLatency(lines, now + 3_000_000_000L)!!, 0.01f) // idle screen
        assertNull(FpsSource.fpsFromLatency(listOf("16666666"), now))
        assertNull(FpsSource.fpsFromLatency(listOf("16666666", "0 0 0", "1 ${Long.MAX_VALUE} 1"), now))
    }

    @Test fun fpsUsesPresentCadenceWhenTheLayerHistoryIsShort() {
        val now = 10_000_000_000L
        fun history(count: Int, interval: Long, age: Long = 16_666_666L): List<String> {
            val rows = (0 until count).map { "0 ${now - age - it * interval} 0" }.reversed()
            return listOf("8333333") + rows + listOf(rows.last(), "0 ${Long.MAX_VALUE} 0", "0 ${now + 1} 0")
        }
        // A 120 Hz display can have either a 120 FPS or a 60 FPS foreground layer.
        assertEquals(120f, FpsSource.fpsFromLatency(history(63, 8_333_333), now)!!, 0.1f)
        assertEquals(120f, FpsSource.fpsFromLatency(history(31, 8_333_333), now)!!, 0.1f)
        assertEquals(90f, FpsSource.fpsFromLatency(history(45, 11_111_111), now)!!, 0.1f)
        assertEquals(60f, FpsSource.fpsFromLatency(history(31, 16_666_666), now)!!, 0.1f)
        assertEquals(120f, FpsSource.fpsFromLatency(history(2, 8_333_333), now)!!, 0.1f)
        assertEquals(120f, FpsSource.fpsFromLatency(history(31, 8_333_333, age = 200_000_000), now)!!, 0.1f)
        assertEquals(0f, FpsSource.fpsFromLatency(history(63, 8_333_333, age = 1_000_000_000), now)!!, 0f)
    }

    @Test fun batchStreamParsing() {
        val raw = "\u001E/a\u001FW\u001F1\n\u001E/b\u001FR\u001F\u0015\u001E/c\u001FR\u001F[x] y\n"
        assertEquals(mapOf("/a" to (true to "1"), "/b" to (false to null), "/c" to (false to "[x] y")), KernelIo.parseRecords(raw))
    }
}

class ClusterNamingTest {
    @org.junit.Test fun tiers() {
        val n = io.github.kernelpilot.kernel.Cpu::tierNames
        assertEquals(listOf("Little", "Big", "Prime"), n(listOf(2016000L, 2803200L, 3187200L)))
        assertEquals(listOf("Cluster 1", "Cluster 2", "Cluster 3", "Cluster 4"), n(listOf(0L, 0L, 0L, 0L))) // emulator: identical policies
        assertEquals(listOf("CPU"), n(listOf(1800000L)))
        // SD 8 Gen 2-style 4 policies where two mid policies share a max frequency.
        assertEquals(listOf("Little", "Big 1", "Big 2", "Prime"), n(listOf(2016000L, 2803200L, 2803200L, 3187200L)))
    }
}
