package io.github.kernelpilot

import android.content.Intent
import android.os.BatteryManager
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.monitor.BatteryAccounting
import io.github.kernelpilot.monitor.ChargeReading
import io.github.kernelpilot.monitor.BatteryGauge
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryPowerState
import io.github.kernelpilot.monitor.BatteryTracker
import io.github.kernelpilot.monitor.MonitorObservation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class BatteryAccountingTest {
    private fun BatterySession.step(seconds: Long, level: Int, on: Boolean, charge: Long? = null,
        powered: Boolean = false, awake: Long = seconds) = BatteryAccounting.checkpoint(
        this, 1_000 + seconds * 1_000, 1_000 + awake * 1_000, level.toFloat(), on, powered, chargeUah = charge)

    @Test fun reboundsCorrectOnlyTheCurrentUnpluggedStretch() {
        val start = BatterySession().step(0, 80, true)
        val rebound = start.step(300, 79, true).step(600, 80, false)
        assertEquals(0f, rebound.screenOnDrain + rebound.screenOffDrain, 0f)
        val next = rebound.step(900, 79, false)
        assertEquals(0f, next.screenOnDrain, 0f)
        assertEquals(1f, next.screenOffDrain, 0f)
        assertEquals(600_000L, next.screenOnDrainMs)
        assertEquals(300_000L, next.screenOffDrainMs)
        val charged = next.step(910, 79, false, powered = true).step(1800, 90, true)
        val corrected = charged.step(2000, 89, true).step(2300, 91, true).step(2600, 90, true)
        assertEquals(0f, corrected.screenOnDrain, 0f)
        assertEquals(1f, corrected.screenOffDrain, 0f)
    }

    @Test fun delayedGaugeUpdateDoesNotTurnAnHourOfIdleDrainIntoOneMinuteOfActiveDrain() {
        val idle = BatterySession().step(0, 80, false)
        val early = idle.step(3599, 79, false, awake = 9).step(3600, 79, true, awake = 10)
        val late = idle.step(3600, 80, true, awake = 10).step(3601, 79, true, awake = 11)
        for (wake in listOf(early, late)) {
            val end = wake.step(3660, 79, true, awake = 70)
            assertEquals(3_600_000L, end.screenOffDrainMs)
            assertEquals(3_590_000L, end.dischargeDeepSleepMs)
            assertEquals(60_000L, end.screenOnDrainMs)
            assertEquals(1f, end.screenOffDrain, 0f)
            assertEquals(0f, end.screenOnDrain, 0f)
            assertNull(BatteryAccounting.sessionRate(end.screenOnDrain, end.screenOnDrainMs))
            assertEquals(1f, BatteryAccounting.sessionRate(end.screenOffDrain, end.screenOffDrainMs)!!, 0f)
        }
        val active = idle.step(3600, 80, true).step(3610, 79, true)
        assertEquals(1f, active.screenOnDrain, 0f)
        assertNull(BatteryAccounting.sessionRate(1f, 60_000))
        assertEquals(12f, BatteryAccounting.sessionRate(1f, 300_000)!!, .001f)
    }

    @Test fun counterPartitionsOnlyTheObservedPercentageAcrossDisplayChanges() {
        val start = BatterySession().step(0, 80, true, 4_000_000)
        val off = start.step(60, 80, false, 3_980_000)
        val on = off.step(360, 80, true, 3_970_000)
        val drop = on.step(420, 79, true, 3_950_000)
        assertEquals(.8f, drop.screenOnDrain, .0001f)
        assertEquals(.2f, drop.screenOffDrain, .0001f)
        val rebound = drop.step(430, 80, true, 3_950_000)
        assertEquals(0f, rebound.screenOnDrain + rebound.screenOffDrain, .0001f)
        // Missing samples, a rising counter and a gauge reset invalidate the split.
        for (bad in listOf(null, 4_001_000L, 1_000_000L)) {
            val fallback = off.step(360, 79, false, bad)
            assertEquals(0f, fallback.screenOnDrain, 0f)
            assertEquals(1f, fallback.screenOffDrain, 0f)
        }
    }

    @Test fun aLongSuspendEndsAtThePlugBoundaryAndChargingNeverAddsTime() {
        val start = BatterySession().step(0, 80, false)
        val plug = start.step(3600, 79, false, powered = true, awake = 10)
        val powered = plug.step(7200, 77, true, powered = true, awake = 20)
        val unplug = powered.step(7500, 78, true, awake = 320)
        assertEquals(3_600_000L, unplug.screenOffDrainMs)
        assertEquals(3_590_000L, unplug.dischargeDeepSleepMs)
        assertEquals(0L, unplug.screenOnDrainMs)
        assertEquals(1f, unplug.screenOffDrain, 0f)
        assertEquals(0f, unplug.screenOnDrain, 0f)
        val end = unplug.step(7800, 77, true, awake = 620)
        assertEquals(300_000L, end.screenOnDrainMs)
        assertEquals(1f, end.screenOnDrain, 0f)
    }

    @Test fun eitherPowerBroadcastOrderExcludesThePoweredPeriodAndStaleUnplugLevel() {
        for (powerFirst in listOf(true, false)) {
            val power = BatteryPowerState()
            var s = BatterySession()
            fun event(t: Long, action: String?, plugged: Boolean, level: Int) {
                val b = BatteryNow(level.toFloat(), if (plugged) BatteryManager.BATTERY_STATUS_NOT_CHARGING
                    else BatteryManager.BATTERY_STATUS_DISCHARGING, if (plugged) 1 else 0, null, null, -350_000)
                val powered = power.resolve(action, b.powered, t)
                s = BatteryAccounting.checkpoint(s, t, t, b.level, true, powered, b.discharging(powered))
            }
            event(1_000, null, false, 80)
            if (powerFirst) {
                event(31_000, Intent.ACTION_POWER_CONNECTED, false, 80)
                event(31_050, Intent.ACTION_BATTERY_CHANGED, true, 80)
            } else {
                event(31_000, Intent.ACTION_BATTERY_CHANGED, true, 80)
                event(31_050, Intent.ACTION_POWER_CONNECTED, true, 80)
            }
            event(61_000, null, true, 79)
            if (powerFirst) {
                event(91_000, Intent.ACTION_POWER_DISCONNECTED, true, 79)
                event(91_050, Intent.ACTION_BATTERY_CHANGED, false, 78)
            } else {
                event(91_000, Intent.ACTION_BATTERY_CHANGED, false, 78)
                event(91_050, Intent.ACTION_POWER_DISCONNECTED, false, 78)
            }
            event(121_000, null, false, 77)
            assertEquals(60_000L, s.screenOnDrainMs)
            assertEquals(1f, s.screenOnDrain, 0f)
        }
    }

    @Test fun staleTimersCannotCancelAPowerBroadcast() {
        val power = BatteryPowerState()
        assertTrue(power.resolve(Intent.ACTION_POWER_CONNECTED, false, 1_000))
        assertTrue(power.resolve(null, false, 61_000))
        assertTrue(power.resolve(Intent.ACTION_SCREEN_ON, false, 63_000))
        assertFalse(power.resolve(Intent.ACTION_POWER_DISCONNECTED, false, 64_000))
        // A subsequent fresh battery update still reconciles a missed disconnect.
        assertTrue(power.resolve(Intent.ACTION_POWER_CONNECTED, false, 65_000))
        assertFalse(power.resolve(Intent.ACTION_BATTERY_CHANGED, false, 75_000))
    }

    @Test fun lateScreenOffEventCannotChargeSuspendToTheDisplay() {
        val start = BatterySession().step(0, 80, true)
        val off = start.step(3600, 80, false, awake = 10)
        assertEquals(10_000L, off.screenOnDrainMs)
        assertEquals(3_590_000L, off.screenOffDrainMs)
        assertEquals(3_590_000L, off.dischargeDeepSleepMs)
        val wake = off.step(3660, 79, true, awake = 30)
        assertEquals(3_660_000L, wake.screenOnDrainMs + wake.screenOffDrainMs)
        assertEquals(3_630_000L, wake.dischargeDeepSleepMs)
    }

    @Test fun gaugeMustDescribeTheSameBoundary() {
        val b = BatteryNow(80f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, null, null)
        val event = MonitorObservation(Intent.ACTION_SCREEN_ON, true, b, 5_000, 1_000, 0)
        val gauge = BatteryGauge(b, 5_030, ChargeReading(4_000_000, null, "android"), -300_000)
        assertTrue(gauge.matches(event))
        assertFalse(gauge.copy(at = 4_999).matches(event))
        assertFalse(gauge.copy(at = 7_000).matches(event))
        assertFalse(gauge.copy(state = b.copy(plugged = 1)).matches(event))
        assertFalse(gauge.copy(state = b.copy(level = 79f)).matches(event))
    }

    @Test fun levelBoundariesSurviveProcessDeathWithoutCountingUnobservedGaps() = runTest {
        val dir = Files.createTempDirectory("kp-battery-restart").toFile()
        try {
            fun reopen() = JsonStore(dir.resolve("session.json"), BatterySession.serializer(), BatterySession())
            var now = 1_000L
            val first = BatteryTracker(reopen()) { now to now }
            first.reset(80f, true, 1, false)
            now += 20_000
            first.onTick(true, 79f, true, false)
            val disk = reopen()
            assertEquals(1f, disk.value.screenOnDrain, 0f)
            now += 300_000
            val restarted = BatteryTracker(disk) { now to now }
            restarted.onTick(true, 78f, true, false)
            assertEquals(20_000L, disk.value.screenOnDrainMs)
            assertEquals(1f, disk.value.screenOnDrain, 0f)
            now += 10_000
            restarted.onTick(true, 77f, true, false)
            assertEquals(30_000L, disk.value.screenOnDrainMs)
            assertEquals(2f, disk.value.screenOnDrain, 0f)
            now += 10_000
            restarted.onTick(true, 77f, true, false)
            restarted.onTick(false, 0f, false, false)
            assertEquals(40_000L, reopen().value.screenOnDrainMs)
            now += 60_000
            restarted.onTick(true, 75f, false, false)
            assertEquals(0L, disk.value.screenOffDrainMs)
            assertEquals(2f, disk.value.screenOnDrain, 0f)
        } finally {
            dir.deleteRecursively()
        }
    }
}
