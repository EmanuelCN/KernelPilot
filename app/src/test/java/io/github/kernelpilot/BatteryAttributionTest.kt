package io.github.kernelpilot

import io.github.kernelpilot.monitor.Attribution
import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatteryHistoryPolicy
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
}
