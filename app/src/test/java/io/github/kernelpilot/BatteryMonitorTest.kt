package io.github.kernelpilot

import android.content.Intent
import android.os.BatteryManager
import android.view.Display
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.monitor.ACTION_RESET_BATTERY_STATS
import io.github.kernelpilot.monitor.BatteryAccounting
import io.github.kernelpilot.monitor.BatteryCurrentSample
import io.github.kernelpilot.monitor.BatteryNotificationPower
import io.github.kernelpilot.monitor.BatteryMonitorEvents
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.monitor.BatteryTracker
import io.github.kernelpilot.monitor.MonitorNotificationContent
import io.github.kernelpilot.monitor.monitorAttempt
import io.github.kernelpilot.monitor.monitorScreenOn
import io.github.kernelpilot.ui.screens.isHyperOsChinaBuild
import io.github.kernelpilot.ui.screens.isXiaomiDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
class BatteryMonitorTest {
    @Test fun refreshContinuesAfterIdleTimeoutAndTransitionsInterruptIt() = runTest {
        val events = BatteryMonitorEvents()
        val interval = BatteryMonitorEvents.intervalMs(interactive = false)
        val timer = async { events.next(interval) }
        testScheduler.advanceTimeBy(interval - 1)
        assertFalse(timer.isCompleted)
        assertNull(timer.await().action)

        repeat(10) { events.offer(Intent.ACTION_BATTERY_CHANGED) }
        events.offer(Intent.ACTION_POWER_CONNECTED)
        events.offer(ACTION_RESET_BATTERY_STATS)
        events.offer(Intent.ACTION_SCREEN_ON)
        assertEquals(Intent.ACTION_POWER_CONNECTED, events.next(interval).action)
        assertEquals(ACTION_RESET_BATTERY_STATS, events.next(interval).action)
        assertEquals(Intent.ACTION_SCREEN_ON, events.next(interval).action)
        assertNull(events.next(interval).action)
        val activeInterval = BatteryMonitorEvents.intervalMs(interactive = true)
        val start = testScheduler.currentTime
        assertNull(events.next(activeInterval).action)
        assertEquals(5_000L, testScheduler.currentTime - start)
    }

    @Test fun batteryPowerPromptIdentifiesXiaomiChinaFirmwareFromBuildFields() {
        assertTrue(isXiaomiDevice("Xiaomi", "Redmi"))
        assertTrue(isXiaomiDevice("unknown", "POCO"))
        assertFalse(isXiaomiDevice("Google", "Pixel"))

        assertTrue(isHyperOsChinaBuild("OS2.0.13.0.VOACNXM", ""))
        assertTrue(isHyperOsChinaBuild("eng.user", "Xiaomi OS3.0.1.0.WMYCNXM release-keys"))
        assertTrue(isHyperOsChinaBuild("2.0.13.0.VOACNXM", ""))
        assertFalse(isHyperOsChinaBuild("OS2.0.13.0.VOAMIXM", ""))
        assertFalse(isHyperOsChinaBuild("OS2.0.13.0.VOAEUXM", ""))
        assertFalse(isHyperOsChinaBuild("V14.0.13.0.TMOCNXM", ""))
        assertFalse(isHyperOsChinaBuild("1234567", "AP3A.241105.008 release-keys"))
    }

    @Test fun idleNotificationsOnlyRepostWhenTheirVisibleContentChanges() {
        val current = MonitorNotificationContent("40% · Discharging", "40% · Discharging", "Screen off: 1m", 40)
        assertTrue(current.shouldPublish(previous = null, screenOn = false))
        assertFalse(current.copy().shouldPublish(current, screenOn = false))
        assertTrue(current.copy().shouldPublish(current, screenOn = true))
        assertTrue(current.copy(body = "Screen off: 2m").shouldPublish(current, screenOn = false))
        assertTrue(current.copy(title = "40% · Charging").shouldPublish(current, screenOn = false))
        assertTrue(current.copy(expandedTitle = "40% · Discharging 200 mA").shouldPublish(current, screenOn = false))
        assertTrue(current.copy(iconLevel = null).shouldPublish(current, screenOn = false))
    }

    @Test fun cachedNotificationPowerSurvivesScreenOffButExpiresOrDropsOnPowerTransition() {
        val discharging = BatteryNow(70f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, null, null)
        val cached = BatteryNotificationPower(discharging.status, discharging.plugged, -350_000, 4000, 1_000)
        val display = cached.applyTo(discharging.copy(level = 69f), 61_000)
        assertEquals(-350_000, display.currentUa)
        assertEquals(1.4, display.notificationWatts)
        assertEquals(69f, display.level)
        assertNull(cached.applyTo(discharging, 121_001).currentUa)
        assertNull(cached.applyTo(discharging.copy(plugged = BatteryManager.BATTERY_PLUGGED_USB), 2_000).currentUa)
        assertNull(cached.applyTo(discharging.copy(status = BatteryManager.BATTERY_STATUS_CHARGING), 2_000).currentUa)
    }

    @Test fun litDisplayUsesTheFastPollEvenWhenThePowerFlagWouldDisagree() {
        assertTrue(monitorScreenOn(Display.STATE_ON) { false })
        assertEquals(5_000L, BatteryMonitorEvents.intervalMs(monitorScreenOn(Display.STATE_ON) { false }))
        assertFalse(monitorScreenOn(Display.STATE_DOZE) { true })
        assertFalse(monitorScreenOn(Display.STATE_OFF) { true })
        assertTrue(monitorScreenOn(Display.STATE_UNKNOWN) { true })
        assertFalse(monitorScreenOn(null) { false })
    }

    @Test fun screenEventsTakePrecedenceOverAnInFlightPowerQuery() {
        val events = BatteryMonitorEvents({ 0 }, { 0 }, { 0 })
        events.refreshScreen {
            events.offer(Intent.ACTION_SCREEN_OFF)
            events.offer(Intent.ACTION_SCREEN_ON)
            false
        }
        assertEquals(true, events.screenOn)
        events.refreshScreen { false }
        assertEquals(false, events.screenOn)
    }

    @Test fun queuedReadingsPreserveScreenOffDrainEvenWhenTheWorkerRunsAfterUnlock() = runTest {
        var elapsed = 1_000L
        var uptime = 1_000L
        val events = BatteryMonitorEvents({ elapsed }, { uptime }, { elapsed })
        val battery = BatteryNow(90f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, null, null)
        events.offer(Intent.ACTION_SCREEN_ON)
        events.updateBattery(battery)
        elapsed += 600_000
        uptime += 600_000
        events.updateBattery(battery.copy(level = 80f))
        events.offer(Intent.ACTION_SCREEN_OFF)
        elapsed += 3_600_000
        uptime += 60_000
        // A slow sticky read finishes after the receiver already has the newer level.
        events.refreshBattery {
            events.updateBattery(battery.copy(level = 78f))
            battery
        }
        events.offer(Intent.ACTION_SCREEN_ON)

        var session = BatterySession()
        repeat(6) {
            val event = events.next(0)
            val state = event.battery ?: return@repeat
            session = BatteryAccounting.checkpoint(session, event.elapsed, event.uptime, state.level,
                event.screenOn!!, state.powered, state.discharging())
        }
        assertEquals(10f, session.screenOnDrain, 0f)
        assertEquals(2f, session.screenOffDrain, 0f)
        assertEquals(600_000L, session.screenOnDrainMs)
        assertEquals(3_600_000L, session.screenOffDrainMs)
        assertEquals(3_540_000L, session.deepSleepMs)
        assertEquals(78f, events.battery!!.level, 0f)
    }

    @Test fun transientFailuresAllowLaterPublicationAndCancellationPropagates() = runTest {
        val errors = mutableListOf<String?>()
        val publication = mutableListOf<Int>()
        val account = monitorAttempt({ errors += it.message }) { throw IllegalStateException("accounting failed") }
        assertNull(account)
        monitorAttempt({ errors += it.message }) { publication += 42 }
        monitorAttempt({ errors += it.message }) { throw IllegalStateException("notification failed") }
        monitorAttempt({ errors += it.message }) { publication += 43 }
        assertEquals(listOf("accounting failed", "notification failed"), errors)
        assertEquals(listOf(42, 43), publication)
        try {
            monitorAttempt({ errors += it.message }) { throw CancellationException("stop") }
            throw AssertionError("Cancellation was swallowed")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    @Test fun stalledCurrentReadExpiresWithoutDiscardingTheBatteryState() {
        val battery = BatteryNow(71f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, 4000, null)
        val previous = BatteryCurrentSample(battery, 1_000, -350_000)
        assertEquals(-350_000, previous.currentFor(battery.copy(level = 70f), 6_000))
        assertNull(previous.currentFor(battery, 16_001))
        assertNull(previous.currentFor(battery.copy(status = BatteryManager.BATTERY_STATUS_CHARGING,
            plugged = BatteryManager.BATTERY_PLUGGED_AC), 6_000))

        val start = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 71f, true, battery.powered, battery.discharging())
        val recovered = BatteryAccounting.checkpoint(start, 301_000, 301_000, 70f, true, battery.powered, battery.discharging())
        assertEquals(300_000L, recovered.screenOnDrainMs)
        assertEquals(1f, recovered.screenOnDrain, 0f)
    }

    @Test fun missedCurrentReadsKeepRecentDischargeWattsUntilTheReadingExpires() {
        val battery = BatteryNow(71f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, null, 4000, null)
        val previous = BatteryCurrentSample.afterRead(null, battery, 1_000, -350_000)
        val missed = BatteryCurrentSample.afterRead(previous, battery, 6_000, null)
        val current = missed?.currentFor(battery, 11_000)
        assertEquals(-350, battery.copy(currentUa = current).currentMa)
        assertEquals(1.4, battery.copy(currentUa = current).notificationWatts ?: Double.NaN, 0.0)
        assertNull(missed?.currentFor(battery, 16_001))

        val recovered = BatteryCurrentSample.afterRead(missed, battery, 11_000, -500_000)
        assertEquals(-500_000, recovered?.currentFor(battery, 16_001))
        val charging = battery.copy(status = BatteryManager.BATTERY_STATUS_CHARGING, plugged = BatteryManager.BATTERY_PLUGGED_AC)
        assertNull(BatteryCurrentSample.afterRead(recovered, charging, 16_001, null))
    }

    @Test fun accountingContinuesWhileSaveRequestsArePending() = runTest {
        val temp = Files.createTempDirectory("kp-battery-async").toFile()
        try {
            val store = JsonStore(temp.resolve("battery.json"), BatterySession.serializer(), BatterySession())
            var now = 1_000L
            var requested = 0
            val tracker = BatteryTracker(store) { now to now }.apply {
                requestSave = { requested++ }
            }
            tracker.reset(81f, screenOn = true, boot = 4, powered = false)
            now += 5_000
            tracker.onTick(true, 80f, true, false, boundary = true)
            now += 5_000
            tracker.onTick(true, 79f, true, false)
            assertEquals(3, requested)
            assertEquals(0, store.writes)
            assertEquals(10_000L, store.value.screenOnDrainMs)
            assertEquals(2f, store.value.screenOnDrain, 0f)
            tracker.flush()
            assertEquals(1, store.writes)
            val readback = JsonStore(temp.resolve("battery.json"), BatterySession.serializer(), BatterySession())
            assertEquals(store.value, readback.value)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun batteryManagerCurrentUsesSignedMicroampsAndRejectsIncoherentSnapshots() {
        val charging = BatteryManager.BATTERY_STATUS_CHARGING
        val draining = BatteryManager.BATTERY_STATUS_DISCHARGING
        val paused = BatteryManager.BATTERY_STATUS_NOT_CHARGING
        val full = BatteryManager.BATTERY_STATUS_FULL
        val ac = BatteryManager.BATTERY_PLUGGED_AC
        assertEquals(15_000, BatteryReader.currentUa(15_000, charging, ac))
        assertEquals(-15_000, BatteryReader.currentUa(-15_000, draining, 0))
        assertEquals(-420, BatteryReader.currentUa(-420, paused, ac))
        assertNull(BatteryReader.currentUa(15_000, draining, ac))
        assertNull(BatteryReader.currentUa(15_000, paused, ac))
        assertNull(BatteryReader.currentUa(15_000, draining, -1))
        assertEquals(15_000, BatteryReader.currentUa(-15_000, charging, ac))
        assertNull(BatteryReader.currentUa(-15_000, charging, -1))
        assertNull(BatteryReader.currentUa(Int.MIN_VALUE, charging, ac))
        assertNull(BatteryReader.currentUa(Int.MIN_VALUE, draining, 0))
        assertNull(BatteryReader.currentUa(null, draining, 0))
        assertNull(BatteryReader.currentUa(15_000, full, ac))
        assertNull(BatteryReader.currentUa(0, BatteryManager.BATTERY_STATUS_UNKNOWN, 0))

        assertEquals(4500, BatteryReader.voltageMv(4500))
        assertEquals(4500, BatteryReader.voltageMv(4_500_000))
        assertNull(BatteryReader.voltageMv(0))
        assertNull(BatteryReader.voltageMv(98_000))
        val b = BatteryNow(51f, paused, BatteryManager.BATTERY_PLUGGED_AC, null, 4500, -15_000)
        assertTrue(b.powered)
        assertFalse(b.charging)
        assertEquals(0.0675, b.notificationWatts!!, 0.0001)
        assertNull(b.copy(status = full).notificationWatts)
    }

    @Test fun positiveGaugeReadingUnpluggedStillShowsDischargeCurrentAndWatts() {
        val draining = BatteryManager.BATTERY_STATUS_DISCHARGING
        val current = BatteryReader.currentUa(325_000, draining, 0)
        val battery = BatteryNow(51f, draining, 0, null, 4000, current)
        assertEquals(-325, battery.currentMa)
        assertEquals(-1.3, battery.watts!!, 0.0001)
        assertEquals(1.3, battery.notificationWatts!!, 0.0001)
    }

    @Test fun resetPersistsAndStartsAccountingFromTheNewBaseline() = runTest {
        val temp = Files.createTempDirectory("kp-battery-reset").toFile()
        try {
            val file = temp.resolve("battery.json")
            val store = JsonStore(file, BatterySession.serializer(), BatterySession())
            var now = 1_000L
            val tracker = BatteryTracker(store) { now to now }
            tracker.onTick(true, 80f, true, false)
            now += 5_000
            tracker.onTick(true, 79f, true, false)
            assertEquals(1f, store.value.screenOnDrain, 0f)

            tracker.reset(79f, screenOn = false, boot = 4, powered = false)
            assertEquals(3, store.writes)
            assertEquals(0f, store.value.screenOnDrain, 0f)
            assertEquals(0L, store.value.screenOnMs)
            assertEquals(0L, store.value.screenOffMs)
            assertEquals(now, store.value.startElapsed)
            assertEquals(4, store.value.bootCount)

            now += 3_000
            tracker.onTick(true, 78f, false, false)
            assertEquals(1f, store.value.screenOffDrain, 0f)
            assertEquals(3_000L, store.value.screenOffMs)
            assertEquals(4, store.writes)

            tracker.reset(level = null, screenOn = false, boot = 4, powered = null)
            now += 5_000
            tracker.onTick(true, 77f, false, false)
            assertEquals(0L, store.value.screenOffMs)
            assertEquals(0f, store.value.screenOffDrain, 0f)
            assertEquals(77f, store.value.lastLevel, 0f)
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test fun continuouslyInteractiveChargingSessionKeepsDischargeStatsAtZero() {
        val start = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 35f, screenOn = true, powered = true)
        val charged = BatteryAccounting.checkpoint(start, 361_000, 361_000, 39f, screenOn = true, powered = true)
        assertEquals(0L, charged.screenOnMs)
        assertEquals(0L, charged.screenOffMs)
        assertEquals(0L, charged.screenOnDrainMs)
        assertEquals(0f, charged.screenOnDrain, 0f)
        assertNull(BatteryAccounting.perHour(charged.screenOnDrain, charged.screenOnDrainMs))
    }

    @Test fun negativeGaugeReadingWhileChargingShowsPowerAndLeavesDischargeStatsUntouched() {
        val ac = BatteryManager.BATTERY_PLUGGED_AC
        val status = BatteryReader.normalizedStatus(BatteryManager.BATTERY_STATUS_CHARGING, ac)
        val b = BatteryNow(39f, status, ac, null, 3700, BatteryReader.currentUa(-383_000, status, ac))
        assertTrue(b.charging)
        assertEquals(383, b.currentMa)
        assertEquals(1.4171, b.notificationWatts!!, 0.0001)
        val start = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 38f, true, b.powered, b.discharging())
        val later = BatteryAccounting.checkpoint(start, 361_000, 361_000, b.level, true, b.powered, b.discharging())
        assertEquals(0L, later.screenOnMs)
        assertEquals(0f, later.screenOnDrain, 0f)
    }

    @Test fun unpluggedChargingBroadcastUsesDischargeReadingAndAccounting() {
        val charging = BatteryManager.BATTERY_STATUS_CHARGING
        val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
        val full = BatteryManager.BATTERY_STATUS_FULL
        val ac = BatteryManager.BATTERY_PLUGGED_AC
        assertEquals(charging, BatteryReader.normalizedStatus(charging, ac))
        assertEquals(full, BatteryReader.normalizedStatus(full, ac))
        assertEquals(charging, BatteryReader.normalizedStatus(charging, -1))
        assertEquals(discharging, BatteryReader.normalizedStatus(discharging, 0))
        assertEquals(discharging, BatteryReader.normalizedStatus(full, 0))

        val status = BatteryReader.normalizedStatus(charging, 0)
        assertEquals(discharging, status)
        assertEquals(-383_000, BatteryReader.currentUa(-383_000, status, 0))
        val battery = BatteryNow(39f, status, 0, null, 3700, BatteryReader.currentUa(383_000, status, 0))
        assertFalse(battery.powered)
        assertFalse(battery.charging)
        assertEquals(-383, battery.currentMa)
        assertEquals(1.4171, battery.notificationWatts!!, 0.0001)
        val start = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 40f, true,
            battery.powered, battery.discharging())
        val later = BatteryAccounting.checkpoint(start, 361_000, 361_000, battery.level, true,
            battery.powered, battery.discharging())
        assertEquals(360_000L, later.screenOnMs)
        assertEquals(1f, later.screenOnDrain, 0f)
        assertEquals(10f, BatteryAccounting.perHour(later.screenOnDrain, later.screenOnDrainMs)!!, 0.001f)
    }

    @Test fun pluggedInDischargeShowsLivePowerButNeverCountsTowardTheSession() {
        for (status in listOf(BatteryManager.BATTERY_STATUS_NOT_CHARGING, BatteryManager.BATTERY_STATUS_DISCHARGING)) {
            val b = BatteryNow(40f, status, BatteryManager.BATTERY_PLUGGED_AC, null, 4000, -325_000)
            assertTrue(b.powered)
            assertEquals(1.3, b.notificationWatts!!, 0.0001)
            assertEquals(false, b.discharging())
            assertEquals(false, b.copy(currentUa = null).discharging())
            val start = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 40f, true, b.powered, b.discharging())
            val idle = BatteryAccounting.checkpoint(start, 361_000, 361_000, 39f, false, b.powered, b.discharging())
            val unplug = BatteryAccounting.checkpoint(idle, 721_000, 365_000, 38f, true, false)
            assertEquals(0L, unplug.screenOnDrainMs + unplug.screenOffDrainMs)
            assertEquals(0L, unplug.deepSleepMs)
            assertEquals(0f, unplug.screenOnDrain + unplug.screenOffDrain, 0f)
        }
    }

    @Test fun existingSessionDurationsSeedTheDischargeRateDenominators() {
        val old = AppJson.decodeFromString<BatterySession>(
            """{"screenOnMs":360000,"screenOffMs":120000,"screenOnDrain":1,"lastPowered":false}"""
        )
        assertEquals(360_000L, old.screenOnDrainMs)
        assertEquals(120_000L, old.screenOffDrainMs)
        assertEquals(true, old.lastDischarging)
        assertEquals(10f, BatteryAccounting.perHour(old.screenOnDrain, old.screenOnDrainMs)!!, 0.001f)
    }

    @Test fun importDropsPoweredTimeFromMixedSessionsAndPreservesDischargeTotals() {
        val old = BatterySession(screenOnMs = 360_000, screenOffMs = 120_000, screenOnDrainMs = 60_000,
            screenOffDrainMs = 90_000, deepSleepMs = 80_000, screenOnDrain = 2f)
        val updated = BatteryAccounting.checkpoint(old, 1_000, 1_000, 80f, screenOn = true, powered = true)
        assertEquals(60_000L, updated.screenOnMs)
        assertEquals(90_000L, updated.screenOffMs)
        assertEquals(50_000L, updated.deepSleepMs)
        assertEquals(2f, updated.screenOnDrain, 0f)
    }

    @Test fun elapsedTimeIncludesSuspendAndStopsAtThePlugEvent() {
        val start = BatterySession(startElapsed = 1_000, lastElapsed = 1_000,
            lastUptime = 1_000, lastLevel = 51f, lastScreenOn = false, lastPowered = false)
        val wake = BatteryAccounting.checkpoint(start, 61_000, 2_000, 50f, true, false)
        assertEquals(60_000L, wake.screenOffMs)
        assertEquals(59_000L, wake.deepSleepMs)
        assertEquals(1f, wake.screenOffDrain, 0f)
        val plug = BatteryAccounting.checkpoint(wake, 65_000, 6_000, 53f, true, true)
        val unplug = BatteryAccounting.checkpoint(plug, 75_000, 16_000, 50f, true, false)
        assertEquals(4_000L, unplug.screenOnMs)
        assertEquals(4_000L, unplug.screenOnDrainMs)
        assertEquals(0f, unplug.screenOnDrain, 0f)
        val later = BatteryAccounting.checkpoint(unplug, 76_000, 17_000, 49f, true, false)
        assertEquals(5_000L, later.screenOnMs)
        assertEquals(5_000L, later.screenOnDrainMs)
        assertEquals(1f, later.screenOnDrain, 0f)
    }
}
