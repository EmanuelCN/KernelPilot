package io.github.kernelpilot.monitor

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings.Global
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.LibsuPrivileged
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.launcherIconAccent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** Live battery reading from the sticky broadcast and BatteryManager (no root needed). */
data class BatteryNow(
    val level: Float, val status: Int, val plugged: Int, val tempC: Float?, val voltageMv: Int?,
    /** Positive while charging, negative while discharging, in µA. */
    val currentUa: Int?,
) {
    val currentMa get() = currentUa?.div(1000)
    val watts: Double? get() = voltageMv?.takeIf { it > 0 }?.let { mv ->
        currentUa?.let { ua -> mv * ua.toDouble() / 1_000_000_000 }
    }
    internal val notificationWatts: Double? get() = watts?.takeIf {
        when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> it >= 0
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> it <= 0
            BatteryManager.BATTERY_STATUS_FULL -> false
            else -> !powered && it <= 0
        }
    }?.let(::abs)
    val charging get() = status == BatteryManager.BATTERY_STATUS_CHARGING
    val full get() = status == BatteryManager.BATTERY_STATUS_FULL
    val powered get() = plugged > 0 || charging || full

    internal fun discharging(powered: Boolean = this.powered): Boolean? = when (status) {
        BatteryManager.BATTERY_STATUS_DISCHARGING -> true
        BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> false
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> if (!powered) true else currentUa?.let { it < 0 }
        else -> if (powered) null else true
    }
}

object BatteryReader {
    fun batteryIntent(ctx: Context): Intent? = ContextCompat.registerReceiver(ctx, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        ContextCompat.RECEIVER_NOT_EXPORTED)

    internal fun normalizedStatus(status: Int, plugged: Int): Int = when {
        // The two broadcast fields can disagree on vendor ROMs. An explicitly
        // disconnected device cannot charge, regardless of the current's polarity.
        plugged == 0 && (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) ->
            BatteryManager.BATTERY_STATUS_DISCHARGING
        else -> status
    }

    internal fun currentUa(raw: Int?, status: Int, plugged: Int): Int? {
        val current = raw?.takeUnless { it == Int.MIN_VALUE } ?: return null
        return when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING ->
                // Some gauges report charge current as negative. Use the magnitude once
                // both a power source and active charging have been reported.
                if (plugged > 0) abs(current) else current.takeIf { it >= 0 }
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> {
                // Some fuel gauges report a positive discharge current. While unplugged,
                // the battery status establishes direction and the gauge supplies magnitude.
                if (plugged == 0) -abs(current) else current.takeIf { it <= 0 }
            }
            else -> null
        }
    }

    internal fun voltageMv(raw: Int): Int? = when (raw) {
        in 2_000..20_000 -> raw
        in 2_000_000..20_000_000 -> raw / 1000 // Some vendor broadcasts pass through sysfs microvolts.
        else -> null
    }

    internal fun state(sticky: Intent): BatteryNow? {
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (scale <= 0 || level !in 0..scale) return null
        val plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        val status = normalizedStatus(sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN), plugged)
        val temp = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { it / 10f }
        return BatteryNow(level * 100f / scale, status, plugged, temp,
            voltageMv(sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)), null)
    }

    /** BATTERY_PROPERTY_CURRENT_NOW as the HAL reports it; the unit is not trusted (see [CurrentScale]). */
    internal fun rawCurrent(ctx: Context): Int? = try {
        ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeUnless { it == Int.MIN_VALUE }
    } catch (e: RuntimeException) {
        Log.w("BatteryMonitor", "Battery current is temporarily unavailable", e)
        null
    }

    /** Signed battery current in µA in the gauge's charge units, normalized by [CurrentScale]. */
    internal fun readCurrent(ctx: Context, battery: BatteryNow): Int? {
        val raw = rawCurrent(ctx) ?: return null
        val factor = CurrentScale.learned(ctx) ?: CurrentScale.provisional(raw, battery.status, battery.plugged)
        return currentUa(CurrentScale.apply(raw, factor), battery.status, battery.plugged)
    }

    /** Fuel-gauge charge counter in µAh, or null where the gauge does not report one. */
    internal fun chargeCounterUah(ctx: Context): Long? = try {
        ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            ?.takeIf { it > 0 && it != Int.MIN_VALUE }?.toLong()
    } catch (e: RuntimeException) {
        null
    }

    fun read(ctx: Context, sticky: Intent? = null, includeCurrent: Boolean = true): BatteryNow? {
        val battery = state(sticky ?: batteryIntent(ctx) ?: return null) ?: return null
        val current = if (includeCurrent) readCurrent(ctx, battery) else null
        return battery.copy(plugged = battery.plugged.coerceAtLeast(0), currentUa = current)
    }
}

internal data class BatteryCurrentSample(val battery: BatteryNow, val readStartedAt: Long, val currentUa: Int) {
    fun currentFor(state: BatteryNow, now: Long): Int? =
        currentUa.takeIf {
            now - readStartedAt in 0..15_000L && state.status == battery.status && state.plugged == battery.plugged
        }

    companion object {
        fun afterRead(previous: BatteryCurrentSample?, battery: BatteryNow, startedAt: Long, currentUa: Int?): BatteryCurrentSample? {
            if (currentUa != null) return BatteryCurrentSample(battery, startedAt, currentUa)
            // Keep a recent reading through a missed sample without extending its lifetime.
            return previous?.takeIf { it.currentFor(battery, startedAt) != null }
        }
    }
}

internal const val ACTION_RESET_BATTERY_STATS = "io.github.kernelpilot.action.RESET_BATTERY_STATS"

/** Service-owned wakeups. Screen and power boundaries stay ordered, refresh hints coalesce. */
internal class BatteryMonitorEvents {
    private val boundaries = Channel<String>(Channel.UNLIMITED)
    private val refresh = Channel<Unit>(Channel.CONFLATED)

    fun offer(action: String?) {
        when (action) {
            Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF,
            Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED,
            ACTION_RESET_BATTERY_STATS -> boundaries.trySend(action)
            else -> refresh.trySend(Unit)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun next(intervalMs: Long): String? = select {
        boundaries.onReceive { it }
        refresh.onReceive { null }
        onTimeout(intervalMs) { null }
    }

    companion object {
        fun intervalMs(interactive: Boolean) = if (interactive) 5_000L else BatteryTracker.PERSIST_MS
    }
}

internal data class MonitorNotificationContent(
    val title: String,
    val expandedTitle: String? = null,
    val body: String? = null,
    val iconLevel: Int? = null,
) {
    fun shouldPublish(previous: MonitorNotificationContent?, screenOn: Boolean): Boolean =
        screenOn || this != previous
}

internal fun monitorScreenOn(displayState: Int?, isInteractive: () -> Boolean): Boolean = when (displayState) {
    Display.STATE_ON, Display.STATE_VR -> true
    Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND, Display.STATE_ON_SUSPEND -> false
    else -> isInteractive()
}

internal class MonitorScreenState {
    private class Reading(val interactive: Boolean)
    private val reading = AtomicReference(Reading(interactive = true))

    val interactive: Boolean get() = reading.get().interactive

    fun onScreenEvent(interactive: Boolean) {
        reading.set(Reading(interactive))
    }

    fun refresh(query: () -> Boolean): Boolean {
        val before = reading.get()
        val interactive = query()
        // A broadcast received while the system call was in progress takes precedence.
        return before.interactive != interactive && reading.compareAndSet(before, Reading(interactive))
    }
}

internal suspend fun <T> monitorAttempt(onError: (Exception) -> Unit, run: suspend () -> T): T? = try {
    run()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    onError(e)
    null
}

/** Pure accounting of a battery session, unit-tested separately from the service. */
object BatteryAccounting {
    fun checkpoint(s: BatterySession, nowElapsed: Long, nowUptime: Long, level: Float, screenOn: Boolean,
        powered: Boolean, discharging: Boolean? = !powered): BatterySession {
        val next = s.copy(startElapsed = if (s.startElapsed == 0L) nowElapsed else s.startElapsed,
            screenOnMs = s.screenOnDrainMs, screenOffMs = s.screenOffDrainMs, deepSleepMs = s.dischargeDeepSleepMs,
            lastElapsed = nowElapsed, lastUptime = nowUptime, lastLevel = level,
            lastScreenOn = screenOn, lastPowered = powered, lastDischarging = discharging)
        if (s.lastElapsed == 0L || nowElapsed < s.lastElapsed || s.lastDischarging != true ||
            discharging != true || s.lastPowered != powered || s.lastLevel < 0) return next
        val dt = nowElapsed - s.lastElapsed
        val awake = (nowUptime - s.lastUptime).coerceIn(0, dt)
        val drop = (s.lastLevel - level).coerceAtLeast(0f)
        return if (s.lastScreenOn) {
            val duration = next.screenOnMs + dt
            next.copy(screenOnMs = duration, screenOnDrainMs = duration, screenOnDrain = s.screenOnDrain + drop)
        } else {
            val duration = next.screenOffMs + dt
            next.copy(screenOffMs = duration, screenOffDrainMs = duration,
                screenOffDrain = s.screenOffDrain + drop, deepSleepMs = next.deepSleepMs + (dt - awake))
        }
    }

    fun perHour(drain: Float, ms: Long): Float? = if (ms < 60_000) null else drain / (ms / 3_600_000f)

    fun reset(nowElapsed: Long, nowUptime: Long, level: Float?, screenOn: Boolean, boot: Int,
        powered: Boolean?, discharging: Boolean?) =
        BatterySession(startElapsed = nowElapsed, startWall = System.currentTimeMillis(), lastElapsed = nowElapsed, lastUptime = nowUptime,
            lastLevel = level ?: -1f, lastScreenOn = screenOn, lastPowered = powered, bootCount = boot, lastDischarging = discharging)
}

/**
 * Battery session bookkeeping. Accounting happens on every tick in memory; the file is written
 * only at meaningful boundaries (screen or power state change, reset, stop) and at most once a
 * minute otherwise, so a 5 s temperature notification never turns into a 5 s fsync.
 */
class BatteryTracker(
    private val store: JsonStore<BatterySession>,
    private val clock: () -> Pair<Long, Long>,
) {
    internal var requestSave: suspend () -> Unit = store::flush
    private var lastPersist = Long.MIN_VALUE / 2
    private var tracking = false

    /** Does nothing unless the battery monitor is on: the temperature notification alone keeps no session. */
    suspend fun onTick(batteryEnabled: Boolean, level: Float, screenOn: Boolean, charging: Boolean,
        boundary: Boolean = false, discharging: Boolean? = !charging) {
        if (!batteryEnabled) {
            tracking = false
            return
        }
        val (elapsed, uptime) = clock()
        val persist = boundary || elapsed - lastPersist >= PERSIST_MS
        store.update(persist = false) {
            val baseline = if (tracking) it else it.copy(lastElapsed = 0)
            BatteryAccounting.checkpoint(baseline, elapsed, uptime, level, screenOn, powered = charging, discharging = discharging)
        }
        tracking = true
        if (persist) {
            requestSave()
            lastPersist = elapsed
        }
    }

    suspend fun reset(level: Float?, screenOn: Boolean, boot: Int, powered: Boolean?, discharging: Boolean? = powered?.not()) {
        val (elapsed, uptime) = clock()
        store.update(persist = false) { BatteryAccounting.reset(elapsed, uptime, level, screenOn, boot, powered, discharging) }
        requestSave()
        tracking = level != null
        lastPersist = elapsed
    }

    suspend fun flush() = store.flush()

    companion object { const val PERSIST_MS = 60_000L }
}

/**
 * Foreground service behind the battery monitor and the CPU temperature notification.
 * It only runs when one of those features is enabled.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { Settings(this) }
    private val batterySession by lazy { sessionStore(this) }
    private val sessionMessenger by lazy { BatterySessionIpc.responder { batterySession.value } }
    private val temperatureRoot by lazy { LibsuPrivileged() }
    private val temperatureReader by lazy { CpuTemperatureReader(KernelIo(temperatureRoot)) }
    private val events = BatteryMonitorEvents()
    private val sampleCpu = MutableStateFlow(false)
    private val stickyBattery = AtomicReference<Intent?>()
    private val batteryReads = Channel<Unit>(Channel.CONFLATED)
    private val screenReads = Channel<Unit>(Channel.CONFLATED)
    private val screenState = MonitorScreenState()
    private val notifications = Channel<Boolean>(Channel.CONFLATED)
    private val saves = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var lastCurrent: BatteryCurrentSample? = null
    @Volatile private var notificationPower: BatteryNotificationPower? = null
    private val activeFlags = MutableStateFlow<Flags?>(null)
    @Volatile private var pollStartedAt: Long? = null
    @Volatile private var pollCompletedAt: Long? = null
    @Volatile private var screenReadStartedAt: Long? = null
    @Volatile private var lastDisplayState: Int? = null
    @Volatile private var sensorStartedAt: Long? = null
    @Volatile private var notificationQueuedAt: Long? = null
    @Volatile private var publishStartedAt: Long? = null
    @Volatile private var notificationSubmittedAt: Long? = null
    private var lastPoll: Long? = null
    private var lastHeartbeat = 0L
    @Volatile private var cpuTemperature: Pair<Long, Float>? = null
    private var wasInteractive: Boolean? = null
    private var offPeriodStart: Pair<Long, Float>? = null
    private var levelIcon: Pair<Int, IconCompat>? = null
    private var batteryEnabled = false
    private var powerEvent: Pair<Boolean, Long>? = null
    private val history by lazy { BatteryHistoryStore(File(filesDir, BatteryHistoryStore.FILE)) }
    /** The next history point starts a new segment: nothing is known about the time before it. */
    @Volatile private var historyStart = true
    @Volatile private var chargeUah: Long? = null
    private val calibrator = CurrentCalibrator()
    private val statsReader by lazy { BatteryUsage(temperatureRoot, adb = { BatteryStatsAccess.adbGranted(this) }) }
    private val snapshots by lazy { StatsSnapshotStore(File(filesDir, StatsSnapshotStore.FILE)) }
    private val snapshotRequests = Channel<Unit>(Channel.CONFLATED)
    private var lastSnapshot: Long? = null
    private val tracker by lazy {
        BatteryTracker(batterySession) { SystemClock.elapsedRealtime() to SystemClock.uptimeMillis() }.apply {
            requestSave = { saves.trySend(Unit) }
        }
    }
    private val openApp by lazy { Channels.openApp(this) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_ON -> screenState.onScreenEvent(true)
                Intent.ACTION_SCREEN_OFF -> screenState.onScreenEvent(false)
            }
            if (i.action == Intent.ACTION_BATTERY_CHANGED) {
                val previous = stickyBattery.getAndSet(i)
                // Ordinary level and voltage changes are picked up on the next tick.
                if (previous != null && previous.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ==
                    i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) && previous.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ==
                    i.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) return
            }
            events.offer(i.action)
        }
    }

    override fun onBind(intent: Intent?): IBinder = sessionMessenger.binder

    override fun onCreate() {
        super.onCreate()
        Channels.ensure(this)
        startFg(buildNotification(MonitorNotificationContent(getString(R.string.app_name))))
        Log.i(TAG, "Foreground monitor started")
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        // Polling also reconciles state if a ROM delays delivery of a registered broadcast.
        monitorRegistration(f)
        scope.launch {
            var action: String? = null
            while (isActive) {
                val started = SystemClock.elapsedRealtime()
                pollStartedAt = started
                attempt("sample") { tick(action, started) }
                pollCompletedAt = SystemClock.elapsedRealtime()
                val interval = BatteryMonitorEvents.intervalMs(wasInteractive != false)
                action = events.next((interval - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(250L))
            }
        }
        scope.launch {
            settings.observe { prefs ->
                fun <T> value(pref: Pref<T>) = prefs[pref.key] ?: pref.default
                Flags(value(Settings.batteryService), value(Settings.tempNotification), value(Settings.batteryIcon),
                    value(Settings.chargingWatts), value(Settings.fahrenheit), value(Settings.batteryFahrenheit),
                    value(Settings.resetOnReboot), value(Settings.resetOnPlug), value(Settings.resetAtLevelEnabled),
                    value(Settings.resetLevel), value(Settings.idleDrainAlert), value(Settings.idleDrainThreshold))
            }.distinctUntilChanged().collect {
                if (!it.battery) lastCurrent = null
                activeFlags.value = it
                events.offer(null)
            }
        }
        scope.launch(Dispatchers.IO) {
            for (request in screenReads) {
                screenReadStartedAt = SystemClock.elapsedRealtime()
                try {
                    attempt("reconcile screen state") {
                        if (screenState.refresh(::readScreenState)) events.offer(null)
                    }
                } finally {
                    screenReadStartedAt = null
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            // Only one Binder read at a time. A stuck Health HAL cannot hold up the session clock.
            val cache by lazy { getSharedPreferences("battery_notification_power", MODE_PRIVATE) }
            val boot by lazy { bootCount() }
            var restorePending = true
            var persisted: BatteryNotificationPower? = null
            for (request in batteryReads) {
                if (activeFlags.value?.battery != true) continue
                val started = SystemClock.elapsedRealtime()
                sensorStartedAt = started
                try {
                    if (restorePending) {
                        restorePending = false
                        persisted = attempt("restore battery notification power") {
                            BatteryNotificationPower.restore(cache, boot, started)
                        }
                        notificationPower = persisted
                        if (persisted != null) queueNotification(heartbeat = false)
                    }
                    attempt("refresh battery readings") {
                        val previous = stickyBattery.get()
                        BatteryReader.batteryIntent(this@MonitorService)?.let { stickyBattery.compareAndSet(previous, it) }
                        val state = stickyBattery.get()?.let(BatteryReader::state) ?: return@attempt
                        val raw = BatteryReader.rawCurrent(this@MonitorService)
                        val counter = BatteryReader.chargeCounterUah(this@MonitorService)
                        // The same samples teach the current's unit from the gauge's own charge counter.
                        calibrator.offer(started, raw, counter, state.status, state.plugged)?.let { factor ->
                            if (CurrentScale.learned(this@MonitorService) != factor) {
                                Log.i(TAG, "Battery current scale learned from the charge counter: x$factor")
                                CurrentScale.save(this@MonitorService, factor)
                            }
                        }
                        val current = raw?.let {
                            val factor = CurrentScale.learned(this@MonitorService) ?: CurrentScale.provisional(it, state.status, state.plugged)
                            BatteryReader.currentUa(CurrentScale.apply(it, factor), state.status, state.plugged)
                        }
                        lastCurrent = BatteryCurrentSample.afterRead(lastCurrent, state, started, current)
                        chargeUah = counter
                        val power = current?.let {
                            BatteryNotificationPower(state.status, state.plugged, it, state.voltageMv, started)
                        }
                        if (power != null) notificationPower = power
                        queueNotification(heartbeat = false)
                        if (power != null && boot >= 0 && power.shouldPersist(persisted)) {
                            power.persist(cache, boot)
                            persisted = power
                        }
                    }
                } finally {
                    sensorStartedAt = null
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            val manager = getSystemService(NotificationManager::class.java)
            var lastReport = 0L
            var lastPublished: MonitorNotificationContent? = null
            var lastAccent: Accent? = null
            notifications.receiveAsFlow().combine(launcherIconAccent) { heartbeat, accent -> heartbeat to accent }
                .collect { (heartbeat, accent) ->
                val active = activeFlags.value ?: return@collect
                if (!active.battery && !active.temp) return@collect
                val screenOn = screenState.interactive
                val now = SystemClock.elapsedRealtime()
                val battery = if (active.battery) stickyBattery.get()?.let(BatteryReader::state)?.let {
                    notificationPower?.applyTo(it, now) ?: it
                } else null
                val cpu = if (active.temp && screenOn) cpuTemperature?.takeIf { now - it.first <= 15_000L }?.second else null
                val content = notificationContent(battery, cpu, active)
                if (accent == lastAccent && !content.shouldPublish(lastPublished, heartbeat && screenOn)) return@collect
                val started = SystemClock.elapsedRealtime()
                publishStartedAt = started
                try {
                    attempt("publish notification") {
                        manager.notify(NOTIF_ID, buildNotification(content, accent))
                        lastPublished = content
                        lastAccent = accent
                        val submitted = SystemClock.elapsedRealtime()
                        notificationSubmittedAt = submitted
                        if (lastReport == 0L || submitted - lastReport >= DIAGNOSTIC_INTERVAL_MS) {
                            Log.i(TAG, "Notification submitted at uptime=${SystemClock.uptimeMillis()}ms")
                            lastReport = submitted
                        }
                    }
                } finally {
                    publishStartedAt = null
                }
            }
        }
        scope.launch {
            for (request in saves) attempt("save battery stats") {
                tracker.flush()
                withContext(Dispatchers.IO) { history.flush() }
            }
        }
        scope.launch(Dispatchers.IO) {
            // Cumulative attribution counters for interval deltas: hourly and at charge boundaries,
            // never per tick. Root is preferred; an ADB DUMP grant is the unrooted path.
            for (request in snapshotRequests) attempt("snapshot battery statistics") {
                val load = statsReader.get(maxAgeMs = 0)
                if (load is BatteryUsage.Load.Ok) {
                    snapshots.append(StatsSnapshot.of(load.result, System.currentTimeMillis(), SystemClock.elapsedRealtime(), bootCount()))
                }
            }
        }
        scope.launch {
            sampleCpu.collectLatest { enabled ->
                cpuTemperature = null
                if (!enabled) return@collectLatest
                var hadRoot = temperatureRoot.isRoot
                while (isActive) {
                    val cpu = attempt("sample CPU temperature") {
                        if (temperatureRoot.ensure() != hadRoot) {
                            hadRoot = temperatureRoot.isRoot
                            temperatureReader.invalidate()
                        }
                        temperatureReader.read()
                    }
                    val first = cpuTemperature == null
                    cpuTemperature = cpu?.let { SystemClock.elapsedRealtime() to it }
                    if (first && cpu != null) events.offer(null)
                    delay(BatteryMonitorEvents.intervalMs(true))
                }
            }
        }
    }

    private fun readScreenState(): Boolean {
        val displayState = try {
            getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)?.state
        } catch (_: RuntimeException) {
            null
        }
        lastDisplayState = displayState
        // The physical display controls screen-time accounting and the refresh interval.
        return monitorScreenOn(displayState) { getSystemService(PowerManager::class.java).isInteractive }
    }

    private fun monitorRegistration(filter: IntentFilter) {
        try {
            val sticky = ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            stickyBattery.compareAndSet(null, sticky)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not register battery monitor broadcasts", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scope.launch {
            attempt("check service start") {
                if (!anyEnabled(settings)) {
                    stopSelfResult(startId)
                } else {
                    if (settings.get(Settings.tempNotification)) {
                        scope.launch { attempt("refresh CPU monitor access") { temperatureRoot.onForeground() } }
                    }
                    // A foreground start from Settings can arrive before the first preferences read.
                    if (intent?.action == ACTION_RESET_BATTERY_STATS) activeFlags.filterNotNull().first()
                    events.offer(intent?.action)
                }
            }
        }
        return START_STICKY
    }

    private fun startFg(n: android.app.Notification) {
        ServiceCompat.startForeground(this, NOTIF_ID, n, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }

    private suspend fun <T> attempt(operation: String, run: suspend () -> T): T? =
        monitorAttempt({ Log.w(TAG, "Could not $operation", it) }, run)

    private fun bootCount() = runCatching { Global.getInt(contentResolver, Global.BOOT_COUNT) }.getOrDefault(-1)

    private suspend fun account(b: BatteryNow, interactive: Boolean, action: String?, boundary: Boolean, flags: Flags) {
        val s = batterySession.value
        val connected = when (action) {
            Intent.ACTION_POWER_CONNECTED -> true
            Intent.ACTION_POWER_DISCONNECTED -> false
            else -> null
        }
        val elapsed = SystemClock.elapsedRealtime()
        if (connected != null) powerEvent = connected to elapsed
        // The sticky status and the separate power broadcast can arrive in either order.
        val pending = powerEvent?.takeIf { it.first != b.powered && elapsed - it.second < 5_000L }
        powerEvent = pending
        val powered = pending?.first ?: b.powered
        val discharging = b.discharging(powered)
        val boot = if (!batteryEnabled) bootCount() else s.bootCount
        val levelReset = (b.charging || b.full) && s.screenOnDrainMs + s.screenOffDrainMs > 60_000 &&
            flags.resetAtLevel && b.level >= flags.resetLevel
        val bootReset = !batteryEnabled && s.bootCount != boot && flags.resetOnReboot
        val plugReset = powered && (s.lastPowered == false || connected == true && s.lastPowered == null) &&
            flags.resetOnPlug
        if (s.startElapsed == 0L || bootReset || plugReset || levelReset) {
            tracker.reset(b.level, interactive, boot, powered, discharging)
        } else {
            if (s.bootCount != boot) {
                batterySession.update(persist = false) { it.copy(bootCount = boot) }
                saves.trySend(Unit)
            }
            tracker.onTick(true, b.level, interactive, powered, boundary || s.lastPowered != powered, discharging)
        }
        val sample = BatterySample(System.currentTimeMillis(), elapsed, SystemClock.uptimeMillis(), boot, b.level, interactive,
            powered, b.charging, chargeUah, b.currentMa, b.voltageMv, b.tempC, segmentStart = historyStart)
        if (history.offer(sample)) historyStart = false
        val since = lastSnapshot?.let { elapsed - it }
        if (since == null || since >= SNAPSHOT_MS || (connected != null && since >= SNAPSHOT_MIN_MS)) {
            lastSnapshot = elapsed
            snapshotRequests.trySend(Unit)
        }
        batteryEnabled = true
    }

    private fun checkIdleDrain(b: BatteryNow, flags: Flags) {
        val (start, level) = offPeriodStart ?: return
        offPeriodStart = null
        if (!flags.idleAlert) return
        val dt = SystemClock.elapsedRealtime() - start
        if (dt < 30 * 60_000L || b.powered) return
        val rate = BatteryAccounting.perHour(level - b.level, dt) ?: return
        if (rate > flags.idleThreshold) {
            val n = Channels.notification(this, Channels.ALERTS)
                .setContentTitle(getString(R.string.idle_drain_alert_title))
                .setContentText(getString(R.string.idle_drain_alert_text, String.format(Locale.US, "%.2f", rate), Format.duration(dt)))
                .setContentIntent(openApp).setAutoCancel(true).build()
            scope.launch(Dispatchers.IO) {
                attempt("publish idle drain alert") { getSystemService(NotificationManager::class.java).notify(ALERT_ID, n) }
            }
        }
    }

    private suspend fun tick(action: String?, now: Long) {
        val active = activeFlags.value ?: return
        val interactive = screenState.interactive
        screenReads.trySend(Unit)
        val screenChanged = wasInteractive != interactive
        wasInteractive = interactive
        sampleCpu.value = active.temp && interactive
        if (!active.battery && batteryEnabled) {
            batteryEnabled = false
            historyStart = true
            offPeriodStart = null
            powerEvent = null
            tracker.onTick(false, 0f, interactive, false)
        }
        if (!active.battery && !active.temp) return
        val battery = if (active.battery) {
            val sample = lastCurrent
            val state = stickyBattery.get()?.let(BatteryReader::state)
            val current = state?.let { sample?.currentFor(it, SystemClock.elapsedRealtime()) }
            batteryReads.trySend(Unit)
            state?.copy(currentUa = current)
        } else null
        val gap = lastPoll?.let { now - it }
        if (lastHeartbeat == 0L || now - lastHeartbeat >= DIAGNOSTIC_INTERVAL_MS) {
            val progress = batterySession.value.screenOnDrainMs
            Log.i(TAG, "Poll uptime=${SystemClock.uptimeMillis()}ms gapMs=$gap screenOn=$interactive " +
                "battery=${battery != null} current=${battery?.currentUa != null} screenOnStats=${progress}ms " +
                "sensorBusyMs=${sensorStartedAt?.let { SystemClock.elapsedRealtime() - it }} " +
                "publishBusyMs=${publishStartedAt?.let { SystemClock.elapsedRealtime() - it }}")
            lastHeartbeat = now
        } else if (interactive && !screenChanged && gap != null && gap >= 15_000L) {
            Log.w(TAG, "Interactive monitor poll resumed after ${gap}ms")
        }
        lastPoll = now
        if (active.battery && action == ACTION_RESET_BATTERY_STATS) {
            attempt("reset battery stats") {
                tracker.reset(battery?.level, interactive, bootCount(), battery?.powered, battery?.discharging())
                batteryEnabled = true
                offPeriodStart = battery?.takeIf { !interactive && !it.powered }
                    ?.let { batterySession.value.startElapsed to it.level }
            }
        } else if (battery != null) {
            if (action == Intent.ACTION_POWER_CONNECTED || battery.powered) offPeriodStart = null
            if (screenChanged) {
                if (interactive) attempt("check idle drain") { checkIdleDrain(battery, active) }
                else if (!battery.powered) offPeriodStart = SystemClock.elapsedRealtime() to battery.level
            }
            attempt("account for battery use") { account(battery, interactive, action, screenChanged || action != null, active) }
        }
        queueNotification(heartbeat = true)
    }

    private fun queueNotification(heartbeat: Boolean) {
        notificationQueuedAt = SystemClock.elapsedRealtime()
        notifications.trySend(heartbeat)
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        fun age(since: Long?): String = since?.let { (SystemClock.elapsedRealtime() - it).toString() } ?: "-"
        val flags = activeFlags.value
        writer.println("BatteryMonitor screenOn=${screenState.interactive} displayState=$lastDisplayState batteryEnabled=${flags?.battery} " +
            "pollStartedAgoMs=${age(pollStartedAt)} pollCompletedAgoMs=${age(pollCompletedAt)}")
        writer.println("BatteryMonitor screenReadInFlightMs=${age(screenReadStartedAt)} sensorReadInFlightMs=${age(sensorStartedAt)} " +
            "notificationQueuedAgoMs=${age(notificationQueuedAt)} publishInFlightMs=${age(publishStartedAt)} " +
            "notificationSubmittedAgoMs=${age(notificationSubmittedAt)}")
    }

    private data class Flags(
        val battery: Boolean, val temp: Boolean, val icon: Boolean, val watts: Boolean, val fahr: Boolean, val batteryFahr: Boolean,
        val resetOnReboot: Boolean, val resetOnPlug: Boolean, val resetAtLevel: Boolean, val resetLevel: Int,
        val idleAlert: Boolean, val idleThreshold: Float,
    )

    private fun notificationContent(b: BatteryNow?, cpuTemp: Float?, f: Flags): MonitorNotificationContent {
        val s = batterySession.value
        val bf = f.batteryFahr; val fahr = f.fahr
        if (f.battery && b != null) {
            val ma = b.currentMa?.let(::abs)
            val watts = b.notificationWatts?.takeIf { f.watts }?.let { String.format(Locale.US, "%.1f", it) }
            fun status(expanded: Boolean) = when {
                b.full -> getString(R.string.battery_status_full)
                b.status == BatteryManager.BATTERY_STATUS_NOT_CHARGING && (ma == null || ma == 0) ->
                    getString(R.string.battery_status_not_charging)
                b.status == BatteryManager.BATTERY_STATUS_UNKNOWN -> getString(R.string.battery_status_unknown)
                ma == null -> getString(if (b.charging) R.string.charging else R.string.discharging)
                expanded && watts != null -> getString(
                    if (b.charging) R.string.charging_ma_w else R.string.discharging_ma_w, ma, watts,
                )
                expanded -> getString(if (b.charging) R.string.charging_ma else R.string.discharging_ma, ma)
                watts != null -> getString(
                    if (b.charging) R.string.battery_notification_power_in else R.string.battery_notification_power_out,
                    watts, ma,
                )
                else -> getString(
                    if (b.charging) R.string.battery_notification_current_in else R.string.battery_notification_current_out, ma,
                )
            }
            val prefix = "${b.level.toInt()}% · ${Format.temperature(b.tempC, bf)} · "
            val suffix = cpuTemp?.let { " · CPU ${Format.temperature(it, fahr)}" }.orEmpty()
            val active = BatteryAccounting.perHour(s.screenOnDrain, s.screenOnDrainMs)
            val idle = BatteryAccounting.perHour(s.screenOffDrain, s.screenOffDrainMs)
            val screenOff = s.screenOffDrainMs
            val deepSleep = s.dischargeDeepSleepMs
            val text = getString(R.string.battery_notif_body,
                active?.let { String.format(Locale.US, "%.2f", it) } ?: "—", idle?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                Format.duration(s.screenOnDrainMs), Format.percent(s.screenOnDrain),
                Format.duration(screenOff), Format.percent(s.screenOffDrain),
                Format.duration(deepSleep), percentOf(deepSleep, screenOff),
                Format.duration(screenOff - deepSleep), percentOf(screenOff - deepSleep, screenOff))
            return MonitorNotificationContent(
                title = "$prefix${status(expanded = false)}$suffix",
                expandedTitle = "$prefix${status(expanded = true)}$suffix",
                body = text,
                iconLevel = b.level.toInt().takeIf { f.icon },
            )
        }
        val title = if (f.temp) getString(R.string.cpu_temperature_value, Format.temperature(cpuTemp, fahr))
        else getString(R.string.battery_status_unknown)
        return MonitorNotificationContent(title)
    }

    private fun buildNotification(content: MonitorNotificationContent, accent: Accent = launcherIconAccent.value): Notification {
        val builder = Channels.notification(this, Channels.MONITOR, accent).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(openApp).setContentTitle(content.title)
        content.body?.let { text ->
            builder.setContentText(text.lineSequence().first())
                .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(content.expandedTitle).bigText(text))
        }
        content.iconLevel?.let { level ->
            val icon = levelIcon?.takeIf { it.first == level }?.second
                ?: IconCompat.createWithBitmap(levelBitmap(level)).also { levelIcon = level to it }
            builder.setSmallIcon(icon)
        }
        return builder.build()
    }

    private fun percentOf(part: Long, whole: Long) = if (whole <= 0) "—" else String.format(Locale.US, "%.2f%%", part * 100.0 / whole)

    private fun levelBitmap(level: Int): Bitmap {
        val size = (24 * resources.displayMetrics.density).toInt()
        val bmp = createBitmap(size, size)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
            textSize = size * if (level >= 100) 0.55f else 0.75f
        }
        Canvas(bmp).drawText(level.toString(), size / 2f, size / 2f - (p.descent() + p.ascent()) / 2, p)
        return bmp
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        Log.i(TAG, "Foreground monitor stopped")
        scope.cancel()
        lifecycleScope.launch {
            monitorAttempt({ Log.w(TAG, "Could not flush battery accounting", it) }) {
                tracker.flush()
                history.flush()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BatteryMonitor"
        private const val DIAGNOSTIC_INTERVAL_MS = 60_000L
        private const val SNAPSHOT_MS = 60 * 60_000L
        private const val SNAPSHOT_MIN_MS = 10 * 60_000L
        const val NOTIF_ID = 20
        const val ALERT_ID = 21
        internal const val PROCESS_SUFFIX = ":battery_monitor"
        private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var session: JsonStore<BatterySession>? = null

        private fun sessionStore(ctx: Context): JsonStore<BatterySession> = synchronized(this) {
            session ?: JsonStore(File(ctx.filesDir, BatterySessionIpc.SESSION_FILE), BatterySession.serializer(), BatterySession())
                .also { session = it }
        }

        private suspend fun anyEnabled(settings: Settings): Boolean =
            settings.observe { prefs ->
                val battery = prefs[Settings.batteryService.key] ?: Settings.batteryService.default
                val temperature = prefs[Settings.tempNotification.key] ?: Settings.tempNotification.default
                battery || temperature
            }.first()

        internal suspend fun updateStart(ctx: Context) {
            val app = ctx.applicationContext
            monitorAttempt({ Log.w(TAG, "Could not start or stop the battery monitor", it) }) {
                val i = Intent(app, MonitorService::class.java)
                if (anyEnabled(Settings(app))) ContextCompat.startForegroundService(app, i) else app.stopService(i)
            }
        }

        internal fun requestBatteryStatsReset(ctx: Context) {
            val reset = Intent(ctx, MonitorService::class.java).setAction(ACTION_RESET_BATTERY_STATS)
            ContextCompat.startForegroundService(ctx, reset)
        }

        fun startIfEnabled(ctx: Context) {
            val app = ctx.applicationContext
            lifecycleScope.launch { updateStart(app) }
        }
    }
}

