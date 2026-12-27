package io.github.kernelpilot

import android.app.AppOpsManager
import android.content.Intent
import android.os.BatteryManager
import android.view.Display
import kotlinx.coroutines.ExperimentalCoroutinesApi
import io.github.kernelpilot.boot.finishBootBroadcast
import io.github.kernelpilot.core.SpecialUseAccess
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.monitor.ACTION_RESET_BATTERY_STATS
import io.github.kernelpilot.monitor.BatteryAccounting
import io.github.kernelpilot.monitor.BatteryCurrentSample
import io.github.kernelpilot.monitor.BatteryGauge
import io.github.kernelpilot.monitor.BatteryNotificationPower
import io.github.kernelpilot.monitor.BatteryMonitorEvents
import io.github.kernelpilot.monitor.BatteryNow
import io.github.kernelpilot.monitor.BatteryRead
import io.github.kernelpilot.monitor.BatteryReader
import io.github.kernelpilot.monitor.BatteryTracker
import io.github.kernelpilot.monitor.ChargeReading
import io.github.kernelpilot.monitor.MonitorAccess
import io.github.kernelpilot.monitor.MonitorMode
import io.github.kernelpilot.monitor.MonitorNotificationContent
import io.github.kernelpilot.monitor.MonitorNotificationUpdates
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.monitor.MonitorSetup
import io.github.kernelpilot.monitor.MonitorSetupState
import io.github.kernelpilot.monitor.MonitorStartIpc
import io.github.kernelpilot.monitor.monitorAttempt
import io.github.kernelpilot.monitor.monitorScreenOn
import io.github.kernelpilot.ui.screens.isHyperOsChinaBuild
import io.github.kernelpilot.ui.screens.isXiaomiDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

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

    private fun gauge(now: Long) = BatteryGauge(
        BatteryNow(80f, BatteryManager.BATTERY_STATUS_DISCHARGING, 0, 30f, 4_000, null),
        now, ChargeReading(4_000_000L, null, "android"), null,
    )

    @Test fun promptPowerAndUpdatedSessionReachTheNotificationTogetherEveryFiveSeconds() = runTest {
        var session = BatteryAccounting.checkpoint(BatterySession(), 1_000, 1_000, 80f, true, false)
        var currentMa = 0
        val refreshes = mutableListOf<Pair<Int, Long>>()
        val updates = MonitorNotificationUpdates { refreshes += currentMa to session.screenOnDrainMs }
        for (tick in 1..12) {
            val now = 1_000L + tick * BatteryMonitorEvents.intervalMs(interactive = true)
            val read = BatteryRead(gauge(now))
            // Let completion resume the poll immediately, before the reader continues.
            val poll = async(UnconfinedTestDispatcher(testScheduler)) {
                updates.poll {
                    currentMa = read.sample().currentUa!! / 1_000
                    session = BatteryAccounting.checkpoint(session, now, now, 80f, true, false)
                }
            }
            assertFalse(poll.isCompleted)
            read.completeCurrent(read.gauge.copy(currentUa = (-300 - tick) * 1_000)) { updates.powerChanged() }
            assertTrue(poll.isCompleted)
            poll.await()
        }
        assertEquals((1..12).map { -300 - it to it * 5_000L }, refreshes)
    }

    @Test fun onlyUsableLateCurrentRequestsAnExtraRefresh() = runTest {
        var refreshes = 0
        val updates = MonitorNotificationUpdates { refreshes++ }
        val missed = BatteryRead(gauge(1_000))
        updates.poll { assertEquals(missed.gauge, missed.sample()) }
        missed.completeCurrent(missed.gauge) { updates.powerChanged() }
        assertEquals(1, refreshes)
        val late = BatteryRead(gauge(6_000))
        updates.poll { assertEquals(late.gauge, late.sample()) }
        assertEquals(2, refreshes)
        late.completeCurrent(late.gauge.copy(currentUa = -350_000)) { updates.powerChanged() }
        assertEquals(3, refreshes)
    }

    @Test fun handledFailuresRefreshButCancellationOnlyReleasesThePoll() = runTest {
        var refreshes = 0
        val updates = MonitorNotificationUpdates { refreshes++ }
        updates.poll {
            monitorAttempt({ }) {
                updates.powerChanged()
                error("accounting unavailable")
            }
        }
        assertEquals(1, refreshes)
        val cancelled = runCatching { updates.poll { throw CancellationException("stop") } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertEquals(1, refreshes)
        updates.powerChanged()
        assertEquals(2, refreshes)
    }

    @Test fun explicitStartRestoresOnlyAMissingNotificationWithoutCheckingOnEveryTick() {
        val updates = MonitorNotificationUpdates { }
        val content = MonitorNotificationContent("100% · Full")
        var permissionChecks = 0
        var checks = 0
        var posts = 0
        var active = false
        fun refresh(now: Long, verify: Boolean = false) {
            if (updates.ready(now, verify, { permissionChecks++; true }, { checks++; active })) {
                updates.publishIfChanged(content, Accent.ORIGINAL) { posts++; active = true }
            }
        }
        refresh(0)
        repeat(24) { refresh((it + 1L) * 5_000L) }
        assertEquals(1, permissionChecks)
        assertEquals(0, checks)
        refresh(121_000, verify = true)
        assertEquals(1, posts)
        active = false
        refresh(122_000, verify = true)
        refresh(127_000)
        assertEquals(2, posts)
        assertEquals(2, checks)
        assertEquals(3, permissionChecks)
    }

    @Test fun persistentActiveNotificationsFailuresAllowOneRepostPerCheckAndKeepLiveUpdates() {
        val updates = MonitorNotificationUpdates { }
        val posts = mutableListOf<String>()
        var queries = 0
        fun refresh(now: Long, title: String, verify: Boolean = false) {
            if (updates.ready(now, verify, enabled = { true }, posted = {
                    queries++
                    throw IllegalStateException("activeNotifications unavailable")
                })) {
                updates.publishIfChanged(MonitorNotificationContent(title), Accent.ORIGINAL) { posts += title }
            }
        }

        refresh(0, "300 mA")
        refresh(1_000, "300 mA", verify = true)
        repeat(12) { refresh(5_000L * (it + 1), "300 mA") }
        assertEquals(1, queries)
        assertEquals(listOf("300 mA", "300 mA"), posts)

        refresh(65_000, "350 mA")
        refresh(66_000, "350 mA", verify = true)
        refresh(70_000, "350 mA")
        refresh(75_000, "400 mA")
        assertEquals(2, queries)
        assertEquals(listOf("300 mA", "300 mA", "350 mA", "350 mA", "400 mA"), posts)
    }

    @Test fun blockedNotificationRecoversOnGrantOrBoundedRetryEvenWhenContentIsStable() {
        val updates = MonitorNotificationUpdates { }
        val content = MonitorNotificationContent("CPU 34°C")
        var enabled = false
        var checks = 0
        var posts = 0
        fun refresh(now: Long, verify: Boolean = false) {
            if (updates.ready(now, verify, { checks++; enabled }, { error("No active post") })) {
                updates.publishIfChanged(content, Accent.ORIGINAL) { posts++ }
            }
        }
        refresh(0)
        enabled = true
        refresh(5_000)
        assertEquals(1, checks)
        assertEquals(0, posts)
        refresh(60_000)
        assertEquals(1, posts)
        enabled = false
        refresh(65_000, verify = true)
        enabled = true
        refresh(66_000, verify = true)
        assertEquals(2, posts)
    }

    @Test fun onlySuccessfulPostsSuppressIdenticalContentAndAccent() {
        val updates = MonitorNotificationUpdates { }
        val current = MonitorNotificationContent("40% · Discharging", "40% · Discharging", "Screen off: 1m", 40)
        val posts = mutableListOf<Pair<MonitorNotificationContent, Accent>>()
        fun post(content: MonitorNotificationContent, accent: Accent = Accent.ORIGINAL) =
            updates.publishIfChanged(content, accent) { posts += content to accent }

        val failure = runCatching { updates.publishIfChanged(current, Accent.ORIGINAL) { error("notify failed") } }
        assertTrue(failure.isFailure)
        post(current)
        post(current.copy())
        assertEquals(listOf(current to Accent.ORIGINAL), posts)

        val changes = listOf(
            current.copy(body = "Screen off: 2m") to Accent.ORIGINAL,
            current.copy(title = "40% · Charging") to Accent.ORIGINAL,
            current.copy(expandedTitle = "40% · Discharging 200 mA") to Accent.ORIGINAL,
            current.copy(iconLevel = null) to Accent.ORIGINAL,
            current to Accent.BLUE,
        )
        for ((content, accent) in changes) {
            posts.clear()
            post(content, accent)
            post(content.copy(), accent)
            post(current)
            assertEquals(listOf(content to accent, current to Accent.ORIGINAL), posts)
        }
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

    @Test fun specialUseDenialFailsOnlyTheCurrentForegroundStart() {
        var attempts = 0
        fun start() = MonitorService.tryForegroundStart {
            if (++attempts == 1) throw SecurityException("Requires android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
        }

        assertFalse(start())
        assertEquals(1, attempts)
        assertTrue(start())
        assertEquals(2, attempts)
    }

    @Test fun unrelatedForegroundStartFailuresStillPropagate() {
        assertThrows(IllegalStateException::class.java) {
            MonitorService.tryForegroundStart { throw IllegalStateException("Unexpected service state") }
        }
    }

    @Test fun onlySpecialUsePermissionDenialsCanRequestRootRecovery() {
        val message = "Starting FGS with type specialUse requires permissions: " +
            "all of the permissions [android.permission.FOREGROUND_SERVICE_SPECIAL_USE]"
        assertTrue(SpecialUseAccess.denied(SecurityException(message)))
        assertFalse(SpecialUseAccess.denied(IllegalStateException(message)))
        assertFalse(SpecialUseAccess.denied(SecurityException("Requires android.permission.FOREGROUND_SERVICE")))
        assertFalse(SpecialUseAccess.denied(SecurityException()))
    }

    @Test fun adbSetupTargetsTheInstalledPackageInItsAndroidProfile() {
        assertEquals("adb shell cmd appops set --user 0 --uid io.github.kernelpilot FOREGROUND_SERVICE_SPECIAL_USE allow",
            MonitorAccess.adbCommand("io.github.kernelpilot", 10123))
        assertEquals("adb shell cmd appops set --user 10 --uid io.github.kernelpilot.debug FOREGROUND_SERVICE_SPECIAL_USE allow",
            MonitorAccess.adbCommand("io.github.kernelpilot.debug", 1_010_123))
    }

    @Test fun batteryExemptionRequiresARegularStartAndOnlyCoversTheSpecialUseDenial() {
        val denial = SecurityException("Requires android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
        for (regular in listOf(false, true)) for (exempt in listOf(false, true)) {
            if (regular && exempt) {
                assertEquals(MonitorMode.EXEMPT, MonitorAccess.startMode(regular, { exempt }) { throw denial })
            } else {
                assertThrows(SecurityException::class.java) {
                    MonitorAccess.startMode(regular, { exempt }) { throw denial }
                }
            }
        }
        assertThrows(SecurityException::class.java) {
            MonitorAccess.startMode(true, { true }) { throw SecurityException("Different restriction") }
        }
        assertEquals(MonitorMode.FOREGROUND, MonitorAccess.startMode(true, { error("Already promoted") }) {})
    }

    @Test fun promotionCanReplaceTheStartupNotificationEvenWithUnchangedReadings() {
        val updates = MonitorNotificationUpdates {}
        val content = MonitorNotificationContent("Battery")
        var posts = 0
        for (refresh in listOf(false, false, true, false, true)) {
            updates.publishIfChanged(content, Accent.ORIGINAL, refresh) { posts++ }
        }
        assertEquals(3, posts)
    }

    @Test fun failedPromotionRefreshRetriesIdenticalContentUntilPublished() {
        val updates = MonitorNotificationUpdates {}
        val content = MonitorNotificationContent("40% · Discharging")
        var posts = 0
        fun post() = updates.publishIfChanged(content, Accent.ORIGINAL) { posts++ }
        post()
        assertThrows(IllegalStateException::class.java) {
            updates.publishIfChanged(content, Accent.ORIGINAL, refresh = true) { error("notify failed") }
        }
        post()
        assertEquals(2, posts)
        post()
        assertEquals(2, posts)
    }

    @Test fun batterySettingsHaveNoDeadlineUntilResumeOrAnExplicitCheck() = runTest {
        for (manual in listOf(false, true)) {
            val setup = MonitorSetupState()
            setup.denied(setup.begin())
            setup.settingsOpened(true)
            testScheduler.advanceTimeBy(60_000)
            assertEquals(MonitorSetup.SETTINGS_OPEN, setup.status.value)
            val id = setup.begin(check = manual)
            lateinit var reply: (Int) -> Unit
            val start = launch { setup.start(id, true, { reply = it }) { error("Unexpected repair") } }
            testScheduler.advanceTimeBy(9_999)
            assertEquals(MonitorSetup.CHECKING, setup.status.value)
            reply(MonitorStartIpc.STARTED)
            start.join()
            assertEquals(MonitorSetup.CLEAR, setup.status.value)
        }
    }

    @Test fun settingsLaunchErrorsDoNotMaskLaterSaveOrStartFailures() = runTest {
        val setup = MonitorSetupState()
        setup.denied(setup.begin())
        setup.settingsOpened(false)
        assertEquals(MonitorSetup.SETTINGS_UNAVAILABLE, setup.status.value)
        setup.show()
        assertEquals(MonitorSetup.NEEDED, setup.status.value)
        setup.saveFailed()
        assertEquals(MonitorSetup.FAILED, setup.status.value)
        setup.show()
        setup.settingsOpened(false)
        setup.show()
        setup.start(setup.begin(check = true), true, { it(MonitorStartIpc.START_RESTRICTED) }) { error("Unexpected repair") }
        assertEquals(MonitorSetup.FAILED, setup.status.value)
    }

    @Test fun concurrentDenialCannotUndoADismissal() = runTest {
        val setup = MonitorSetupState()
        var id = setup.begin()
        setup.denied(id)
        val gate = CyclicBarrier(2)
        val attempts = 1_000
        val callback = launch(Dispatchers.Default) {
            repeat(attempts) {
                gate.await(5, TimeUnit.SECONDS)
                setup.denied(id)
                gate.await(5, TimeUnit.SECONDS)
            }
        }
        var reopened = 0
        repeat(attempts) {
            setup.show()
            id = setup.begin(check = true)
            gate.await(5, TimeUnit.SECONDS)
            setup.dismiss()
            gate.await(5, TimeUnit.SECONDS)
            if (setup.status.value != MonitorSetup.LATER) reopened++
        }
        callback.join()
        assertEquals(0, reopened)
    }

    @Test fun broadcastWaitsForDenialRepairAndTheFinalServiceReply() = runTest {
        val setup = MonitorSetupState()
        val repair = CompletableDeferred<Boolean>()
        val replies = mutableListOf<(Int) -> Unit>()
        var finishes = 0
        val start = launch { setup.start(setup.begin(), false, { replies += it }) { repair.await() } }
        val broadcast = launch { finishBootBroadcast(start) { finishes++ } }
        testScheduler.runCurrent()
        assertEquals(0, finishes)
        replies.single()(MonitorStartIpc.ACCESS_DENIED)
        testScheduler.advanceTimeBy(2_000)
        assertEquals(0, finishes)
        repair.complete(true)
        testScheduler.runCurrent()
        assertEquals(2, replies.size)
        assertEquals(0, finishes)
        replies.last()(MonitorStartIpc.STARTED)
        broadcast.join()
        assertEquals(1, finishes)
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
    }

    @Test fun unansweredStartReleasesBroadcastBeforeServiceTimeout() = runTest {
        val setup = MonitorSetupState()
        setup.denied(setup.begin())
        var finishes = 0
        val start = launch { setup.start(setup.begin(check = true), false, {}) { error("Unexpected repair") } }
        val broadcast = launch { finishBootBroadcast(start) { finishes++ } }
        testScheduler.advanceTimeBy(7_999)
        assertEquals(0, finishes)
        broadcast.join()
        assertEquals(8_000L, testScheduler.currentTime)
        assertTrue(start.isActive)
        start.join()
        assertEquals(10_000L, testScheduler.currentTime)
        assertEquals(MonitorSetup.FAILED, setup.status.value)
        assertEquals(1, finishes)
    }

    @Test fun obsoleteRepliesCannotFailANewerCheckOrRestartADisabledMonitor() = runTest {
        val setup = MonitorSetupState()
        setup.denied(setup.begin())
        val first = setup.begin(check = true)
        lateinit var reply: (Int) -> Unit
        val old = launch { setup.start(first, false, { reply = it }) { error("Obsolete repair") } }
        testScheduler.runCurrent()
        val second = setup.begin(check = true)
        assertFalse(setup.clear(first))
        reply(MonitorStartIpc.START_RESTRICTED)
        old.join()
        assertEquals(MonitorSetup.CHECKING, setup.status.value)
        var attempts = 0
        setup.start(second, false, { attempts++; it(MonitorStartIpc.ACCESS_DENIED) }) {
            setup.clear(second)
            true
        }
        assertEquals(1, attempts)
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
    }

    @Test fun slowRootAuthorizationDoesNotConsumeTheRetryResponseTimeout() = runTest {
        val setup = MonitorSetupState()
        setup.denied(setup.begin())
        val id = setup.begin(check = true)
        val repair = CompletableDeferred<Boolean>()
        val replies = mutableListOf<(Int) -> Unit>()
        val start = launch { setup.start(id, false, { replies += it }) { repair.await() } }
        testScheduler.runCurrent()
        replies.single()(MonitorStartIpc.ACCESS_DENIED)
        testScheduler.advanceTimeBy(15_000)
        assertEquals(MonitorSetup.CHECKING, setup.status.value)
        repair.complete(true)
        testScheduler.advanceTimeBy(9_999)
        assertEquals(2, replies.size)
        replies.last()(MonitorStartIpc.STARTED)
        start.join()
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
    }

    @Test fun setupWaitsForPromotionAndCanBeDeferredUntilRequested() {
        val setup = MonitorSetupState()
        val first = setup.begin()
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
        setup.denied(first)
        assertEquals(MonitorSetup.NEEDED, setup.status.value)
        setup.dismiss()
        setup.denied(setup.begin())
        assertEquals(MonitorSetup.LATER, setup.status.value)
        setup.show()
        val check = setup.begin(check = true)
        setup.started(first)
        assertEquals(MonitorSetup.CHECKING, setup.status.value)
        setup.denied(check)
        assertEquals(MonitorSetup.FAILED, setup.status.value)
        setup.show()
        assertEquals(MonitorSetup.NEEDED, setup.status.value)
        setup.checkFailed(setup.begin(check = true))
        assertEquals(MonitorSetup.FAILED, setup.status.value)
        val retry = setup.begin(check = true)
        setup.started(retry)
        setup.denied(check)
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
    }

    @Test fun turningTheServiceOffInvalidatesPendingSetupAndLateResults() {
        val setup = MonitorSetupState()
        val request = setup.begin()
        setup.denied(request)
        val check = setup.begin(check = true)
        setup.clear(check)
        assertFalse(setup.active(request))
        setup.denied(request)
        setup.checkFailed(check)
        setup.show()
        assertEquals(MonitorSetup.CLEAR, setup.status.value)
    }

    @Test fun rootAllowsOnlyTheMonitorUidAndVerifiesAccessBeforeRetrying() = runTest {
        val shell = HostShell(intercept = { "exit 0" })
        var attempts = 0
        val modes = ArrayDeque(listOf(AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ALLOWED))
        val setup = MonitorSetupState()
        setup.start(setup.begin(), false, { reply ->
            if (++attempts > 1) assertTrue(modes.isEmpty())
            reply(MonitorStartIpc.ACCESS_DENIED)
        }) {
            SpecialUseAccess.recover(shell, 1_010_123, { modes.removeFirst() }, { true })
        }
        assertEquals(2, attempts)
        assertEquals(MonitorSetup.NEEDED, setup.status.value)
        assertEquals(listOf("cmd appops set 1010123 FOREGROUND_SERVICE_SPECIAL_USE allow"), shell.log)

        // A second request that raced the first one can retry without another write.
        assertTrue(SpecialUseAccess.recover(shell, 1_010_123, { AppOpsManager.MODE_ALLOWED }, { true }))
        assertEquals(1, shell.log.size)
    }

    @Test fun rootRecoverySkipsUnavailableAccessAndDisabledMonitors() = runTest {
        val shell = HostShell(root = false, intercept = { "exit 0" })
        val denied = { AppOpsManager.MODE_ERRORED }
        assertFalse(SpecialUseAccess.recover(shell, 10123, denied, { true }))
        shell.grant()
        assertFalse(SpecialUseAccess.recover(shell, 10123, denied, { false }))
        assertFalse(SpecialUseAccess.recover(shell, 10123, { null }, { true }))
        assertTrue(shell.log.isEmpty())
        assertFalse(SpecialUseAccess.recover(shell, 10123, denied, { true }))
        assertEquals(1, shell.log.size)
    }

    @Test fun failedRepairOrDisablingDuringTheWriteCannotRestartTheMonitor() = runTest {
        val failed = HostShell(intercept = { "exit 1" })
        val deniedThenAllowed = { shell: HostShell ->
            if (shell.log.isEmpty()) AppOpsManager.MODE_DEFAULT else AppOpsManager.MODE_ALLOWED
        }
        assertFalse(SpecialUseAccess.recover(failed, 10123, { deniedThenAllowed(failed) }, { true }))
        assertEquals(1, failed.log.size)

        var enabled = true
        val disabled = HostShell(intercept = { enabled = false; "exit 0" })
        assertFalse(SpecialUseAccess.recover(disabled, 10123, { deniedThenAllowed(disabled) }, { enabled }))
        assertFalse(enabled)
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
