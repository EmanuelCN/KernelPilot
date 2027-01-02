package io.github.kernelpilot

import androidx.datastore.preferences.core.preferencesOf
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellLane
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.data.RecordingOverlayAppearance
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.kernel.Bus
import io.github.kernelpilot.kernel.Thermal
import io.github.kernelpilot.kernel.Ufs
import io.github.kernelpilot.monitor.FpsSource
import io.github.kernelpilot.monitor.PerfMonService
import io.github.kernelpilot.monitor.Series
import io.github.kernelpilot.monitor.ThermalReading
import io.github.kernelpilot.monitor.ThermalSample
import io.github.kernelpilot.monitor.UfsSample
import io.github.kernelpilot.monitor.cpuTemperature
import io.github.kernelpilot.ui.components.ChartMath
import io.github.kernelpilot.ui.components.ChartUnit
import io.github.kernelpilot.ui.screens.HardwareCategory
import io.github.kernelpilot.ui.screens.busDomainLabel
import io.github.kernelpilot.ui.screens.hardwarePlots
import io.github.kernelpilot.monitor.recording.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.coroutineContext

class RecordingTest {
    @Test fun recordingAppearanceLoadsIndependentlyAndFitsSupportedBounds() {
        val default = RecordingOverlayAppearance.from(null)
        assertEquals(156, default.widthDp)
        assertEquals(48, default.heightDp)
        assertEquals(1f, default.opacity, 0f)
        assertFalse(default.fpsOnly)
        val saved = RecordingOverlayAppearance.from(preferencesOf(
            Settings.recordingWidthDp.key to 500,
            Settings.recordingHeightDp.key to 10,
            Settings.recordingOpacity.key to 0.58f,
            Settings.recordingFpsOnly.key to true,
            Settings.perfmonWidthDp.key to 144,
        ))
        assertEquals(280, saved.widthDp)
        assertEquals(28, saved.heightDp)
        assertEquals(0.58f, saved.opacity, 0f)
        assertTrue(saved.fpsOnly)
        val smallest = RecordingOverlayAppearance.from(preferencesOf(
            Settings.recordingWidthDp.key to 1,
            Settings.recordingHeightDp.key to 1,
            Settings.recordingOpacity.key to 0f,
        ))
        assertEquals(88, smallest.widthDp)
        assertEquals(28, smallest.heightDp)
        assertEquals(0f, smallest.opacity, 0f)
        assertEquals(default, RecordingOverlayAppearance.from(preferencesOf(Settings.recordingOpacity.key to Float.NaN)))
    }

    @Test fun notificationShadeKeepsTargetAndSeparatesItsCoverage() {
        val active = "mFocusedApp=ActivityRecord{a u0 example.game/.MainActivity t7}"
        val focus = foregroundApp(listOf(
            "Display: mDisplayId=1 (organized)", "mCurrentFocus=Window{a u0 unrelated.display/.MainActivity}",
            "Display: mDisplayId=0 (organized)", "mCurrentFocus=Window{b u0 NotificationShade}", active,
        ))
        assertEquals("example.game", focus.packageName)
        assertTrue(focus.systemPanel)
        assertEquals("example.game", foregroundApp(listOf(active, "mCurrentFocus=null")).packageName)
        assertEquals("other.game", foregroundApp(listOf("mCurrentFocus=Window{b u0 other.game/.MainActivity}")).packageName)
        assertFalse(foregroundApp(listOf(active, "mCurrentFocus=Window{b u0 example.game/.MainActivity}")).systemPanel)
        assertEquals(ForegroundApp(null, systemPanel = true), foregroundApp(listOf("mCurrentFocus=Window{b u0 QuickSettings}")))

        val frames = FrameAccumulator(1000)
        frames.append(1000, 1100, listOf(1020, 1040, 1060, 1080))
        val after = frames.append(1600, 1700, listOf(1130, 1540, 1620, 1640))!!
        assertEquals(FrameSegment(600, 700), after.coverage)
        assertEquals(listOf(RecordedFrame(620, null), RecordedFrame(640, 20)), after.frames)
    }

    @Test fun fpsChartUsesMobileMarksAndKeepsTheActualPeakAcrossZoom() {
        val at121 = ChartMath.fpsAxis(121.0)
        assertEquals(121.0, at121.max, 0.0)
        assertEquals(listOf(0.0, 60.0, 90.0, 120.0), at121.ticks)
        assertEquals(listOf(0.0, 60.0, 90.0, 120.0, 144.0, 165.0, 185.0, 200.0), ChartMath.fpsAxis(200.0).ticks)
        assertEquals(listOf(0.0, 15.0, 30.0, 45.0, 55.0), ChartMath.fpsAxis(55.0).ticks)
        assertEquals(1.0, ChartMath.fpsAxis(0.0).max, 0.0)
    }

    @Test fun frameTimeChartLabelsCadenceBudgetsAndKeepsLongIntervals() {
        val axis = ChartMath.frameBudgetAxis(18.0)
        val at120 = 1000.0 / 120
        val at60 = 1000.0 / 60
        assertTrue(axis.max >= 18.0)
        assertEquals("8.3 ms", ChartMath.label(axis, at120))
        assertEquals("16.7 ms", ChartMath.label(axis, at60))
        assertTrue(axis.ticks.containsAll(listOf(at120, at60)))
        val labels = ChartMath.frameBudgetLabels(axis, 1.5).sorted()
        assertTrue(labels.containsAll(listOf(at120, at60)))
        assertTrue(labels.zipWithNext().all { (lo, hi) -> hi - lo >= 1.5 })
        assertTrue(ChartMath.frameBudgetAxis(9.0).ticks.contains(at120))
    }

    @Test fun clockAxisOnlyLabelsDriverStepsAndKeepsMeasurementsOutsideTheTable() {
        val steps = listOf(124_000L, 220_000L, 315_000L, 401_000L, 500_000L, 550_000L, 680_000L)
        val axis = ChartMath.clockStepAxis(steps, 100_000.0, 700_000.0)!!
        assertEquals(100_000.0, axis.min, 0.0)
        assertEquals(700_000.0, axis.max, 0.0)
        assertTrue(axis.ticks.all { it.toLong() in steps })
        assertEquals(steps.first().toDouble(), axis.ticks.first(), 0.0)
        assertEquals(steps.last().toDouble(), axis.ticks.last(), 0.0)
        assertNull(ChartMath.clockStepAxis(emptyList(), 100_000.0, 700_000.0))
    }

    @Test fun recordingClockTablesKeepFrequencyUnitsSeparateFromBandwidthVotes() {
        val ddr = Bus.Nodes("DDR", "/mock/cur_freq", null, null, null, false, listOf(200_000_000L, 600_000_000L),
            clocks = listOf(Bus.Clock(Bus.ClockDomain.LLCC, "/mock/llcc", supportedKhz = listOf(200_000L, 600_000L))))
        val ufs = Ufs.Host("112b0000.ufshci", "/sys/class/devfreq/112b0000.ufshci", "/sys/devices/platform/112b0000.ufshci",
            "/sys/class/devfreq/112b0000.ufshci/cur_freq", "/sys/class/devfreq/112b0000.ufshci/max_freq",
            supportedKhz = listOf(273_000L, 499_200L))
        assertEquals(mapOf(
            "freq.memory" to listOf(200_000L, 600_000L),
            "freq.bus.LLCC" to listOf(200_000L, 600_000L),
            "freq.ufs" to listOf(273_000L, 499_200L),
        ), recordingClockSteps(null, bus = ddr, ufsHosts = listOf(ufs)))
        assertFalse("freq.memory" in recordingClockSteps(null, bus = ddr.copy(isBandwidth = true)))
        assertEquals(mapOf("freq.ufs" to 499_200.0),
            listOf(UfsSample("112b0000.ufshci", 499_200L, 499_200L, Series.EMPTY)).recordingMetrics())
        assertEquals(mapOf("freq.ufs.ufs0" to 300_000.0, "freq.ufs.ufs1" to 400_000.0),
            listOf(
                UfsSample("ufs0", 300_000L, null, Series.EMPTY),
                UfsSample("ufs1", 400_000L, null, Series.EMPTY),
            ).recordingMetrics())
    }

    @Test fun memoryRecordingPlotsShowOnlyAvailableMetricsInTheirNativeUnits() {
        val keys = setOf("rate.memory", "freq.bus.CCI", "freq.bus.INT", "freq.bus.L3_1", "freq.ufs", "bandwidth.memory", "bandwidth.bus.LLCC")
        val plots = hardwarePlots(keys, emptyMap()).getValue(HardwareCategory.MEMORY)
        val units = plots.flatMap { plot -> plot.metrics.map { (key, _) -> key to plot.unit } }.toMap()
        assertEquals(mapOf(
            "rate.memory" to ChartUnit.MTS,
            "freq.bus.CCI" to ChartUnit.KHZ,
            "freq.bus.INT" to ChartUnit.KHZ,
            "freq.bus.L3_1" to ChartUnit.KHZ,
            "freq.ufs" to ChartUnit.KHZ,
            "bandwidth.memory" to ChartUnit.MBPS,
            "bandwidth.bus.LLCC" to ChartUnit.MBPS,
        ), units)
        assertEquals("Internal bus", busDomainLabel("INT"))
        assertEquals("Secondary L3", busDomainLabel("L3_1"))
        assertEquals("CCI", busDomainLabel("CCI"))
        assertTrue(keys.all(::hasRecordingAverage))
        assertFalse(hasRecordingAverage("memory.ram"))
    }

    @Test fun temperatureAxisAlwaysLabelsTheMeasuredSessionPeak() {
        val visible = ChartMath.temperatureAxis(28.5, 39.4, 43.4)
        assertEquals(43.4, visible.max, 0.0)
        assertEquals(visible.max, visible.ticks.last(), 0.0)
        assertEquals("43.4 °C", ChartMath.label(visible, visible.max))
        assertTrue(visible.min < 28.5)
        assertEquals(45.1, ChartMath.temperatureAxis(28.5, 45.1, 43.4).ticks.last(), 0.0)
        val level = ChartMath.temperatureAxis(32.0, 32.0, 32.0)
        assertTrue(level.min < level.max)
        assertEquals(level.max, level.ticks.last(), 0.0)
    }

    @Test fun frameTimeZoomKeepsTheTypicalRangeReadableWithAnOutlier() {
        val ceiling = ChartMath.frameTimeZoomCeiling(8.3, 12.0, 200.0)!!
        assertEquals(40.0, ceiling, 0.0)
        val zoomed = ChartMath.frameBudgetAxis(200.0, ceilingMs = ceiling)
        assertEquals(40.0, zoomed.max, 0.0)
        assertTrue(1000.0 / 120 in zoomed.ticks)
        assertTrue(1000.0 / 60 in zoomed.ticks)
        assertEquals(200.0, ChartMath.frameBudgetAxis(200.0).max, 0.0)
        assertNull(ChartMath.frameTimeZoomCeiling(8.3, 12.0, 32.0))
    }

    @Test fun recordingControlScalesWithBothWindowDimensions() {
        val default = PerfMonService.recordingControlRadius(156, 48, 1f)
        assertTrue(PerfMonService.recordingControlRadius(210, 48, 1f) > default)
        assertTrue(PerfMonService.recordingControlRadius(156, 72, 1f) > default)
        assertTrue(PerfMonService.recordingControlRadius(112, 40, 1f) < default)
    }

    @Test fun recordedCpuTempIgnoresGenericZoneWhenJunctionZonesExist() {
        val readings = listOf(
            ThermalReading(Thermal.Zone(0, "cpu-thermal", "/thermal/0"), 78f),
            ThermalReading(Thermal.Zone(1, "cpu0-top-thermal", "/thermal/1"), 53f),
            ThermalReading(Thermal.Zone(2, "cpu1-bottom-thermal", "/thermal/2"), 58f),
        )
        assertEquals(58f, ThermalSample(readings).cpuTemperature()!!, 0f)
        assertEquals(78f, ThermalSample(readings.take(1)).cpuTemperature()!!, 0f)
    }

    @Test fun presentationWindowsAreAttributedSortedAndDeduplicated() {
        val target = "example.game"
        assertFalse(appBufferLayer(target, "VRI-KernelPilot PerfMon"))
        assertFalse(appBufferLayer(target, "VRI-example.game.overlay/.MainActivity#8"))
        assertFalse(appBufferLayer(target, "VRI-Splash Screen example.game#11"))
        assertTrue(appBufferLayer(target, "SurfaceView[example.game/.MainActivity](BLAST)#123"))
        val lines = listOf(
            "KP_LAYER_0", "8333333", "101 115 109", "110 115 110", "0 0 0", "120 ${Long.MAX_VALUE} 122",
            "142 150 145", "130 135 132", "KP_LAYER_1", "8333333", "101 115 108",
        )
        val histories = latencyHistories(lines, listOf("game", "hud"), 140)
        assertEquals(listOf(115L, 135L), histories.getValue("game").presents)
        assertEquals(listOf(115L), histories.getValue("hud").presents)
    }

    @Test fun hwuiFallbackNeedsActualPresentsAndPreservesFirstDraw() {
        val rows = listOf(
            "Flags,FrameCompleted,DisplayPresentTime", "1,71,80", "0,75,81", "0,82,0",
            "8,82,90", "0,82,${Long.MAX_VALUE}", "0,82,101",
        )
        assertEquals(listOf(81L), FpsSource.gfxPresents(rows, 100))
        assertEquals(listOf(80L, 81L), FpsSource.gfxPresents(rows, 100, includeDrawFlags = true))
        assertTrue(FpsSource.gfxPresents(listOf("Flags,FrameCompleted", "0,80"), 100, includeDrawFlags = true).isEmpty())
    }

    @Test fun captureStartsAtSessionCutoffAndDoesNotBridgeLostHistory() {
        val capture = FrameAccumulator(1000)
        val first = capture.append(900, 1030, listOf(999, 1000, 1010, 1010, 1025, 1030))!!
        assertEquals(FrameSegment(0, 30), first.coverage)
        assertEquals(listOf(RecordedFrame(0, null), RecordedFrame(10, 10), RecordedFrame(25, 15)), first.frames)
        val idle = capture.append(1020, 1080, listOf(1010, 1025))!!
        assertTrue(idle.frames.isEmpty())
        val recovered = capture.append(1070, 1120, listOf(1025, 1090))!!
        assertEquals(listOf(RecordedFrame(90, 65)), recovered.frames)
        val gap = capture.append(1150, 1170, listOf(1140, 1155, 1165))!!
        assertEquals(FrameSegment(150, 170), gap.coverage)
        assertEquals(listOf(RecordedFrame(155, null), RecordedFrame(165, 10)), gap.frames)
        val changed = capture.append(1170, 1190, listOf(1175), sourceChanged = true)!!
        assertNull(changed.frames.single().intervalNs)
        assertNull(capture.append(1170, 1180, emptyList()))
    }

    @Test fun overwrittenRingAndSurfaceRecreationKeepGaps() {
        val old = (101L..227L).toList()
        assertEquals(101L, coverageStart(100, 80, mapOf("game" to old), setOf("game")))
        assertEquals(103L, coverageStart(103, 80, mapOf("game" to old), setOf("game")))
        assertEquals(110L, coverageStart(100, 80, mapOf("game" to listOf(110, 120)), setOf("game")))
        assertEquals(100L, coverageStart(100, 80, mapOf("game" to emptyList()), setOf("game")))
        assertEquals(110L, coverageStart(100, 80, mapOf("new" to listOf(110, 120)), setOf("game")))
    }

    @Test fun nearestRankUsesActualIntervalsAndRequiresEnoughTailObservations() {
        assertEquals(null, percentileIndex(99, .99, 100))
        assertEquals(98L, percentileIndex(100, .99, 100))
        assertEquals(null, percentileIndex(999, .999, 1000))
        assertEquals(998L, percentileIndex(1000, .999, 1000))
        assertEquals(null, lowSampleCount(99, .01, 100))
        assertEquals(1L, lowSampleCount(100, .01, 100))
        assertEquals(282L, lowSampleCount(28164, .01, 100))
        assertEquals(null, lowSampleCount(999, .001, 1000))
        assertEquals(1L, lowSampleCount(1000, .001, 1000))
        assertEquals(29L, lowSampleCount(28164, .001, 1000))
        assertEquals(60.0, FrameStats(count = 90, measuredNs = 1_500_000_000L).averageFps!!, 0.0001)
        val stats = FrameStats(p50Ms = 10.0, p95Ms = 30.0, p99Ms = 40.0, p999Ms = 80.0)
        assertEquals(25.0, stats.low1!!, 0.0001)
        assertEquals(12.5, stats.low01!!, 0.0001)
        assertEquals(20.0, stats.spreadMs!!, 0.0001)
        assertNull(FrameStats().averageFps)

        // When <1% of frames stutter on a 120Hz lock, P99 stays at 8.33ms (120 FPS) while
        // average FPS drops below 120; low1/low01 use the slowest-interval average and never exceed averageFps.
        val stuttered = FrameStats(
            count = 28269,
            measuredNs = 238_500_000_000L,
            p99Ms = 8.33,
            p999Ms = 25.0,
            low1Fps = 51.9,
            low01Fps = 10.1,
        )
        assertEquals(51.9, stuttered.low1!!, 0.0001)
        assertEquals(10.1, stuttered.low01!!, 0.0001)
        assertTrue(stuttered.low01!! <= stuttered.low1!! && stuttered.low1!! <= stuttered.averageFps!!)

        // Legacy summaries without low1Fps and zero-stutter boundary runs still uphold low01 <= low1 <= averageFps.
        val legacy = FrameStats(count = 28269, measuredNs = 238_500_000_000L, p99Ms = 8.33, p999Ms = 8.33)
        assertEquals(legacy.averageFps!!, legacy.low1!!, 0.0001)
        assertEquals(legacy.low1!!, legacy.low01!!, 0.0001)
        val boundaryLock = FrameStats(count = 240, measuredNs = 2_008_000_000L, low1Fps = 120.0, low01Fps = 120.0)
        assertEquals(boundaryLock.averageFps!!, boundaryLock.low1!!, 0.0001)
        assertEquals(boundaryLock.low1!!, boundaryLock.low01!!, 0.0001)
    }

    @Test fun frameTimelineIsolatesDroppedFramesAlignsBoundariesAndKeepsSurfaceViewSticky() {
        val target = "com.example.game"
        val history = AppFrameTimelineHistory(target)
        val startNs = 1_000_000_000L

        // Initial dump establishes baseline without leaking pre-session frames.
        // Includes a dropped/pending Display Frame right before a StatusBar-only frame to verify zero state leak.
        val firstDump = listOf(
            "Number of display frames : 4",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  1.00\t|\t  2.00\t|\t  10.00",
            "    Layer - TX - StatusBar#79",
            "    Token: 100",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  9.00\t|\t 10.00\t|\t  18.33",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 101",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "    Layer - TX - $target/$target.MainActivity#120",
            "    Token: 102",
            "    Is Buffer?: 0",
            "    Present State : Presented",
            "Display Frame 2",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 17.00\t|\t 18.00\t|\t  -1.00",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 999",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 3",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 17.00\t|\t 18.00\t|\t  26.67",
            "    Layer - TX - StatusBar#79",
            "    Token: 103",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val baseline = history.read(
            firstDump,
            beforeDumpNs = 1_100_000_000L,
            afterDumpNs = 1_120_000_000L,
            startNs = startNs,
            previousRead = startNs,
            limitNs = 1_050_000_000L,
        )!!
        assertEquals(AppFrameSource.FRAMETIMELINE, baseline.source)
        assertEquals(8_333_333L, history.periodNs)
        assertEquals(1_100_000_000L, baseline.fromNs)
        assertTrue(baseline.presents.isEmpty())

        // Second dump shifts relative origin by -8.33ms, adds two real SurfaceView frames after baseline
        // (one right at limitNs - 5us to test +10us dedup on next poll, and one at limitNs + 5us to test -10us recovery).
        val secondDump = listOf(
            "Number of display frames : 4",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  0.00\t|\t  1.00\t|\t   1.67",
            "    Layer - TX - StatusBar#79",
            "    Token: 100",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  0.67\t|\t  1.67\t|\t  10.00",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 101",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 2",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 20.00\t|\t 22.00\t|\t  28.34",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123 [*]",
            "    Token: 201",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 3",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 30.00\t|\t 32.00\t|\t  38.34",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 202",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        // offsetNs was 1_100_000_000 - 26_670_000 = 1_073_330_000; shift = +8_330_000 -> offsetNs = 1_081_660_000.
        // Frame 2 -> 1_110_000_000, Frame 3 -> 1_120_000_000.
        val limit2 = 1_110_005_000L
        val second = history.read(
            secondDump,
            beforeDumpNs = 1_160_000_000L,
            afterDumpNs = 1_180_000_000L,
            startNs = startNs,
            previousRead = startNs,
            limitNs = limit2,
        )!!
        assertEquals(1_100_000_000L, second.fromNs)
        assertEquals(listOf(1_110_000_000L, 1_120_000_000L), second.presents)
        assertFalse(second.discontinuity)

        // Third dump shifts token 201 up by +10us (crossing limit2!) — must be deduplicated, while token 202 stays emitted.
        val thirdDump = listOf(
            "Number of display frames : 3",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  0.00\t|\t  1.00\t|\t   1.67",
            "    Layer - TX - StatusBar#79",
            "    Token: 100",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 20.00\t|\t 22.00\t|\t  28.35",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 201",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 2",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 30.00\t|\t 32.00\t|\t  38.34",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 202",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val third = history.read(
            thirdDump,
            beforeDumpNs = 1_190_000_000L,
            afterDumpNs = 1_205_000_000L,
            startNs = startNs,
            previousRead = limit2,
            limitNs = 1_140_000_000L,
        )!!
        assertEquals(limit2, third.fromNs)
        // Token 201 (1_110_010_000 > limit2) is deduplicated despite +10us rounding; token 202 is emitted once.
        assertEquals(listOf(1_120_000_000L), third.presents)

        // While SurfaceView stalls (falls out of the 64-frame ring) and only UI updates, sticky native
        // refuses to substitute UI frames so the freeze is not masked.
        val stalledDump = listOf(
            "Number of display frames : 2",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 30.00\t|\t 32.00\t|\t  38.34",
            "    Layer - TX - SurfaceView[$target/.MainActivity](BLAST)#123",
            "    Token: 202",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 80.00\t|\t 82.00\t|\t  88.34",
            "    Layer - TX - $target/$target.MainActivity#120",
            "    Token: 300",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val stalled = history.read(
            stalledDump,
            beforeDumpNs = 1_250_000_000L,
            afterDumpNs = 1_260_000_000L,
            startNs = startNs,
            previousRead = 1_140_000_000L,
            limitNs = 1_200_000_000L,
        )!!
        assertTrue(stalled.presents.isEmpty())

        // After Activity focus changes to a UI-only screen, UI presents are accepted with discontinuity=true
        // so FrameAccumulator does not compute a bogus interval from the old SurfaceView frame.
        history.onFocusChanged()
        val uiMenuDump = listOf(
            "Number of display frames : 2",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 80.00\t|\t 82.00\t|\t  88.34",
            "    Layer - TX - $target/$target.MainActivity#120",
            "    Token: 300",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 95.00\t|\t 97.00\t|\t 108.34",
            "    Layer - TX - $target/$target.MenuActivity#140",
            "    Token: 301",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val menu = history.read(
            uiMenuDump,
            beforeDumpNs = 1_310_000_000L,
            afterDumpNs = 1_320_000_000L,
            startNs = startNs,
            previousRead = 1_200_000_000L,
            limitNs = 1_260_000_000L,
        )!!
        assertEquals(listOf(1_170_000_000L, 1_190_000_000L), menu.presents)
        // Token 301 is at 1_190_000_000 (< 1_200_000_000), test next menu frame in [1_200, 1_260):
        val uiMenuDump2 = listOf(
            "Number of display frames : 2",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 95.00\t|\t 97.00\t|\t 108.34",
            "    Layer - TX - $target/$target.MenuActivity#140",
            "    Token: 301",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 130.00\t|\t 132.00\t|\t 138.34",
            "    Layer - TX - $target/$target.MenuActivity#140",
            "    Token: 302",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val menu2 = history.read(
            uiMenuDump2,
            beforeDumpNs = 1_320_000_000L,
            afterDumpNs = 1_330_000_000L,
            startNs = startNs,
            previousRead = 1_200_000_000L,
            limitNs = 1_260_000_000L,
        )!!
        assertEquals(listOf(1_220_000_000L), menu2.presents.filter { it in menu2.fromNs until 1_260_000_000L })
        assertTrue(menu2.discontinuity)

        // Disjoint ring overflow re-anchors onto beforeDumpNs and sets discontinuity=true.
        val disjointDump = listOf(
            "Number of display frames : 2",
            "Display Frame 0",
            "Vsync Period:   8.333333",
            "Actual  \t|\t  1.00\t|\t  2.00\t|\t  10.00",
            "    Layer - TX - $target/$target.MenuActivity#140",
            "    Token: 900",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   8.333333",
            "Actual  \t|\t 100.00\t|\t 102.00\t|\t 110.00",
            "    Layer - TX - $target/$target.MenuActivity#140",
            "    Token: 901",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val disjoint = history.read(
            disjointDump,
            beforeDumpNs = 2_600_000_000L,
            afterDumpNs = 2_620_000_000L,
            startNs = startNs,
            previousRead = 1_260_000_000L,
            limitNs = 2_550_000_000L,
        )!!
        assertEquals(2_500_000_000L, disjoint.fromNs)
        assertEquals(listOf(2_500_000_000L, 2_600_000_000L), disjoint.presents)
        assertTrue(disjoint.discontinuity)

        // Missing header returns null so caller can fall back to gfxinfo.
        assertNull(history.read(listOf("Unknown option"), 2_700_000_000L, 2_710_000_000L, startNs, 2_550_000_000L, 2_650_000_000L))
    }

    @Test fun frameTimelineRebasesWhenStaleIdleBaselinePushesNewPresentsIntoFuture() {
        val target = "com.example.app"
        val history = AppFrameTimelineHistory(target)
        val startNs = 10_000_000_000L

        // Display was idle for 5s before recording started; Poll 1 anchors old frame at 10.10s.
        val oldIdle = listOf(
            "Number of display frames : 1",
            "Display Frame 0",
            "Vsync Period:   16.666667",
            "Actual  \t|\t  1.00\t|\t  2.00\t|\t  10.00",
            "    Layer - TX - $target/$target.MainActivity#10",
            "    Token: 1",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        assertEquals(10_100_000_000L, history.read(oldIdle, 10_100_000_000L, 10_120_000_000L, startNs, startNs, 10_050_000_000L)!!.fromNs)

        // Still idle on Poll 2 -> truthful 0-frame coverage.
        val stillIdle = history.read(oldIdle, 10_350_000_000L, 10_370_000_000L, startNs, startNs, 10_300_000_000L)!!
        assertTrue(stillIdle.presents.isEmpty())

        // User taps at t=10.50s; because frame 0 was actually from 5s pre-session, frame 1 is at +5500ms relative.
        val resumed = listOf(
            "Number of display frames : 2",
            "Display Frame 0",
            "Vsync Period:   16.666667",
            "Actual  \t|\t  1.00\t|\t  2.00\t|\t  10.00",
            "    Layer - TX - $target/$target.MainActivity#10",
            "    Token: 1",
            "    Is Buffer?: 1",
            "    Present State : Presented",
            "Display Frame 1",
            "Vsync Period:   16.666667",
            "Actual  \t|\t 5500.00\t|\t 5505.00\t|\t 5510.00",
            "    Layer - TX - $target/$target.MainActivity#10",
            "    Token: 2",
            "    Is Buffer?: 1",
            "    Present State : Presented",
        )
        val woke = history.read(resumed, 10_600_000_000L, 10_620_000_000L, startNs, 10_300_000_000L, 10_550_000_000L)!!
        // Rebased onto beforeDumpNs (10.60s) instead of drifting to 15.60s; old pre-session frame 0 lands at 5.10s.
        assertEquals(10_300_000_000L, woke.fromNs)
        assertTrue(woke.presents.last() == 10_600_000_000L)
    }

    @Test fun appFrameSourceSupportsAndroid14EmptyListAndroid17LatencyAndLegacyBackoff() = runTest {
        val pkg = "com.example.game"
        val focus = "$pkg/.MainActivity"

        // 1. Android 14 crDroid new SF frontend: --list returns empty, --frametimeline captures SurfaceView.
        val crdroidShell = RecordingShell(listEmpty = true, timelineEnabled = true)
        val crdroidSource = AppFrameSource(crdroidShell, pkg) { crdroidShell.now }
        val startNs = 10_000_000_000L
        val acc = FrameAccumulator(startNs)

        crdroidShell.now = startNs + 100_000_000L
        crdroidShell.timelineLines = timelineDump(pkg, listOf(10.0 to 1, 18.33 to 2))
        val first = crdroidSource.read(focus, startNs, startNs + 50_000_000L)!!
        assertEquals(AppFrameSource.FRAMETIMELINE, first.source)
        assertNull(acc.append(first.fromNs, startNs + 50_000_000L, first.presents, first.discontinuity))
        assertEquals(1, crdroidShell.listCalls)

        // Next poll 250ms later: --list stays backed off (5s), FrameTimeline aligns and emits exact intervals.
        crdroidShell.now = startNs + 350_000_000L
        crdroidShell.timelineLines = timelineDump(pkg, listOf(10.0 to 2, 18.33 to 3, 26.67 to 4))
        val second = crdroidSource.read(focus, startNs, startNs + 300_000_000L)!!
        assertEquals(1, crdroidShell.listCalls)
        val batch = acc.append(second.fromNs, startNs + 300_000_000L, second.presents, second.discontinuity)!!
        assertEquals(2, batch.frames.size)
        assertEquals(8_340_000L, batch.frames[1].intervalNs)

        // 2. Android 17 working device: momentary idle start on --latency does NOT adopt FrameTimeline or mix providers.
        val a17Shell = RecordingShell(
            listLines = listOf("RequestedLayerState{SurfaceView[$pkg/.MainActivity](BLAST)#42 parentId=10}"),
            latencyPresents = emptyList(),
            timelineEnabled = true,
        )
        a17Shell.now = startNs + 100_000_000L
        a17Shell.timelineLines = timelineDump("other.app", listOf(10.0 to 1, 18.33 to 2))
        val a17Source = AppFrameSource(a17Shell, pkg) { a17Shell.now }
        assertNull(a17Source.read(focus, startNs, startNs + 50_000_000L))
        assertEquals(0, a17Shell.timelineCalls)
        // App starts rendering -> --latency wins cleanly on the very next poll.
        a17Shell.now = startNs + 300_000_000L
        a17Shell.latencyPresents = listOf(startNs + 200_000_000L, startNs + 208_333_333L)
        val a17Read = a17Source.read(focus, startNs, startNs + 250_000_000L)!!
        assertEquals(AppFrameSource.LATENCY, a17Read.source)
        assertEquals(0, a17Shell.timelineCalls)

        // 3. Android 7-11 legacy device: empty --list + unsupported --frametimeline (grep exit 1) backs off and uses HWUI.
        val legacyShell = RecordingShell(
            listEmpty = true,
            timelineEnabled = false,
            gfxPresents = listOf(startNs + 10_000_000L, startNs + 26_666_667L),
        )
        val legacySource = AppFrameSource(legacyShell, pkg) { legacyShell.now }
        legacyShell.now = startNs + 100_000_000L
        val hwui1 = legacySource.read(focus, startNs, startNs + 50_000_000L)!!
        assertEquals(AppFrameSource.HWUI, hwui1.source)
        assertEquals(1, legacyShell.timelineCalls)
        legacyShell.now = startNs + 350_000_000L
        legacyShell.gfxPresents = listOf(startNs + 26_666_667L, startNs + 43_333_333L, startNs + 60_000_000L)
        val hwui2 = legacySource.read(focus, startNs, startNs + 300_000_000L)!!
        assertEquals(AppFrameSource.HWUI, hwui2.source)
        // Backoff prevented hammering unsupported --frametimeline on poll 2.
        assertEquals(1, legacyShell.timelineCalls)
    }

    private fun timelineDump(pkg: String, frames: List<Pair<Double, Int>>): List<String> = buildList {
        add("Number of display frames : ${frames.size}")
        frames.forEachIndexed { i, (ms, token) ->
            add("Display Frame $i")
            add("Vsync Period:   8.333333")
            add("Actual  \t|\t  0.00\t|\t  1.00\t|\t  ${"%.2f".format(java.util.Locale.US, ms)}")
            add("    Layer - TX - SurfaceView[$pkg/.MainActivity](BLAST)#123")
            add("    Token: $token")
            add("    Is Buffer?: 1")
            add("    Present State : Presented")
        }
    }

    private class RecordingShell(
        private val listEmpty: Boolean = false,
        private val listLines: List<String> = emptyList(),
        var latencyPresents: List<Long> = emptyList(),
        private val timelineEnabled: Boolean = false,
        var timelineLines: List<String> = emptyList(),
        var gfxPresents: List<Long> = emptyList(),
    ) : Privileged {
        override val state = MutableStateFlow(RootState.GRANTED)
        override suspend fun ensure() = true
        var now = 10_000_000_000L
        var listCalls = 0
        var timelineCalls = 0

        override suspend fun run(script: String, timeoutMs: Long): ShellResult {
            assertEquals(Lane.FPS, coroutineContext[ShellLane]?.lane)
            return when {
                "--list" in script -> {
                    listCalls++
                    ShellResult(0, if (listEmpty) emptyList() else listLines, emptyList())
                }
                "--latency" in script -> ShellResult(0, buildList {
                    add("KP_LAYER_0")
                    add("8333333")
                    latencyPresents.forEach { add("0 $it 0") }
                }, emptyList())
                "--frametimeline" in script -> {
                    timelineCalls++
                    if (timelineEnabled) ShellResult(0, timelineLines, emptyList())
                    else ShellResult(1, emptyList(), emptyList()) // grep exit 1 when unsupported
                }
                "gfxinfo" in script -> ShellResult(0, buildList {
                    add("Flags,FrameCompleted,DisplayPresentTime")
                    gfxPresents.forEach { add("0,$it,$it") }
                }, emptyList())
                else -> ShellResult(0, emptyList(), emptyList())
            }
        }

        override suspend fun runLong(script: String, timeoutMs: Long, onLine: ((String) -> Unit)?): ShellResult =
            error("Unexpected runLong")
    }

    @Test fun powerUsesTimestampsAndDoesNotExtrapolateOrBridgeCharging() {
        val power = PowerIntegration()
        power.add(100_000_000, 2.0)
        power.add(1_100_000_000, 4.0)
        power.add(2_900_000_000, 6.0)
        power.add(2_700_000_000, 400.0) // Stale samples do not change peak or energy.
        val full = power.stats(3_000_000_000)
        assertEquals(12.0, full.joules!!, .00001)
        assertEquals(12 / 2.8, full.averageWatts!!, .00001)
        assertEquals(6.0, full.peakWatts!!, .00001)
        power.add(3_000_000_000, null)
        power.add(4_000_000_000, 8.0)
        power.add(5_000_000_000, 8.0)
        val partial = power.stats(5_010_000_000)
        assertEquals(20.0, partial.observedJoules!!, .00001)
        assertEquals(3_800_000_000, partial.observedNs)
        assertNull(partial.joules)
        power.add(9_000_000_000, 8.0) // Missed polls are not treated as continuous power.
        assertEquals(20.0, power.stats(9_000_000_000).observedJoules!!, .00001)
    }

    @Test fun plotRetainsAnIsolatedStutterAndMissingSnapshot() {
        val plot = PlotSamples(0, 100_000, null)
        for (i in 1..250) plot.add(i.toLong(), when (i) {
            91 -> 70.0
            93 -> Double.NaN
            else -> 8.0
        })
        val series = plot.series()
        assertTrue(series.times.size <= 7)
        assertEquals(70f, series.values[series.times.indexOf(91)], 0f)
        assertTrue(series.values[series.times.indexOf(93)].isNaN())
    }
}
