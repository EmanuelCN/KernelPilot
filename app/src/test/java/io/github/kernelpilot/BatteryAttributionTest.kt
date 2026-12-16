package io.github.kernelpilot

import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.monitor.Attribution
import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatteryHistoryPolicy
import io.github.kernelpilot.monitor.BatteryHistoryStore
import io.github.kernelpilot.monitor.BatterySample
import io.github.kernelpilot.monitor.BatteryStatsAccess
import io.github.kernelpilot.monitor.BatteryStatsParser
import io.github.kernelpilot.monitor.StatsSnapshot
import io.github.kernelpilot.monitor.StatsSnapshotStore
import io.github.kernelpilot.monitor.UidStat
import io.github.kernelpilot.monitor.WakeStat
import io.github.kernelpilot.monitor.pruneBatteryLog
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryAttributionTest {
    @Test fun pruningRetainsCompleteRecordsAndRecoversFromAnInterruptedRewrite() {
        val dir = java.nio.file.Files.createTempDirectory("battery-prune").toFile()
        try {
            val file = File(dir, "battery_history.csv")
            val original = "first\nexpired\nlast\n"
            file.writeText(original)
            try {
                pruneBatteryLog(file) { line ->
                    if (line == "last") throw IOException("read interrupted")
                    line != "expired"
                }
                org.junit.Assert.fail("expected the rewrite to fail")
            } catch (_: IOException) {
                assertEquals(original, file.readText())
            }
            pruneBatteryLog(file) { it != "expired" }
            assertEquals("first\nlast\n", file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    // Lines from an API 36 emulator `dumpsys batterystats --charged`, plus the wake lock tables in
    // the format BatteryStats.dumpLocked prints on a phone (same indent as the heading).
    private val report = """
        |Statistics since last charge:
        |  System starts: 4, currently on battery: true
        |  Time on battery: 13m 26s 742ms (1.5%) realtime, 10m 0s 0ms (74.4%) uptime
        |  Time on battery screen off: 5m 0s 0ms (37.2%) realtime, 1m 0s 0ms (20.0%) uptime
        |  Discharge: 120 mAh
        |  Screen off discharge: 20 mAh
        |  Screen on discharge: 100 mAh
        |  Start clock time: 2026-11-24-21-29-35
        |  Screen on: 8m 26s 742ms (62.8%) 3x, Interactive: 8m 26s 742ms (62.8%)
        |  Screen brightnesses:
        |    dim 2m 0s 0ms (23.7%)
        |    medium 6m 26s 742ms (76.3%)
        |
        |  All kernel wake locks:
        |  Kernel Wake lock PowerManagerService.WakeLocks: 1h 3m 15s 231ms (2034 times) realtime
        |  Kernel Wake lock qcom_rx_wakelock: 12m 1s 2ms (512 times) realtime
        |
        |  All partial wake locks:
        |  Wake lock u0a144 *alarm*: 2m 1s 5ms (37 times) max=1235 actual=2393 realtime
        |  Wake lock u0a144 NetworkStats: sync: 30s (3 times) max=10 realtime
        |  Wake lock 1000 *job*/android/com.android.server.X: 45s 3ms (5 times) realtime
        |
        |  All wakeup reasons:
        |  Wakeup reason 200:qcom,smd-modem: 5m 2s 0ms (1000 times) realtime
        |
        |  Device battery use since last full charge
        |  Estimated power use (mAh):
        |    Capacity: 1000, Computed drain: 0, actual drain: 0
        |    Global
        |      cpu: 1.45 apps: 1.45 duration: 14h 32m 13s 568ms
        |      sensors: 229 apps: 229
        |      (on battery, screen on)
        |        cpu: 1.40 apps: 1.30 duration: 14h 29m 56s 969ms
        |        sensors: 223 apps: 223
        |      (on battery, screen off/doze)
        |        sensors: 0.5 apps: 0.5
        |      (not on battery, screen on)
        |        cpu: 0.0557 apps: 0.0555 duration: 2m 13s 641ms
        |  UID u0a144: 229 bg: 0.183 (43s 422ms) fgs: 228 (15h 23m 21s 623ms) cached: 0.00140 (336ms)
        |      cpu=0.0259 cpu:bg=0.00203 cpu:fgs=0.0239 sensors=229 sensors:bg=0.181
        |      (on battery, screen on) cpu=0.0181 cpu:bg=0.000140 sensors=223 sensors:bg=0.0957
        |      (on battery, screen off/doze) sensors=0.5 sensors:fgs=0.5
        |      (not on battery, screen on) cpu=0.00786 sensors=0.552
        |  UID u0a216: 0.224 fg: 0.215 (11h 54m 13s 938ms) bg: 0.00000900 (64ms) cached: 0.00895 (3h 29m 41s 163ms)
        |      cpu=0.224 cpu:fg=0.215
        |      (on battery, screen on) cpu=0.221 cpu:fg=0.213
        |  UID 1001: 0.01 fg: 0.01 (1h)
        |      cpu=0.01
        |      (not on battery, screen on) cpu=0.01
        |
        |  u0a144:
        |    Wake lock *alarm* realtime
        |    Total cpu time: u=890ms s=2s 20ms
        |    Total cpu time per freq: 992 0 832 0
        |  Resource Power Manager Stats
    """.trimMargin()

    @Test fun parsesMeasuredTimesCountersAndTables() {
        val r = BatteryStatsParser.parse(report)
        assertEquals(806_742L, r.onBatteryMs)
        assertEquals(600_000L, r.onBatteryUptimeMs)
        assertEquals(300_000L, r.screenOffMs)
        assertEquals(60_000L, r.screenOffUptimeMs)
        assertEquals(120.0, r.dischargeMah!!, 1e-9)
        assertEquals(100.0, r.screenOnDischargeMah!!, 1e-9)
        assertEquals(mapOf("dim" to 120_000L, "medium" to 386_742L), r.brightness)
        assertEquals(listOf("PowerManagerService.WakeLocks", "qcom_rx_wakelock"), r.kernelWakeLocks.map { it.name })
        assertEquals(3_795_231L, r.kernelWakeLocks[0].ms)
        assertEquals("200:qcom,smd-modem", r.wakeupReasons.single().name)
        // A name containing ": " stays whole.
        assertTrue(r.wakeLocks.any { it.uid == 10144 && it.name == "NetworkStats: sync" && it.ms == 30_000L })
        val gms = r.uids.single { it.uid == 10144 }
        assertEquals(151_005L, gms.wakeMs)
        assertEquals(40, gms.wakeCount)
        assertEquals(2_910L, gms.cpuMs)
        assertEquals(43_422L, gms.bgMs)
        assertEquals(55_401_623L, gms.fgsMs)
        assertNull(gms.fgMs)
    }

    @Test fun countsOnlyOnBatteryEnergyWhenAndroidSplitsByPowerState() {
        val r = BatteryStatsParser.parse(report)
        val gms = r.uids.single { it.uid == 10144 }
        // 0.0181 + 223 (screen on) + 0.5 (screen off); the charger share is left out.
        assertEquals(223.5181, gms.mah, 1e-9)
        assertEquals(0.0181, gms.components["CPU"]!!, 1e-9)
        // Only used on the charger: no battery attribution at all.
        assertFalse(r.perUid.any { it.first == 1001 })
        assertEquals(1.40, r.components["CPU"]!!, 1e-9)
        assertEquals(1.30, r.appComponents["CPU"]!!, 1e-9)
        assertEquals(223.5, r.components["Sensors"]!!, 1e-9)
        assertEquals(224.4, r.screenOnMah!!, 1e-9)
        assertEquals(0.5, r.screenOffMah!!, 1e-9)
    }

    private fun snapshot(wall: Long, onBattery: Long, start: Long = 1L, mah: Double, wake: Long, cpu: Long? = null) = StatsSnapshot(
        wall = wall, elapsed = wall, boot = 1, statsStart = start, onBatteryMs = onBattery,
        uids = listOf(UidStat(10144, mah, fgMs = wall / 10, cpuMs = cpu, wakeMs = wake, wakeCount = 1)),
        components = mapOf("CPU" to mah), appComponents = mapOf("CPU" to mah / 2),
        wakeLocks = listOf(WakeStat(10144, "*alarm*", wake, 1)),
    )

    @Test fun intervalAttributionIsTheDifferenceOfCumulativeCounters() {
        val a = snapshot(1_000_000, 100_000, mah = 10.0, wake = 5_000)
        val b = snapshot(4_600_000, 3_700_000, mah = 25.0, wake = 9_000)
        val d = Attribution.between(a, b)
        assertFalse(d.afterReset); assertFalse(d.sinceReset)
        assertEquals(15.0, d.uids.single().mah, 1e-9)
        assertEquals(4_000L, d.uids.single().wakeMs)
        assertEquals(4_000L, d.wakeLocks.single().ms)
        assertEquals(15.0, d.components["CPU"]!!, 1e-9)
        assertEquals(7.5, d.appComponents["CPU"]!!, 1e-9)
        assertEquals(1_000_000L to 4_600_000L, d.from to d.to)
    }

    @Test fun aStatsResetBetweenSnapshotsUsesOnlyTheTimeAfterIt() {
        val a = snapshot(1_000_000, 3_700_000, mah = 40.0, wake = 9_000)
        // Counters went backwards: Android reset its statistics (for example after a full charge).
        val b = snapshot(4_600_000, 600_000, start = 2L, mah = 3.0, wake = 1_000)
        val d = Attribution.between(a, b)
        assertTrue(d.afterReset)
        assertEquals(3.0, d.uids.single().mah, 1e-9)
        assertEquals(2L, d.from)
        // Never negative, even when an older counter is larger without a detected reset.
        val same = snapshot(4_600_000, 3_800_000, mah = 30.0, wake = 1_000)
        assertEquals(0L, Attribution.between(a, same).wakeLocks.sumOf { it.ms })
    }

    @Test fun withoutABaselineAttributionIsSinceAndroidsReset() {
        val b = snapshot(4_600_000, 600_000, start = 42L, mah = 3.0, wake = 1_000)
        val d = Attribution.between(null, b)
        assertTrue(d.sinceReset)
        assertEquals(42L, d.from)
    }

    @Test fun bracketPicksTheSnapshotsAroundTheInterval() {
        val s = listOf(1L, 5L, 9L).map { snapshot(it * 1000, it, mah = 1.0, wake = 1) }
        assertEquals(1000L to 9000L, StatsSnapshotStore.bracket(s, 2000, 9500)!!.let { it.first!!.wall to it.second.wall })
        assertEquals(5000L to 9000L, StatsSnapshotStore.bracket(s, 5000, 9000)!!.let { it.first!!.wall to it.second.wall })
        assertNull(StatsSnapshotStore.bracket(s, 0, 500))
    }

    @Test fun adbReportPreservesOutputAndExitStatus() = runBlocking {
        val result = BatteryStatsAccess.shellAsApp("echo report; exit 7", 5_000)
        assertEquals(listOf("report"), result.out)
        assertEquals(7, result.code)
    }

    @Test fun adbReportTimesOutWhileReadingOrWaitingForExit() = runBlocking {
        val blocked = BatteryStatsAccess.shellAsApp("exec sleep 10", 200)
        assertEquals(ShellResult.TIMEOUT, blocked.code)
        val closed = BatteryStatsAccess.shellAsApp("echo report; exec sleep 10 >&- 2>&-", 5_000)
        assertEquals(ShellResult.TIMEOUT, closed.code)
        assertEquals(listOf("report"), closed.out)
    }

    @Test fun adbCommandsUseTheInstalledPackageAndBothRequiredPermissions() {
        assertEquals(listOf(
            "adb shell pm grant io.github.kernelpilot.debug android.permission.DUMP",
            "adb shell pm grant io.github.kernelpilot.debug android.permission.PACKAGE_USAGE_STATS",
        ), BatteryStatsAccess.adbCommands("io.github.kernelpilot.debug"))
    }

    // ---------------------------------------------------------------- history

    private val minute = 60_000L

    private fun point(min: Long, level: Float, screen: Boolean = false, powered: Boolean = false, awakeMin: Long = min,
        charge: Long? = null, start: Boolean = false, boot: Int = 1, wallShift: Long = 0) = BatterySample(
        wall = 1_700_000_000_000 + min * minute + wallShift, elapsed = min * minute, uptime = awakeMin * minute, boot = boot,
        level = level, screenOn = screen, powered = powered, charging = powered, chargeUah = charge, voltageMv = 4000,
        segmentStart = start)

    @Test fun samplesSurviveEncodingAndTornLinesAreIgnored() {
        val s = point(3, 81.5f, screen = true, charge = 4_000_000).copy(currentMa = -350, tempC = 31.2f)
        assertEquals(s, BatterySample.decode(s.encode()))
        assertNull(BatterySample.decode(s.encode().dropLast(12)))
        assertNull(BatterySample.decode("2,1,2,3"))
        // Version 1 stored the raw, unnormalized current: everything else is kept, the current is not.
        val v1 = BatterySample.decode("1,1000,2000,1500,4,815,1,4000000,-1,4000,312")!!
        assertNull(v1.currentMa)
        assertEquals(81.5f, v1.level)
        assertEquals(4_000_000L, v1.chargeUah)
    }

    @Test fun historyKeepsStateChangesWholePercentStepsAndAHeartbeat() {
        val a = point(0, 80f)
        assertFalse(BatteryHistoryPolicy.shouldRecord(a, point(1, 80f)))
        assertTrue(BatteryHistoryPolicy.shouldRecord(a, point(1, 79f)))
        assertTrue(BatteryHistoryPolicy.shouldRecord(a, point(1, 80f, screen = true)))
        assertTrue(BatteryHistoryPolicy.shouldRecord(a, point(1, 80f, powered = true)))
        assertTrue(BatteryHistoryPolicy.shouldRecord(a, point(15, 80f)))
        assertTrue(BatteryHistoryPolicy.shouldRecord(a, point(1, 80f, start = true)))
    }

    @Test fun changingCounterKeepsHistoryContinuousWithoutSubtractingDifferentGauges() {
        val start = point(0, 80f, charge = 4_000_000)
        val change = point(15, 79f, screen = true, charge = 1_975_000).copy(counterStart = true)
        val end = point(20, 78f, screen = true, charge = 1_950_000)
        assertTrue(BatteryHistoryPolicy.shouldRecord(start, start.copy(counterStart = true)))
        assertEquals(change, BatterySample.decode(change.encode()))
        val samples = listOf(start, change, end)
        val stats = BatteryHistoryAnalysis.stats(samples, start.wall, end.wall)
        assertEquals(0L, stats.gapMs)
        assertEquals(15 * minute, stats.screenOffMs)
        assertEquals(5 * minute, stats.screenOnMs)
        assertEquals(1f, stats.screenOffDrain, .0001f)
        assertEquals(1f, stats.screenOnDrain, .0001f)
        assertNull(stats.measuredMah)
        assertNull(stats.estimatedMwh)
        val session = BatteryHistoryAnalysis.sessions(samples).single()
        assertFalse(session.hasGaps)
        assertNull(session.measuredMah)
        assertEquals(25.0, BatteryHistoryAnalysis.stats(samples, change.wall, end.wall).measuredMah!!, .0001)
        val charging = listOf(start, change.copy(powered = true), end.copy(powered = true, chargeUah = 2_000_000))
        val sessions = BatteryHistoryAnalysis.sessions(charging)
        assertNull(sessions.first().measuredMah)
        assertEquals(25.0, sessions.last().measuredMah!!, .0001)
    }

    @Test fun segmentsBreakAtRestartsRebootsAndClockJumps() {
        val samples = listOf(point(0, 90f), point(10, 89f), point(20, 88f, start = true), point(30, 87f),
            point(5, 86f, boot = 2).copy(wall = point(40, 0f).wall), point(50, 85f, boot = 2, wallShift = 3 * 3_600_000L))
        assertEquals(listOf(2, 2, 1, 1), BatteryHistoryAnalysis.segments(samples).map { it.samples.size })
    }

    @Test fun intervalStatsSplitScreenStatesAndMeasureTheGauge() {
        val samples = listOf(
            point(0, 100f, screen = true, charge = 5_000_000),
            point(60, 90f, screen = false, charge = 4_500_000),
            // Screen off for two hours, CPU awake for 30 minutes of it.
            point(180, 86f, screen = true, awakeMin = 90, charge = 4_300_000),
            point(240, 80f, screen = true, powered = true, awakeMin = 150, charge = 4_000_000),
            point(300, 95f, powered = true, awakeMin = 210),
        )
        val s = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(120 * minute, s.screenOnMs)
        assertEquals(120 * minute, s.screenOffMs)
        assertEquals(30 * minute, s.screenOffAwakeMs)
        assertEquals(90 * minute, s.deepSleepMs)
        assertEquals(16f, s.screenOnDrain, 1e-4f)
        assertEquals(4f, s.screenOffDrain, 1e-4f)
        assertEquals(60 * minute, s.chargingMs)
        assertEquals(15f, s.charged, 1e-4f)
        assertEquals(1000.0, s.measuredMah!!, 1e-6)
        assertEquals(4000.0, s.estimatedMwh!!, 1e-6)
        assertEquals(250.0, s.averageMa!!, 1e-6)
        assertEquals(8f, s.screenOnRate!!, 1e-4f)
        assertEquals(2f, s.screenOffRate!!, 1e-4f)
        assertEquals(0L, s.gapMs)
    }

    @Test fun historicalSplitUsesCounterMovementAtScreenChanges() {
        for (on in listOf(false, true)) for (scale in listOf(1, 2)) {
            val samples = listOf(point(0, 80f, screen = on, charge = 4_000_000L / scale),
                point(60, 80f, screen = !on, charge = 3_955_000L / scale),
                point(62, 79f, screen = !on, charge = 3_950_000L / scale))
            val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
            assertEquals(if (on) .9f else .1f, stats.screenOnDrain, .0001f)
            assertEquals(if (on) .1f else .9f, stats.screenOffDrain, .0001f)
            assertEquals(50.0 / scale, stats.measuredMah!!, .0001)
            assertEquals(62 * minute, stats.dischargingMs)
        }
    }

    @Test fun historyKeepsTheOriginalOwnerOfLateChargeAndUsesLevelsAcrossMissingReadings() {
        val idle = point(0, 80f, charge = 4_000_000)
        val wake = point(60, 80f, screen = true, charge = 3_998_500)
        val late = wake.copy(wall = wake.wall + 1_000, elapsed = wake.elapsed + 1_000,
            uptime = wake.uptime + 1_000, level = 79f)
        val end = point(62, 79f, screen = true, charge = 3_950_000)
        for (edge in listOf(wake, wake.copy(chargeUah = null))) {
            val result = BatteryHistoryAnalysis.stats(listOf(idle, edge, late, end), idle.wall, end.wall)
            assertEquals(1f, result.screenOffDrain, .0001f)
            assertEquals(0f, result.screenOnDrain, .0001f)
        }
        // The preceding idle period is outside the selection.
        val clipped = BatteryHistoryAnalysis.stats(listOf(idle, wake, late, end), wake.wall, end.wall)
        assertEquals(1f, clipped.screenOnDrain, .0001f)
        assertEquals(0f, clipped.screenOffDrain, .0001f)
    }

    @Test fun missingSampleCannotReassignPreviouslyMeasuredDrain() {
        for (scale in listOf(1, 2)) for (on in listOf(false, true)) {
            val samples = listOf(point(0, 80f, screen = on, charge = 4_000_000L / scale),
                point(60, 80f, screen = !on, charge = 3_955_000L / scale),
                point(62, 79f, screen = !on, charge = 3_950_000L / scale),
                point(65, 79f, screen = on),
                point(80, 78f, screen = on, charge = 3_900_000L / scale),
                point(140, 78f, screen = !on, charge = 3_855_000L / scale),
                point(142, 77f, screen = !on, charge = 3_850_000L / scale))
            for (last in listOf(3, 6)) {
                val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples[last].wall)
                assertEquals(if (last == 3) .9f else 2.8f, if (on) stats.screenOnDrain else stats.screenOffDrain, .0001f)
                assertEquals(if (last == 3) .1f else .2f, if (on) stats.screenOffDrain else stats.screenOnDrain, .0001f)
                assertNull(stats.measuredMah)
            }
        }
    }

    @Test fun historyKeepsSignedReboundsAcrossCounterHoles() {
        val samples = listOf(point(0, 80f, charge = 4_000_000),
            point(60, 80f, screen = true, charge = 3_955_000),
            point(62, 79f, screen = true, charge = 3_950_000),
            point(65, 80f), point(70, 81f, charge = 4_050_000), point(75, 80f, charge = 4_000_000))
        for (end in listOf(3, 5)) {
            val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples[end].wall)
            assertEquals(0f, stats.drained, .0001f)
        }
    }

    @Test fun selectedTimeAloneQualifiesAHistoricalScreenEdge() {
        for (on in listOf(false, true)) for (q in listOf(3_974_000L, null)) {
            val start = point(0, 80f, screen = on, charge = 4_000_000)
            val edge = point(60, 80f, screen = !on, charge = q)
            val late = edge.copy(wall = edge.wall + 1_000, elapsed = edge.elapsed + 1_000,
                uptime = edge.uptime + 1_000, level = 79f)
            val end = point(65, 79f, screen = !on, charge = 3_950_000)
            val samples = listOf(start, edge, late, end)
            for (before in listOf(0L, 1L, 1_000L, 59_999L)) {
                val clipped = BatteryHistoryAnalysis.stats(samples, edge.wall - before, end.wall)
                assertEquals(0f, if (on) clipped.screenOnDrain else clipped.screenOffDrain, .0001f)
            }
            val all = BatteryHistoryAnalysis.stats(samples, start.wall, end.wall)
            assertEquals(if (q == null) 1f else .52f, if (on) all.screenOnDrain else all.screenOffDrain, .0001f)
        }
    }

    @Test fun historicalGaugeRefreshJustAfterWakePreservesIdleShare() {
        val start = point(0, 81f, charge = 3_203_000)
        val wake = point(10, 81f, screen = true, charge = 3_203_000)
        val update = wake.copy(wall = wake.wall + 63, elapsed = wake.elapsed + 63,
            uptime = wake.uptime + 63, chargeUah = 3_194_000)
        val end = point(15, 80f, screen = true, charge = 3_163_000)
        val stats = BatteryHistoryAnalysis.stats(listOf(start, wake, update, end), start.wall, end.wall)
        assertEquals(.225f, stats.screenOffDrain, .0001f)
        assertEquals(.775f, stats.screenOnDrain, .0001f)
    }

    @Test fun historyRecognizesBatchesAcrossTogglesAndLevelOrdering() {
        for (on in listOf(false, true)) for (scale in listOf(1L, 2L)) for (together in listOf(false, true)) {
            val start = point(0, 80f, screen = on, charge = 4_000_000L / scale)
            val flat = (if (together) 3_998_500L else 3_974_000L) / scale
            val change = point(1, 80f, screen = !on, charge = flat)
            val back = point(2, 80f, screen = on, charge = flat)
            val edge = point(60, 80f, screen = !on, charge = flat)
            val drop = edge.copy(level = 79f, wall = edge.wall + 63, elapsed = edge.elapsed + 63,
                uptime = edge.uptime + 63, chargeUah = if (together) 3_950_000L / scale else flat)
            val end = drop.copy(wall = drop.wall + 5_000, elapsed = drop.elapsed + 5_000,
                uptime = drop.uptime + 5_000, chargeUah = 3_950_000L / scale, screenOn = on)
            val stats = BatteryHistoryAnalysis.stats(listOf(start, change, back, edge, drop, end), start.wall, end.wall)
            assertEquals(1f, if (on) stats.screenOnDrain else stats.screenOffDrain, .0001f)
            assertEquals(0f, if (on) stats.screenOffDrain else stats.screenOnDrain, .0001f)
            assertEquals(50.0 / scale, stats.measuredMah!!, .0001)
        }
    }

    @Test fun historicalSuspendCorrectsLateScreenOffAndClippedIntervals() {
        val start = point(0, 80f, screen = true, charge = 4_000_000)
        val end = point(60, 79f, charge = 3_950_000).copy(uptime = 10_000)
        for (divisor in listOf(1, 2)) {
            val stats = BatteryHistoryAnalysis.stats(listOf(start, end), end.wall - 60 * minute / divisor, end.wall)
            assertEquals(10_000L / divisor, stats.screenOnMs)
            assertEquals(3_590_000L / divisor, stats.screenOffMs)
            assertEquals(stats.screenOffMs, stats.deepSleepMs)
            assertEquals(stats.screenOnMs, stats.screenOnTotalMs)
            assertEquals(stats.screenOffMs, stats.screenOffTotalMs)
            assertEquals(1f / 360 / divisor, stats.screenOnDrain, .0001f)
            assertEquals(1f / divisor, stats.drained, .0001f)
        }
    }

    @Test fun historicalGaugeReboundsCorrectOnlyTheCurrentUnpluggedInterval() {
        val samples = listOf(
            point(0, 80f, charge = 4_000_000),
            point(5, 79f, screen = true, charge = 3_950_000),
            point(10, 80f, screen = true, charge = 4_000_000),
            point(15, 79f, powered = true, charge = 3_950_000),
            point(20, 85f, charge = 4_250_000),
            point(25, 86f, charge = 4_300_000),
            point(30, 85f, charge = 4_250_000),
        )
        for (end in listOf(3, 6)) {
            val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples[end].wall)
            assertEquals(1f, stats.screenOnDrain, .0001f)
            assertEquals(0f, stats.screenOffDrain, .0001f)
            assertEquals(50.0, stats.measuredMah!!, .0001)
            assertEquals(200.0, stats.estimatedMwh!!, .0001)
        }
        val clipped = BatteryHistoryAnalysis.stats(samples, samples[1].wall, samples[3].wall)
        assertEquals(0f, clipped.drained, .0001f)
        assertEquals(0.0, clipped.measuredMah!!, .0001)
    }

    @Test fun idleLevelChangeAtTheSameMillisecondAsUnlockCountsOnce() {
        val start = point(0, 80f)
        val before = point(10, 80f)
        val drop = before.copy(level = 78f)
        val unlock = drop.copy(screenOn = true)
        val end = point(20, 77f, screen = true)
        val samples = listOf(start, before, drop, unlock, end)
        val off = BatteryHistoryAnalysis.stats(samples, start.wall, unlock.wall)
        val on = BatteryHistoryAnalysis.stats(samples, unlock.wall, end.wall)
        assertEquals(2f, off.screenOffDrain, 0f)
        assertEquals(0f, on.screenOffDrain, 0f)
        assertEquals(1f, on.screenOnDrain, 0f)
    }

    @Test fun intervalStatsClipPartiallyCoveredPairsAndReportGaps() {
        val samples = listOf(point(0, 100f), point(60, 94f), point(120, 90f, start = true), point(180, 84f))
        val s = BatteryHistoryAnalysis.stats(samples, samples[0].wall + 30 * minute, samples[3].wall)
        assertEquals(90 * minute, s.screenOffMs)
        assertEquals(3f + 6f, s.screenOffDrain, 1e-4f)
        assertEquals(60 * minute, s.gapMs)
        assertEquals(1, s.gaps)
        // No counter reported: no measured figure rather than zero.
        assertNull(s.measuredMah)
    }

    @Test fun sessionsFollowPowerStateAndUnseenCharges() {
        val samples = listOf(point(0, 50f, powered = true), point(60, 90f), point(120, 80f),
            point(180, 95f, start = true), point(240, 90f))
        val sessions = BatteryHistoryAnalysis.sessions(samples)
        assertEquals(listOf(true, false, false), sessions.map { it.powered })
        assertEquals(listOf(50f, 90f, 95f), sessions.map { it.startLevel })
        assertEquals(80f, sessions[1].endLevel)
    }

    @Test fun sessionChargeUsesOnlyRecordedGaugeEndpoints() {
        val samples = listOf(
            point(0, 50f, powered = true, charge = 2_500_000),
            point(30, 55f, charge = 2_730_000),
            point(60, 52f, charge = 2_600_000),
            point(90, 51f, charge = 2_550_000, start = true),
            point(120, 50f, powered = true, charge = 2_500_000),
        )

        val sessions = BatteryHistoryAnalysis.sessions(samples)
        assertEquals(230.0, sessions[0].measuredMah!!, 0.0)
        assertNull(sessions[1].measuredMah)
        assertNull(sessions[2].measuredMah)
        assertNull(BatteryHistoryAnalysis.sessions(samples.take(2).map { it.copy(chargeUah = null) }).first().measuredMah)
    }

    @Test fun smallCapacityDriftPreservesTheHistoricalSplit() {
        val samples = listOf(point(0, 100f, true, charge = 4_850_000),
            point(1, 100f, true, charge = 4_846_000),
            point(2, 99f, false, charge = 4_845_000),
            point(302, 49f, false, charge = 2_300_000))
        val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(.1f, stats.screenOnDrain, .0001f)
        assertEquals(50.9f, stats.screenOffDrain, .0001f)
        assertEquals(2_550.0, stats.measuredMah!!, .0001)
    }

    @Test fun aReboundPastAHoleCannotRestoreTheCancelledActiveBase() {
        val samples = listOf(point(0, 80f, true, charge = 4_000_000),
            point(30, 80f, false, charge = 3_955_000),
            point(35, 79f, charge = 3_950_000), point(40, 79f),
            point(45, 79f, charge = 3_950_000), point(46, 79f, charge = 3_945_000),
            point(50, 80f, charge = 4_000_000), point(55, 80f, charge = 3_990_000),
            point(70, 78f, charge = 3_900_000))
        val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(0f, stats.screenOnDrain, .0001f)
        assertEquals(2f, stats.screenOffDrain, .0001f)
    }

    @Test fun historicalChargeAndEnergyRejectResetsAndExcludePlugInRises() {
        val start = point(0, 80f, charge = 4_000_000)
        val end = point(10, 79f, charge = 3_950_000)
        val reset = listOf(start, end.copy(chargeUah = 1_000_000))
        val bad = BatteryHistoryAnalysis.stats(reset, start.wall, end.wall)
        assertEquals(1f, bad.drained, .0001f)
        assertNull(bad.measuredMah)
        assertNull(bad.estimatedMwh)
        assertNull(BatteryHistoryAnalysis.sessions(reset).single().measuredMah)
        for (level in listOf(79f, 80f)) {
            val plug = point(11, level, powered = true, charge = 4_010_000)
            val samples = listOf(start, end, plug)
            val stats = BatteryHistoryAnalysis.stats(samples, start.wall, plug.wall)
            assertEquals(1f, stats.drained, .0001f)
            assertEquals(50.0, stats.measuredMah!!, .0001)
            assertEquals(200.0, stats.estimatedMwh!!, .0001)
            assertEquals(-50.0, BatteryHistoryAnalysis.sessions(samples).first().measuredMah!!, .0001)
        }
    }

    @Test fun lowLevelOrCoarseCounterAdvancesCannotProveAFineSplit() {
        for ((level, charge, drop) in listOf(Triple(80f, 4_000_000L, 50_000L), Triple(4f, 200_000L, 25_000L))) {
            val start = point(0, level, true, charge = charge)
            val edge = point(1, level, false, charge = charge - drop)
            val end = point(2, level - 1, false, charge = charge - 50_000)
            val stats = BatteryHistoryAnalysis.stats(listOf(start, edge, end), start.wall, end.wall)
            assertEquals(0f, stats.screenOnDrain, .0001f)
            assertEquals(1f, stats.screenOffDrain, .0001f)
        }
    }

    @Test fun recordedChargeOnlyUpdatesSettleSimultaneousWakeAndLevelChanges() {
        for (on in listOf(false, true)) for (step in listOf(0L, 1_000L)) {
            val start = point(0, 80f, on, charge = 4_000_000)
            val flat = point(1, 80f, on, charge = 3_985_000)
            val edge = point(60, 79f, !on, charge = 3_985_000 - step)
            val end = edge.copy(elapsed = edge.elapsed + 5_000, uptime = edge.uptime + 5_000,
                wall = edge.wall + 5_000, chargeUah = 3_950_000)
            assertTrue(BatteryHistoryPolicy.shouldRecord(edge, end))
            val stats = BatteryHistoryAnalysis.stats(listOf(start, flat, edge, end), start.wall, end.wall)
            assertEquals(1f, if (on) stats.screenOnDrain else stats.screenOffDrain, .0001f)
            assertEquals(0f, if (on) stats.screenOffDrain else stats.screenOnDrain, .0001f)
        }
    }

    @Test fun historicalBurstCorrectionUsesTheEarlierPiecesActualSuspendTime() {
        val edge = point(60, 79f, true, charge = 3_924_000)
        fun after(ms: Long, awake: Long, charge: Long) = edge.copy(level = 78f, wall = edge.wall + ms,
            elapsed = edge.elapsed + ms, uptime = edge.uptime + awake, chargeUah = charge)
        val samples = listOf(point(0, 80f, true, charge = 4_000_000),
            point(1, 80f, true, charge = 3_975_000), point(2, 79f, charge = 3_950_000),
            point(3, 79f, charge = 3_924_000), edge, after(1_000, 1_000, 3_924_000),
            after(3_000, 1_000, 3_922_000), after(6_000, 4_000, 3_900_000))
        val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(1f, stats.screenOnDrain, .0001f)
        assertEquals(1f, stats.screenOffDrain, .0001f)
    }

    @Test fun clippingCannotHideAHistoryCounterReset() {
        val start = point(0, 80f, charge = 4_000_000)
        val end = point(15, 79f, charge = 1_000_000)
        val stats = BatteryHistoryAnalysis.stats(listOf(start, end), start.wall, start.wall + 1_000L)
        assertNull(stats.measuredMah)
        assertNull(stats.estimatedMwh)
    }

    @Test fun lateWakeWithCapacityDriftReservesOnlyTheUnsettledCharge() {
        val samples = mutableListOf(point(0, 100f, charge = 5_000_000))
        for (i in 1..50) {
            val q = 5_000_000L - i * 48_000L
            samples += point(i * 2L - 1, 101f - i, charge = q + 24_000)
            samples += point(i * 2L, 100f - i, charge = q)
        }
        samples += point(101, 50f, charge = 2_595_000)
        samples += point(104, 49f, true, charge = 2_595_000)
        samples += point(105, 49f, true, charge = 2_550_000)
        val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(51f * 2 / 2450, stats.screenOnDrain, .0001f)
        assertEquals(51f, stats.drained, .0001f)
    }

    @Test fun chargeOnlySamplesCannotExtendTheirOwnHistoryWindow() {
        val store = BatteryHistoryStore(File("unused"))
        val initial = point(0, 80f, charge = 4_000_000)
        fun tick(ms: Long, on: Boolean, level: Float = 80f, q: Long? = 4_000_000 - ms / 1_000) =
            store.offer(initial.copy(wall = initial.wall + ms, elapsed = ms, uptime = ms,
                screenOn = on, level = level, chargeUah = q))
        assertTrue(tick(0, false))
        assertTrue(tick(60_000, true))
        assertTrue(tick(65_000, true))
        assertTrue(tick(70_000, true))
        assertFalse(tick(75_000, true))
        assertTrue(tick(80_000, true, 79f))
        assertTrue(tick(85_000, true, 79f))
        assertFalse(tick(91_000, true, 79f))
        assertTrue(tick(95_000, false, 79f, null))
        assertTrue(tick(155_000, false, 79f))
        assertFalse(tick(160_000, false, 79f))
        // Four hours of continuous, changing five-second readings need
        // only the 16 heartbeats once the boundary window closes.
        assertEquals(16, (1..2880).count { tick(155_000 + it * 5_000L, false, 79f) })
    }

    @Test fun delayedGaugeHistoryLearnsTheChargeOfSettledLevels() {
        for (perPoint in listOf(48_000L, 52_000L)) {
            var q = 4_999_000L
            val samples = mutableListOf(point(0, 100f, charge = 5_000_000), point(1, 100f, charge = q))
            for (i in 1..40) {
                val level = 100f - i
                val at = point(2L * i, level, charge = q)
                samples += at
                q = 5_000_000L - i * perPoint
                samples += at.copy(wall = at.wall + 5_000, elapsed = at.elapsed + 5_000,
                    uptime = at.uptime + 5_000, chargeUah = q)
            }
            samples += point(84, 59f, true, charge = q)
            samples += point(85, 59f, true, charge = q - perPoint - 2_000)
            val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
            assertEquals(41f * 2_000 / (41 * perPoint + 2_000), stats.screenOnDrain, .0001f)
        }
    }

    @Test fun historicalDriftCannotCarryChargeAcrossAScreenChange() {
        // At 45 mAh per point the 6% learning limit leaves 18 mAh
        // genuinely outstanding from the first nine levels.
        for (on in listOf(false, true)) for (perPoint in listOf(48_000L, 45_000L)) {
            val settled = maxOf(47_000L, perPoint)
            var q = 4_999_000L
            val samples = mutableListOf(point(0, 100f, on, charge = 5_000_000), point(1, 100f, on, charge = q))
            for (i in 1..9) {
                val level = 100f - i
                samples += point(i * 3L, level, on, charge = q)
                q = 5_000_000L - i * perPoint
                samples += point(i * 3L + 1, level, on, charge = q)
            }
            samples += point(29, 91f, !on, charge = q)
            samples += point(30, 90f, !on, charge = q)
            samples += point(31, 90f, !on, charge = 5_000_000L - 10 * settled)
            val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
            assertEquals(if (on) 9f else 1f, stats.screenOnDrain, .0001f)
            assertEquals(if (on) 1f else 9f, stats.screenOffDrain, .0001f)
        }
    }

    @Test fun historicalDriftSettlesBeforeFineOrSimultaneousChargeUpdates() {
        for (on in listOf(false, true)) for (fine in listOf(false, true)) {
            for (lag in listOf(false, true)) for (toggle in listOf(false, true)) {
                var q = 4_999_000L
                val samples = mutableListOf(point(0, 100f, on, charge = 5_000_000), point(1, 100f, on, charge = q))
                for (i in 1..9) {
                    val level = 100f - i
                    samples += point(i * 3L, level, on, charge = q)
                    q = 5_000_000L - i * 48_000
                    samples += point(i * 3L + 1, level, on, charge = q)
                }
                samples += point(29, 91f, !on, charge = q)
                if (toggle) {
                    samples += point(30, 91f, on, charge = q)
                    samples += point(31, 91f, !on, charge = q)
                }
                if (fine) samples += point(32, 91f, !on, charge = q - 8_000)
                if (lag) samples += point(33, 90f, !on, charge = if (fine) q - 8_000 else q)
                samples += point(34, 90f, !on, charge = q - 48_000)
                samples += point(35, 89f, !on, charge = q - 96_000)
                val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
                assertEquals(if (on) 9f else 2f, stats.screenOnDrain, .0001f)
                assertEquals(if (on) 2f else 9f, stats.screenOffDrain, .0001f)
            }
        }
    }

    @Test fun twoUnsettledHistoryLevelsCannotReduceTheExpectedCharge() {
        val samples = listOf(point(0, 100f, charge = 5_000_000), point(1, 100f, charge = 4_980_000),
            point(60, 60f, charge = 3_000_000), point(65, 59f, charge = 3_000_000),
            point(70, 58f, true, charge = 3_000_000))
        val part = point(71, 58f, true, charge = 2_918_000)
        val end = point(72, 58f, true, charge = 2_900_000)
        for (updates in listOf(listOf(end), listOf(part, end))) {
            val stats = BatteryHistoryAnalysis.stats(samples + updates, samples.first().wall, end.wall)
            assertEquals(42f, stats.screenOffDrain, .0001f)
            assertEquals(0f, stats.screenOnDrain, .0001f)
        }
    }
}
