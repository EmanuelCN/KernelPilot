package io.github.kernelpilot

import android.os.BatteryManager
import io.github.kernelpilot.monitor.AndroidBatteryHistory
import io.github.kernelpilot.monitor.BatteryCurrentCalibration
import io.github.kernelpilot.monitor.BatteryGauge
import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatteryRead
import io.github.kernelpilot.monitor.ChargeReading
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.monitor.BatterySample
import io.github.kernelpilot.monitor.BatteryUsage
import io.github.kernelpilot.monitor.CurrentCalibrator
import io.github.kernelpilot.monitor.CurrentScale
import io.github.kernelpilot.ui.screens.MonitorPage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class BatteryMonitorFixesTest {
    private val charging = BatteryManager.BATTERY_STATUS_CHARGING
    private val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
    private val usb = BatteryManager.BATTERY_PLUGGED_USB

    // ------------------------------------------------------------ current unit and power

    @Test fun counterRatiosSnapToUnitAndCellCandidates() {
        assertEquals(1.0, CurrentScale.snap(1.08)!!, 0.0)
        assertEquals(2.0, CurrentScale.snap(1.845)!!, 0.0) // measured on a OnePlus 12 while charging
        assertEquals(1000.0, CurrentScale.snap(930.0)!!, 0.0)
        assertEquals(2000.0, CurrentScale.snap(1845.0)!!, 0.0)
        assertNull(CurrentScale.snap(30.0))
        assertNull(CurrentScale.snap(Double.NaN))
    }

    /** OnePlus 12 readings: current_now -1035 "µA" while the counter rose 96 mAh in 181 s. */
    @Test fun calibratorLearnsMilliampsOnATwoCellPackFromTheChargeCounter() {
        val c = CurrentCalibrator()
        var result: Double? = null
        var counter = 456_000L
        for (i in 0..18) {
            result = c.offer(i * 10_000L, -1035, counter, charging, usb) ?: result
            counter += 5_300 // ≈ 1909 mAh per hour
        }
        assertEquals(2000.0, result!!, 0.0)
    }

    @Test fun calibratorConfirmsDocumentedMicroampsAndResetsOnStateChanges() {
        val c = CurrentCalibrator()
        var result: Double? = null
        var counter = 3_000_000L
        for (i in 0..30) {
            // Discharging at 400 mA reported in µA, negative by convention.
            result = c.offer(i * 10_000L, -400_000, counter, discharging, 0) ?: result
            counter -= 1_111
        }
        assertEquals(1.0, result!!, 0.0)
        val fresh = CurrentCalibrator()
        assertNull(fresh.offer(0, -1035, 100_000, charging, usb))
        // Unplugged half way: the window restarts instead of mixing directions.
        assertNull(fresh.offer(150_000, -400, 120_000, discharging, 0))
        assertNull(fresh.offer(160_000, null, 119_000, discharging, 0))
    }

    @Test fun provisionalScaleReadsTinyChargingCurrentsAsMilliampsOnly() {
        assertEquals(1000.0, CurrentScale.provisional(-1035, charging, usb), 0.0)
        assertEquals(1.0, CurrentScale.provisional(1_500_000, charging, usb), 0.0)
        // A discharging µA reading can genuinely be small, so it is left alone.
        assertEquals(1.0, CurrentScale.provisional(-8_000, discharging, 0), 0.0)
        assertEquals(1.0, CurrentScale.provisional(0, charging, usb), 0.0)
    }

    @Test fun normalizedCurrentGivesBatteryPowerWithChargingPolarity() {
        val ua = BatteryReader.currentUa(CurrentScale.apply(-1035, 2000.0), charging, usb)!!
        assertEquals(2_070_000, ua)
        val now = BatteryNow(25f, charging, usb, 27f, 3770, ua)
        // 3.770 V × 2.070 A, not the 0.004 W the unscaled milliamp reading gave.
        assertEquals(7.80, now.watts!!, 0.01)
        assertEquals(7.80, now.notificationWatts!!, 0.01)
        val drain = BatteryNow(60f, discharging, 0, 30f, 3900, BatteryReader.currentUa(CurrentScale.apply(420, 2000.0), discharging, 0))
        assertEquals(-840_000, drain.currentUa)
        assertEquals(3.28, drain.notificationWatts!!, 0.01)
        // No reading is no power, never a silent 0 W.
        assertNull(BatteryNow(60f, discharging, 0, 30f, 3900, null).notificationWatts)
        assertNull(BatteryReader.currentUa(null, charging, usb))
        assertEquals(Int.MAX_VALUE, CurrentScale.apply(Int.MAX_VALUE, 2000.0))
    }

    // ------------------------------------------------------------ Android's own history

    private val format2 = """
        |Battery History [Format: 2] (100% used, 4122KB used of 4096KB, 1111 strings using 65KB):
        |  11-25 13:24:48.459 TIME: 2026-11-25-13-24-48
        |  11-25 13:24:48.459 084 status=discharging health=good plug=none temp=265 volt=4254 charge=3890 +running +wake_lock +screen
        |  11-25 13:24:53.459 084 charge=3880
        |  11-25 13:25:00.459 084 charge=3870
        |  11-25 13:25:34.743 084 charge=3860
        |  11-25 13:30:00.000 083 charge=3850 -screen
        |  11-25 13:30:10.000 083 -running
        |  11-25 13:40:10.000 083 +running
        |  11-25 13:40:20.000 083 -running
        |  11-25 13:50:45.160 SHUTDOWN
        |  11-25 13:50:45.185 START
        |  11-25 13:51:08.275 TIME: 2026-11-25-13-51-08
        |  11-25 13:51:09.904 079 status=discharging health=good plug=none temp=287 volt=4146 charge=3638 +running
        |  11-25 13:51:10.830 079 +wake_lock=-1:"screen" +screen
        |  11-25 13:52:18.191 078 charge=3614
        |  11-25 14:10:00.000 078 status=charging plug=usb charge=3600
        |  11-25 14:20:00.000 081 charge=3760
    """.trimMargin().lines()

    @Test fun androidHistoryFormat2GivesLevelsScreenPowerAwakeAndBoots() {
        val r = AndroidBatteryHistory.parse(format2.asSequence(), TimeZone.getTimeZone("UTC"))
        assertTrue(r.awakeKnown)
        val s = r.samples
        assertEquals(listOf(84f, 84f, 83f, 83f, 79f, 79f, 78f, 78f, 81f), s.map { it.level })
        assertEquals(3_880_000L, s[1].chargeUah)
        assertTrue(s[0].screenOn); assertFalse(s[2].screenOn)
        assertTrue(s[4].segmentStart) // the reboot starts a new segment
        assertFalse(s[4].screenOn); assertTrue(s[5].screenOn) // "wake_lock ...screen" is not a screen change
        assertTrue(s[7].powered && s[7].charging)
        assertEquals(3_890_000L, s[0].chargeUah)
        assertEquals(4254, s[0].voltageMv)
        // 2026-11-25 13:24:48.459 UTC
        assertEquals(1795613088459L, s[0].wall)
        val segments = BatteryHistoryAnalysis.segments(s)
        assertEquals(2, segments.size)
        // Screen off 13:30 → shutdown: awake 10 s, then 10 s more, of the 20m45s observed.
        val stats = BatteryHistoryAnalysis.stats(s, s[0].wall, s[3].wall)
        assertEquals(20_000L, stats.screenOffAwakeMs)
        assertEquals(5 * 60_000L + 11_541L, stats.screenOnTotalMs)
        // Charging is counted in the totals but not in the discharge figures.
        val all = BatteryHistoryAnalysis.stats(s, s.first().wall, s.last().wall)
        assertEquals(all.screenOnTotalMs + all.screenOffTotalMs, all.observedMs)
        assertTrue(all.chargingMs >= 10 * 60_000L)
    }

    @Test fun androidHistoryWithoutRunningMarkersKeepsRecordedScreenTime() {
        val parsed = AndroidBatteryHistory.parse(sequenceOf(
            "  11-25 13:20:00.000 084 plug=none +screen",
            "  11-25 13:30:00.000 083 -screen"), TimeZone.getTimeZone("UTC"))
        assertFalse(parsed.awakeKnown)
        val samples = parsed.samples
        val stats = BatteryHistoryAnalysis.stats(samples, samples.first().wall, samples.last().wall)
        assertEquals(600_000L, stats.screenOnMs)
        assertEquals(0L, stats.deepSleepMs)
    }

    @Test fun androidHistoryOlderRelativeFormatIsAnchoredByTimeLines() {
        val lines = """
            |      0 (15) RESET:TIME: 2026-11-24-21-29-35
            |      0 (2) 100 status=full health=good plug=ac temp=250 volt=4400 charge=5000 +running +plugged +screen
            |  +1h02m03s123ms (3) 099 status=discharging plug=none -screen charge=4950
            |  +1h12m03s123ms (2) 098 charge=4900
        """.trimMargin().lines()
        val s = AndroidBatteryHistory.parse(lines.asSequence(), TimeZone.getTimeZone("UTC")).samples
        assertEquals(listOf(100f, 99f, 98f), s.map { it.level })
        assertEquals(s[0].wall + 3_723_123L, s[1].wall)
        assertTrue(s[0].powered); assertFalse(s[1].powered)
    }

    @Test fun ownRecordsOnlyExtendAndroidHistoryBackwards() {
        fun p(wall: Long, level: Float) = BatterySample(wall, wall, wall, 1, level, false, false, false)
        val android = listOf(p(1000, 80f), p(2000, 79f))
        val own = listOf(p(500, 81f), p(1500, 80f), p(2500, 78f))
        assertEquals(listOf(500L, 1000L, 2000L), AndroidBatteryHistory.merge(android, own).map { it.wall })
        assertEquals(own, AndroidBatteryHistory.merge(emptyList(), own))
    }

    /** No background monitor is involved: the history is read from the app's own shell on demand. */
    @Test fun androidHistoryLoadsThroughTheRootShellWithoutTheMonitor() = runTest {
        val shell = HostShell { script ->
            if (script == AndroidBatteryHistory.COMMAND) "printf '%s\\n' '  11-25 13:24:48.459 084 plug=none +screen' '  11-25 13:30:00.000 083 -screen'"
            else "exit 1"
        }
        val usage = BatteryUsage(shell, adb = { false })
        val history = usage.history() as BatteryUsage.History.Ok
        assertEquals(2, history.history.samples.size)
        assertEquals(listOf(AndroidBatteryHistory.COMMAND), shell.log)
        assertEquals(history, usage.history()) // cached: no second dump
        assertEquals(BatteryUsage.History.NoAccess, BatteryUsage(HostShell(root = false), adb = { false }).history())
    }

    @Test fun aFailedReportIsAFailureNotAMissingPermission() = runTest {
        val usage = BatteryUsage(HostShell { "echo 'no batterystats service' >&2; exit 1" }, adb = { false })
        val load = usage.get()
        assertTrue(load is BatteryUsage.Load.Failed)
        assertEquals(load, usage.last.value)
    }

    // ------------------------------------------------------------ Live monitor

    @Test fun liveMonitorStartsWithPerfMonThenProcessesAndKeepsStoredIds() {
        assertEquals(listOf(MonitorPage.PERFMON, MonitorPage.PROCESSES), MonitorPage.entries.take(2))
        assertEquals(1, MonitorPage.PROCESSES.preferenceId)
        assertEquals(MonitorPage.PROCESSES, MonitorPage.fromPreference(1))
        assertEquals(MonitorPage.entries.size, MonitorPage.entries.map { it.preferenceId }.toSet().size)
    }

    @Test fun packAndAndroidCountersCalibrateIndependentlyAcrossHandoffs() {
        for (unit in listOf(1, 1000)) {
            val calibration = BatteryCurrentCalibration()
            val state = BatteryNow(80f, discharging, 0, null, 4000, null)
            var saved: Double? = null
            fun sample(i: Int, source: String): BatteryGauge {
                val pack = 2_000_000L - i * 10_000L
                val charge = if (source == "android") pack * 2 else pack
                val gauge = BatteryGauge(state, 1_000L + i * 60_000L, ChargeReading(charge, null, source), null)
                return calibration.sample(gauge, -600_000 / unit, saved, { pack * 2 }) { saved = it }
            }
            sample(0, "root/BMS")
            sample(1, "root/BMS")
            val result = sample(2, "root/BMS")
            assertEquals(2.0 * unit, saved!!, 0.0)
            assertEquals(-1_200_000, result.currentUa)
            assertEquals(-600_000, result.reading.calibratedUa)
            assertEquals(-1_200_000, sample(3, "android").reading.calibratedUa)
            assertEquals(-600_000, sample(4, "root/BMS").reading.calibratedUa)
            val switched = sample(5, "app/BATTERY")
            assertEquals(-1_200_000, switched.currentUa)
            assertEquals(0, switched.reading.calibratedUa)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aBlockedCurrentReadCannotWithholdChargeOrLeakIntoTheNextSample() = runTest {
        val state = BatteryNow(80f, discharging, 0, null, 4000, null)
        val first = BatteryGauge(state, 1_000, ChargeReading(4_000_000, null, "root/BMS"), null)
        val read = BatteryRead(first)
        val start = testScheduler.currentTime
        assertEquals(first, read.sample())
        assertEquals(200L, testScheduler.currentTime - start)
        read.withCurrent.complete(first.copy(currentUa = -500_000))
        val second = first.copy(at = 6_000, reading = first.reading.copy(uah = 3_999_000))
        assertEquals(second, BatteryRead(second).sample())
    }

    @Test fun androidHistoryKeepsChargeOnlyBurstsAndResetsAllFieldsAtBoot() {
        val samples = AndroidBatteryHistory.parse(sequenceOf(
            "  11-25 13:20:00.000 080 charge=4000 plug=none",
            "  11-25 13:21:00.000 079 +screen",
            "  11-25 13:21:00.063 079 charge=3950",
            "  11-25 13:21:05.000 079 plug=usb status=charging charge=3960 volt=4032 temp=271",
            "  11-25 13:21:10.000 START",
            "  11-25 13:21:12.000 079",
            "  11-25 13:21:15.000 078")).samples
        assertEquals(3_950_000L, samples[2].chargeUah)
        val boot = samples.first { it.boot != samples.first().boot }
        assertTrue(boot.segmentStart)
        assertFalse(boot.powered || boot.charging || boot.screenOn)
        assertNull(boot.chargeUah)
        assertNull(boot.voltageMv)
        assertNull(boot.tempC)
        assertEquals(0L, samples.last().uptime)
    }

    @Test fun aModerateHalDelayStillDeliversCalibratedCurrentForTheSameCharge() = runTest {
        val state = BatteryNow(80f, discharging, 0, null, 4000, null)
        val gauge = BatteryGauge(state, 1_000, ChargeReading(4_000_000, null, "root/BMS"), null)
        for (latency in listOf(60L, 150L)) {
            val read = BatteryRead(gauge)
            launch {
                delay(latency)
                read.withCurrent.complete(gauge.copy(reading = gauge.reading.copy(calibratedUa = -600_000)))
            }
            assertEquals(-600_000, read.sample().reading.calibratedUa)
        }
    }

    @Test fun skippedAndFailedCurrentQueriesReleaseTheChargeImmediately() = runTest {
        val state = BatteryNow(80f, discharging, 0, null, 4000, null)
        val gauge = BatteryGauge(state, 1_000, ChargeReading(4_000_000, null, "root/BMS"), null)
        for (fail in listOf(false, true)) {
            val read = BatteryRead(gauge)
            val result = runCatching { read.provideCurrent { if (fail) error("unavailable") } }
            assertEquals(fail, result.isFailure)
            assertTrue(read.withCurrent.isCompleted)
            assertEquals(gauge, read.sample())
        }
    }
}
