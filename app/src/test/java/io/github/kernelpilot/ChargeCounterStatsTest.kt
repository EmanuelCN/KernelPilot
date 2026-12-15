package io.github.kernelpilot

import android.os.BatteryManager
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.monitor.BatteryGauge
import io.github.kernelpilot.monitor.BatteryMonitorSnapshot
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryTracker
import io.github.kernelpilot.monitor.ChargeCounterObservations
import io.github.kernelpilot.monitor.ChargePath
import io.github.kernelpilot.monitor.ChargeReading
import io.github.kernelpilot.monitor.NativeBattery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ChargeCounterStatsTest {
    private val counters = ChargeCounterObservations()
    private val battery = BatteryNow(80f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, null, null)
    private val session = BatterySession(lastPowered = false, lastLevel = 80f)
    private fun sample(uah: Long?, level: Float = 80f, source: String = "app/BATTERY",
        powered: Boolean = false, continuous: Boolean = false, capacity: Double? = 5_000_000.0) =
        ChargeReading(uah, null, source).let { reading ->
            counters.observe(session.copy(lastLevel = level, lastPowered = powered, lastDischarging = !powered),
                reading, continuous, capacity)
            counters.snapshot(BatteryGauge(battery, 1_000, reading, null), powered, 1_500)!!
        }

    @Test fun liveSnapshotReportsTheSmallestObservedDropAndChangesAtConstantLevel() {
        assertNull(sample(4_000_000).smallestUah)
        sample(4_000_000)
        sample(3_999_500, continuous = true)
        val stats = sample(3_950_000, level = 79f, continuous = true)
        assertEquals(ChargePath.BATTERY, stats.path)
        assertTrue(stats.continuous)
        assertEquals(2, stats.drops)
        assertEquals(1, stats.betweenLevels)
        assertEquals(500L, stats.smallestUah)
        assertEquals(.01, stats.smallestPercent!!, .000001)
        val snapshot = BatteryMonitorSnapshot(session, stats)
        val json = AppJson.encodeToString(BatteryMonitorSnapshot.serializer(), snapshot)
        assertEquals(snapshot, AppJson.decodeFromString(BatteryMonitorSnapshot.serializer(), json))
        assertNull(BatteryMonitorSnapshot(session).counter)
    }

    @Test fun trackingModeFollowsTheMeterAndResetClearsObservations() = runTest {
        val temp = Files.createTempDirectory("kp-counter").toFile()
        try {
            val store = JsonStore(temp.resolve("battery.json"), BatterySession.serializer(), BatterySession())
            var now = 1_000L
            val tracker = BatteryTracker(store) { now to now }.apply { requestSave = {} }
            val first = ChargeReading(4_000_000, 5_000_000, "app/BATTERY")
            tracker.reset(80f, screenOn = true, boot = 4, powered = false, reading = first)
            now += 5_000
            val next = first.copy(uah = 3_999_500)
            tracker.onTick(true, 80f, true, false, reading = next)
            val gauge = BatteryGauge(battery, now, next, null)
            val stats = tracker.counterStats(gauge, now)!!
            assertEquals(NativeBattery.loaded, stats.continuous)
            assertEquals(500L, stats.smallestUah)
            if (NativeBattery.loaded) assertEquals(.01, stats.smallestPercent!!, .000001)
            assertEquals(0, store.writes)
            tracker.reset(80f, screenOn = true, boot = 4, powered = false, reading = next)
            val reset = tracker.counterStats(gauge, now)!!
            assertFalse(reset.continuous)
            assertNull(reset.smallestUah)
            if (NativeBattery.loaded) {
                // Even with enough elapsed time for the step-rate guard,
                // the native net-loss check rejects this discontinuity.
                now += 1_200_000
                val jump = first.copy(uah = 900_000)
                tracker.onTick(true, 79f, true, false, reading = jump)
                val result = tracker.counterStats(BatteryGauge(battery.copy(level = 79f), now, jump, null), now)!!
                assertEquals(0, result.drops)
                assertNull(result.smallestUah)
            }
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun neverMeasuresAcrossPlugGapsFailuresOrSources() {
        sample(4_000_000)
        val plugged = sample(3_950_000, powered = true)
        assertTrue(plugged.powered)
        assertFalse(plugged.continuous)
        sample(3_900_000)
        sample(null)
        sample(3_850_000)
        assertEquals(0, sample(3_860_000).drops)
        assertEquals(1, sample(3_855_000).drops)
        val switched = sample(1_925_000, source = "root/BMS_NOW")
        assertEquals(ChargePath.BMS_NOW, switched.path)
        assertNull(switched.smallestUah)
        assertEquals(0, switched.drops)
        val fallback = sample(3_800_000, source = "android", continuous = true)
        assertTrue(fallback.continuous)
        assertNull(fallback.path)
        assertEquals(0, fallback.drops)
    }

    @Test fun unavailableCapacityAndStaleSamplesDoNotInventPrecision() {
        sample(4_000_000)
        val stats = sample(3_950_000, level = 79f, capacity = null)
        assertEquals(50_000L, stats.smallestUah)
        assertNull(stats.smallestPercent)
        assertEquals(0, stats.betweenLevels)
        assertFalse(stats.continuous)
        val gauge = BatteryGauge(battery, 1_000, ChargeReading(3_950_000, null, stats.source), null)
        assertNull(counters.snapshot(gauge, false, 16_001))
        assertNull(counters.snapshot(null, false, 1_000))
        counters.reset()
        assertNull(sample(3_900_000).smallestUah)
    }

    @Test fun precisionFollowsAvailableCapacityAndSurvivesATemporaryFallback() {
        sample(4_000_000, capacity = null)
        assertNull(sample(3_999_500, capacity = null).smallestPercent)
        assertEquals(.01, sample(3_999_500).smallestPercent!!, .000001)
        assertEquals(.005, sample(3_999_250, capacity = null).smallestPercent!!, .000001)
        sample(1_999_500, source = "android")
        val back = sample(3_998_000)
        assertEquals(2, back.drops)
        assertEquals(2, back.betweenLevels)
        assertEquals(250L, back.smallestUah)
        sample(1_999_000, source = "android")
        val switched = sample(1_998_000, source = "android", capacity = 2_500_000.0)
        assertEquals(1, switched.drops)
        assertEquals(.04, switched.smallestPercent!!, .000001)
    }

    @Test fun resetsDoNotCountAsResolutionObservations() {
        sample(4_000_000)
        val reset = sample(900_000)
        assertEquals(0, reset.drops)
        assertEquals(0, reset.betweenLevels)
        assertNull(reset.smallestUah)
        assertEquals(1, sample(899_500).drops)
    }
}
