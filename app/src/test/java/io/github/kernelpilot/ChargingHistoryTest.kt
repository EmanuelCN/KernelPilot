package io.github.kernelpilot

import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatterySample
import io.github.kernelpilot.monitor.chargingHistory
import io.github.kernelpilot.ui.screens.BatterySelection
import io.github.kernelpilot.ui.screens.BatteryVisit
import io.github.kernelpilot.ui.screens.FullChargeRange
import io.github.kernelpilot.ui.screens.Range
import io.github.kernelpilot.ui.screens.UsageData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargingHistoryTest {
    @Test fun keepsLastChargeAfterFullUnplugAndLaterPlugWithoutCharging() {
        val start = sample(10, 70f, charging = true)
        val middle = sample(20, 85f, charging = true)
        val full = sample(30, 100f, powered = true)
        val samples = listOf(start, middle, full, sample(60, 100f, powered = true), sample(61, 100f), sample(70, 99f),
            sample(80, 99f, powered = true))
        val readings = listOf(start.copy(currentMa = 2000, voltageMv = 4000, tempC = 38f),
            middle.copy(currentMa = 1000, voltageMv = 4000, tempC = 41f),
            full.copy(currentMa = 20_000, voltageMv = 4000, tempC = 50f))

        val charge = requireNotNull(history(samples, readings))
        assertEquals(listOf(start, middle, full), charge.samples)
        assertEquals(20 * 60_000L, charge.activeMs)
        assertEquals(90f, requireNotNull(charge.levelPerHour), 0.001f)
        assertEquals(6.0, requireNotNull(charge.averageWatts), 0.001)
        assertEquals(8.0, requireNotNull(charge.peakWatts), 0.001)
        assertEquals(1500.0, requireNotNull(charge.averageMa), 0.001)
        assertEquals(41f, requireNotNull(charge.peakTempC), 0.001f)
        assertFalse(charge.charging)
    }

    @Test fun pausedTimeAndCollectionGapsDoNotCountTowardRate() {
        val samples = listOf(sample(0, 40f, charging = true), sample(10, 50f, powered = true),
            sample(20, 50f, charging = true), sample(30, 60f, charging = true),
            sample(60, 70f, charging = true).copy(segmentStart = true), sample(70, 80f, charging = true))
        val charge = requireNotNull(history(samples, charging = true))
        assertEquals(2, charge.segments.size)
        assertEquals(30 * 60_000L, charge.activeMs)
        assertEquals(60f, requireNotNull(charge.levelPerHour), 0.001f)
        assertNull(charge.averageWatts)
        assertTrue(charge.charging)
        assertTrue(charge.hasGaps)
    }

    @Test fun noChargingHistoryForAnUnpluggedOrIdleBattery() {
        assertNull(history(listOf(sample(0, 80f), sample(10, 79f, powered = true))))
    }

    @Test fun selectedOlderSessionKeepsItsOwnWindowAndReadings() {
        val old = sample(10, 40f, charging = true).copy(currentMa = 1500, voltageMv = 4000, tempC = 38f)
        val full = sample(20, 50f, powered = true)
        val unplugged = sample(30, 50f)
        val current = sample(90, 45f, charging = true).copy(currentMa = 2000, voltageMv = 4000, tempC = 45f)
        val samples = listOf(old, full, unplugged, current)

        val charge = requireNotNull(history(samples, samples, charging = true, selected = old.wall))
        assertEquals(listOf(old, full, unplugged), charge.samples)
        assertEquals(10 * 60_000L, charge.activeMs)
        assertEquals(6.0, requireNotNull(charge.averageWatts), 0.001)
        assertEquals(38f, requireNotNull(charge.peakTempC), 0.001f)
        assertFalse(charge.charging)
        assertNull(history(samples, selected = unplugged.wall))
        assertNull(history(samples, selected = 1L))
    }

    @Test fun selectedPluggedSessionWithoutActiveChargingStillHasItsGraph() {
        val plugged = sample(10, 100f, powered = true)
        val unplugged = sample(30, 100f)
        val charge = requireNotNull(history(listOf(plugged, unplugged), selected = plugged.wall))
        assertEquals(listOf(plugged, unplugged), charge.samples)
        assertEquals(0L, charge.activeMs)
        assertNull(charge.levelPerHour)
    }

    @Test fun fullChargeRangeKeepsDrainAcrossTopUpsAndSwitchesBackWithoutNewSamples() {
        val samples = listOf(sample(0, 60f, charging = true), sample(20, 100f, powered = true),
            sample(30, 99f).copy(screenOn = true, currentMa = -500, voltageMv = 4000),
            sample(60, 89f, charging = true), sample(70, 95f), sample(90, 90f))
        val data = usage(samples)
        val latest = BatterySelection.derive(data, Range.SESSION, false, BatteryVisit(), null)
        val full = BatterySelection.derive(data, Range.SESSION, true, BatteryVisit(), latest)
        assertEquals(FullChargeRange.MATCHED, full.window?.fullCharge)
        assertEquals(samples[2].wall, full.window?.from)
        assertEquals(samples[2].wall to samples.last().wall, full.interval)
        val stats = requireNotNull(full.stats)
        assertEquals(15f, stats.drained, 0f)
        assertEquals(30 * 60_000L, stats.screenOnMs)
        assertEquals(20 * 60_000L, stats.screenOffMs)
        assertEquals(10 * 60_000L, stats.chargingMs)
        assertEquals(listOf(2.0), full.sampledPower.discharge)
        val restored = BatterySelection.derive(data, Range.SESSION, false, BatteryVisit(), full)
        assertEquals(latest.window, restored.window)
        assertEquals(samples[4].wall, restored.window?.from)
        assertEquals(5f, requireNotNull(restored.stats).drained, 0f)
        assertTrue(restored.sampledPower.discharge.isEmpty())
    }

    @Test fun missingFullChargeUsesLatestUnplugUntilAFullDischargeStartIsRecorded() {
        val partial = listOf(sample(0, 90f), sample(10, 70f, charging = true), sample(20, 95f),
            sample(30, 94f), sample(40, 100f, powered = true))
        val fallback = BatterySelection.derive(usage(partial), Range.SESSION, true, BatteryVisit(), null)
        assertEquals(FullChargeRange.FALLBACK, fallback.window?.fullCharge)
        assertEquals(partial[2].wall, fallback.window?.from)
        val full = partial + listOf(sample(50, 100f), sample(60, 93f), sample(70, 99f).copy(segmentStart = true))
        val updated = BatterySelection.derive(usage(full), Range.SESSION, true, BatteryVisit(), fallback)
        assertEquals(FullChargeRange.MATCHED, updated.window?.fullCharge)
        assertEquals(full[5].wall, updated.window?.from)
        assertEquals(7f, requireNotNull(updated.stats).drained, 0f)
        assertEquals(10 * 60_000L, updated.stats.gapMs)
        assertNull(BatterySelection.derive(usage(emptyList()), Range.SESSION, true, BatteryVisit(), null).window)
    }

    @Test fun latestFullUnplugLeavesExplicitSessionsAndOtherRangesIntact() {
        val samples = listOf(sample(0, 100f), sample(20, 80f, charging = true), sample(40, 100f),
            sample(60, 75f, charging = true), sample(70, 80f), sample(90, 70f))
        val data = usage(samples)
        val view = BatterySelection.derive(data, Range.SESSION, true, BatteryVisit(), null)
        assertEquals(samples[2].wall, view.window?.from)
        val selected = BatteryVisit(session = view.sessions.last())
        val old = BatterySelection.derive(data, Range.SESSION, true, selected, view)
        assertEquals(samples.first().wall to samples[1].wall, old.interval)
        assertNull(old.window?.fullCharge)
        for (range in listOf(Range.DAY, Range.WEEK)) {
            val normal = BatterySelection.derive(data, range, false, BatteryVisit(), null)
            assertEquals(normal.window, BatterySelection.derive(data, range, true, BatteryVisit(), view).window)
        }
        val period = samples[3].wall to samples[4].wall
        val custom = BatterySelection.derive(data, Range.SESSION, true, BatteryVisit(period = period), view)
        assertEquals(period, custom.interval)
        assertEquals(view.window, custom.window)
    }

    private fun usage(samples: List<BatterySample>) = UsageData(samples, samples, emptyList(), null, null,
        monitoring = true, now = samples.lastOrNull()?.wall ?: 0L, battery = null)

    private fun history(
        samples: List<BatterySample>,
        own: List<BatterySample> = emptyList(),
        charging: Boolean = false,
        selected: Long? = null,
    ) = chargingHistory(BatteryHistoryAnalysis.segments(samples), BatteryHistoryAnalysis.sessions(samples, samples.last().wall),
        own, charging, selected)

    private fun sample(minute: Int, level: Float, charging: Boolean = false, powered: Boolean = charging): BatterySample {
        val time = minute * 60_000L
        return BatterySample(time, time, time, 1, level, false, powered, charging)
    }
}
