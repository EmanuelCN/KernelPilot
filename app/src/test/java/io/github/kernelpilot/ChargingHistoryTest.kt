package io.github.kernelpilot

import io.github.kernelpilot.monitor.BatteryHistoryAnalysis
import io.github.kernelpilot.monitor.BatterySample
import io.github.kernelpilot.monitor.chargingHistory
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
