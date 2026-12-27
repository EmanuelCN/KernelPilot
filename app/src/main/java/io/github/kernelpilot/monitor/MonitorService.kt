package io.github.kernelpilot.monitor

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.app.ServiceStartNotAllowedException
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
import android.os.BadParcelableException
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.provider.Settings.Global
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.core.SpecialUseAccess
import io.github.kernelpilot.core.io.KernelIo
import io.github.kernelpilot.core.parse.Format
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.LibsuPrivileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.BatterySession
import io.github.kernelpilot.data.JsonStore
import io.github.kernelpilot.data.Pref
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.graph
import io.github.kernelpilot.launcherIconAccent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.PrintWriter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Live battery reading from the sticky broadcast and BatteryManager (no root needed). */
data class BatteryNow(
    val level: Float, val status: Int, val plugged: Int, val tempC: Float?, val voltageMv: Int?,
    /** Positive while charging, negative while discharging, in µA. */
    val currentUa: Int?,
    val longLife: Boolean = false,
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

    // Current direction is for the live power display. The session only tracks
    // unplugged discharge, even when a charger cannot keep up with the load.
    internal fun discharging(powered: Boolean = this.powered): Boolean? = when {
        powered -> false
        this.powered -> null // disconnected, still waiting for the unplugged level
        else -> true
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
        // The public extra uses the Health HAL BatteryChargingState values (LONG_LIFE = 4).
        val longLife = Build.VERSION.SDK_INT >= 34 && plugged > 0 &&
            sticky.getIntExtra(BatteryManager.EXTRA_CHARGING_STATUS, 0) == 4
        return BatteryNow(level * 100f / scale, status, plugged, temp,
            voltageMv(sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)), null, longLife)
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

/** Only a prompt, matching read can describe the charge at a queued transition. */
internal data class BatteryGauge(val state: BatteryNow, val at: Long, val reading: ChargeReading, val currentUa: Int?) {
    fun matches(event: MonitorObservation): Boolean {
        val b = event.battery ?: return false
        return at - event.elapsed in 0..1_000L && b.level == state.level &&
            b.status == state.status && b.plugged == state.plugged
    }
}

/** Current improves coarse splits only when sampled promptly with this charge. */
internal class BatteryRead(val gauge: BatteryGauge) {
    val withCurrent = CompletableDeferred<BatteryGauge>()
    suspend fun sample() = withTimeoutOrNull(200L) { withCurrent.await() } ?: gauge

    inline fun completeCurrent(sample: BatteryGauge, powerChanged: () -> Unit) {
        // Completing the deferred can resume and finish the poll inline.
        // Let the poll absorb a prompt reading before releasing it.
        if (sample.currentUa != null) powerChanged()
        withCurrent.complete(sample)
    }

    suspend fun provideCurrent(block: suspend (BatteryGauge) -> Unit) {
        try {
            block(gauge)
        } finally {
            withCurrent.complete(gauge)
        }
    }
}

internal const val ACTION_RESET_BATTERY_STATS = "io.github.kernelpilot.action.RESET_BATTERY_STATS"

/** Capture each transition with the readings and monotonic clocks available at delivery. */
internal data class MonitorObservation(
    val action: String?, val screenOn: Boolean?, val battery: BatteryNow?,
    val elapsed: Long, val uptime: Long, val wall: Long,
)

/** Power and sticky level broadcasts can arrive in either order. */
internal class BatteryPowerState {
    private var pending: Pair<Boolean, Long>? = null

    fun resolve(action: String?, reported: Boolean, elapsed: Long): Boolean {
        when (action) {
            Intent.ACTION_POWER_CONNECTED -> pending = true to elapsed
            Intent.ACTION_POWER_DISCONNECTED -> pending = false to elapsed
        }
        // A timer tick can carry the same stale snapshot indefinitely if the HAL stalls.
        // Only a new battery observation can contradict an explicit power edge.
        pending = pending?.takeIf { (connected, at) ->
            connected != reported && (action != Intent.ACTION_BATTERY_CHANGED || elapsed - at < 5_000L)
        }
        return pending?.first ?: reported
    }
}

internal class BatteryMonitorEvents(
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val uptime: () -> Long = SystemClock::uptimeMillis,
    private val wall: () -> Long = System::currentTimeMillis,
) {
    private val boundaries = Channel<MonitorObservation>(Channel.UNLIMITED)
    private val refresh = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    var battery: BatteryNow? = null
        private set
    @Volatile
    var screenOn: Boolean? = null
        private set
    private var screenRevision = 0L

    private fun observation(action: String?) = MonitorObservation(action, screenOn, battery, elapsed(), uptime(), wall())

    @Synchronized
    fun offer(action: String?) {
        when (action) {
            Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                screenOn = action == Intent.ACTION_SCREEN_ON
                screenRevision++
            }
            Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED, ACTION_RESET_BATTERY_STATS -> Unit
            else -> { refresh.trySend(Unit); return }
        }
        boundaries.trySend(observation(action))
    }

    @Synchronized
    fun updateBattery(next: BatteryNow) {
        val old = battery
        battery = next
        // Temperature and voltage can wait for the next tick. A level change can straddle a screen edge.
        if (old?.level != next.level || old.status != next.status || old.plugged != next.plugged)
            boundaries.trySend(observation(Intent.ACTION_BATTERY_CHANGED))
    }

    fun refreshBattery(query: () -> BatteryNow?) {
        val before = battery
        val next = query() ?: return
        synchronized(this) { if (before === battery) updateBattery(next) }
    }

    fun refreshScreen(query: () -> Boolean) {
        val revision = synchronized(this) { screenRevision }
        val on = query()
        synchronized(this) {
            if (revision == screenRevision && on != screenOn)
                offer(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF)
        }
    }

    // A boundary can arrive between selecting a timer/refresh and taking its snapshot.
    @Synchronized
    private fun pendingOrCurrent() = boundaries.tryReceive().getOrNull() ?: observation(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun next(intervalMs: Long): MonitorObservation = select {
        boundaries.onReceive { it }
        refresh.onReceive { pendingOrCurrent() }
        onTimeout(intervalMs) { pendingOrCurrent() }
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
)

internal class MonitorNotificationUpdates(private val queue: () -> Unit) {
    @Volatile private var polling = false

    // A prompt current reading belongs with this poll's updated session totals.
    // Clear the flag before queuing so a later reading can request its own refresh.
    inline fun poll(block: () -> Unit) {
        polling = true
        try {
            block()
        } finally {
            polling = false
        }
        queue()
    }

    fun powerChanged() {
        if (!polling) queue()
    }

    // Only the notification collector reads or writes the last successful post.
    private var lastPublished: MonitorNotificationContent? = null
    private var lastAccent: Accent? = null
    private var retryAt: Long? = 0L

    // Android can silently discard posts while notifications are blocked.
    // Check once at startup, on explicit requests, and occasionally while blocked.
    inline fun ready(now: Long, verify: Boolean, enabled: () -> Boolean, posted: () -> Boolean): Boolean {
        if (!verify) {
            val retry = retryAt ?: return true
            if (now < retry) return false
        }
        retryAt = 0L // Retry on the next poll if the permission or channel check throws.
        if (!enabled()) {
            lastPublished = null
            retryAt = now + 60_000L
            return false
        }
        if (lastPublished != null) {
            val active = try {
                posted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                // Repost once so a broken lookup cannot block future updates.
                Log.w("BatteryMonitor", "Could not verify monitor notification", e)
                false
            }
            if (!active) lastPublished = null
        }
        retryAt = null
        return true
    }

    inline fun publishIfChanged(content: MonitorNotificationContent, accent: Accent, refresh: Boolean = false, publish: () -> Unit) {
        // Foreground promotion replaced the previous post with a placeholder.
        // Keep it invalidated until a real update succeeds, even if notify throws.
        if (refresh) lastPublished = null
        if (content == lastPublished && accent == lastAccent) return
        publish()
        lastPublished = content
        lastAccent = accent
    }
}

internal fun monitorScreenOn(displayState: Int?, isInteractive: () -> Boolean): Boolean = when (displayState) {
    Display.STATE_ON, Display.STATE_VR -> true
    Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND, Display.STATE_ON_SUSPEND -> false
    else -> isInteractive()
}

// These long-lived collectors run in the monitor process. Retain the last
// preferences through a transient disk error and wait before reopening the store.
internal val Settings.monitorPreferences get() = observe { it }.retryWhen { cause, attempt ->
    if (cause !is IOException) return@retryWhen false
    Log.w("BatteryMonitor", "Retrying monitor settings read", cause)
    delay(1_000L shl attempt.coerceAtMost(6).toInt())
    true
}

internal suspend fun <T> monitorAttempt(onError: (Exception) -> Unit, run: suspend () -> T): T? = try {
    run()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    onError(e)
    null
}

/** Only framework classes cross the process boundary, even if the system reads the extras. */
internal object MonitorStartIpc {
    private const val EXTRA_START_RESULT = "io.github.kernelpilot.extra.MONITOR_START_RESULT"
    const val STARTED = 1
    const val ACCESS_DENIED = 2
    const val START_RESTRICTED = 3

    fun attach(intent: Intent, reply: (Int) -> Unit) {
        intent.putExtra(EXTRA_START_RESULT, Messenger(Handler(Looper.getMainLooper()) {
            reply(it.what)
            true
        }))
    }

    fun report(intent: Intent?, result: Int) {
        if (intent == null || Build.VERSION.SDK_INT < 34) return
        try {
            IntentCompat.getParcelableExtra(intent, EXTRA_START_RESULT, Messenger::class.java)
                ?.send(Message.obtain(null, result))
        } catch (_: RemoteException) {
            // The caller may have exited while the service was starting.
        } catch (e: BadParcelableException) {
            Log.w("BatteryMonitor", "Could not read the monitor start callback", e)
        }
    }
}

/**
 * The battery monitor, charge controls and CPU notification share one service.
 */
class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings by lazy { Settings(this) }
    private val batterySession by lazy { sessionStore(this) }
    private val sessionMessenger by lazy {
        BatterySessionIpc.responder {
            val counter = if (activeFlags.value?.battery == true)
                tracker.counterStats(lastGauge, SystemClock.elapsedRealtime()) else null
            BatteryMonitorSnapshot(batterySession.value, counter)
        }
    }
    private val temperatureRoot by lazy { LibsuPrivileged() }
    private val temperatureReader by lazy { CpuTemperatureReader(KernelIo(temperatureRoot)) }
    private val events = BatteryMonitorEvents()
    private val chargeChecks = Channel<Unit>(Channel.CONFLATED)
    private val verifyNotification = AtomicBoolean()
    private val sampleCpu = MutableStateFlow(false)
    private val batteryReads = Channel<CompletableDeferred<BatteryRead?>?>(Channel.CONFLATED)
    private val screenReads = Channel<Unit>(Channel.CONFLATED)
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
    private var powerState = BatteryPowerState()
    private val history by lazy { BatteryHistoryStore(File(filesDir, BatteryHistoryStore.FILE)) }
    /** The next history point starts a new segment: nothing is known about the time before it. */
    @Volatile private var historyStart = true
    private var historySource: String? = null
    @Volatile private var lastGauge: BatteryGauge? = null
    @Volatile private var gaugeSource: String? = null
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
            if (i.action == Intent.ACTION_BATTERY_CHANGED) {
                BatteryReader.state(i)?.let(events::updateBattery)
                if (activeFlags.value?.charge?.needsService == true) chargeChecks.trySend(Unit)
                return
            }
            if (Build.VERSION.SDK_INT >= 28 && (i.action == NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED ||
                i.action == NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED &&
                    i.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID) == Channels.MONITOR)) {
                verifyNotification.set(true)
            }
            events.offer(i.action)
        }
    }

    override fun onBind(intent: Intent?): IBinder = sessionMessenger.binder

    @Volatile private var mode: MonitorMode? = null
    @Volatile private var lastStartId = 0
    private val notificationLock = Any()
    private val refreshPost = AtomicBoolean()

    private fun startMonitoring() {
        Log.i(TAG, "Monitor started in $mode mode")
        val notifications = Channel<Unit>(Channel.CONFLATED)
        val updates = MonitorNotificationUpdates {
            if (activeFlags.value?.running == true) {
                notificationQueuedAt = SystemClock.elapsedRealtime()
                notifications.trySend(Unit)
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= 28) {
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
            addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        // Polling also reconciles state if a ROM delays delivery of a registered broadcast.
        scope.launch(Dispatchers.Main.immediate) {
            while (!monitorRegistration(f)) delay(BatteryTracker.PERSIST_MS)
        }
        scope.launch {
            activeFlags.filterNotNull().first()
            var interval = 0L
            while (isActive) {
                val event = events.next(interval)
                val started = SystemClock.elapsedRealtime()
                pollStartedAt = started
                updates.poll { attempt("sample") { tick(event, started) } }
                pollCompletedAt = SystemClock.elapsedRealtime()
                val cadence = BatteryMonitorEvents.intervalMs(wasInteractive != false)
                interval = (cadence - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(250L)
            }
        }
        scope.launch {
            settings.monitorPreferences.map { prefs ->
                fun <T> value(pref: Pref<T>) = prefs[pref.key] ?: pref.default
                Flags(value(Settings.batteryService), value(Settings.tempNotification), value(Settings.batteryIcon),
                    value(Settings.chargingWatts), value(Settings.fahrenheit), value(Settings.batteryFahrenheit),
                    value(Settings.resetOnReboot), value(Settings.resetOnPlug), value(Settings.resetAtLevelEnabled),
                    value(Settings.resetLevel), value(Settings.idleDrainAlert), value(Settings.idleDrainThreshold), prefs.charging())
            }.distinctUntilChanged().collect {
                val charging = activeFlags.value?.charge?.needsService == true
                activeFlags.value = it
                if (charging && !it.running) {
                    val start = lastStartId
                    if (attempt("check charging shutdown") { anyEnabled(settings) } == false) stopSelfResult(start)
                }
                if (!it.battery) {
                    lastCurrent = null
                    lastGauge = null
                    batteryReads.trySend(null)
                }
                events.offer(null)
            }
        }
        // A slow charger driver or root prompt must never hold up statistics or notifications.
        scope.launch(Dispatchers.IO) {
            val controller by lazy {
                ChargeController(ChargingHardware(KernelIo(temperatureRoot))) { before, after ->
                    var matched = false
                    settings.updateCharging { current ->
                        matched = current == before
                        if (matched) after else current
                    }
                    matched
                }
            }
            for (check in chargeChecks) attempt("manage charging") {
                val flags = activeFlags.value ?: return@attempt
                if (!flags.charge.needsService) return@attempt
                if (!flags.battery) events.refreshBattery { BatteryReader.batteryIntent(this@MonitorService)?.let(BatteryReader::state) }
                val sample = events.battery?.takeIf { it.plugged >= 0 }?.let {
                    ChargeSample(it.plugged > 0, it.level, it.tempC, events.screenOn ?: readScreenState(), SystemClock.elapsedRealtime())
                }
                val prefs = settings.monitorPreferences.first()
                controller.reconcile(prefs.charging(), sample, prefs[Settings.bootEnabled.key] ?: Settings.bootEnabled.default)
            }
        }
        scope.launch(Dispatchers.IO) {
            for (request in screenReads) {
                screenReadStartedAt = SystemClock.elapsedRealtime()
                try {
                    attempt("reconcile screen state") {
                        events.refreshScreen(::readScreenState)
                    }
                } finally {
                    screenReadStartedAt = null
                }
            }
        }
        val currentReads = Channel<BatteryRead>(Channel.CONFLATED, onUndeliveredElement = {
            it.withCurrent.complete(it.gauge)
        })
        scope.launch(Dispatchers.IO) {
            val reader = lazy { BatteryGaugeReader.device(this@MonitorService, temperatureRoot) }
            suspend fun closeGauge() {
                if (!reader.isInitialized()) return
                reader.value.close()
                temperatureRoot.closeLane(Lane.BATTERY)
            }
            try {
                for (request in batteryReads) {
                    if (activeFlags.value?.battery != true) {
                        closeGauge()
                        request?.complete(null)
                        continue
                    }
                    sensorStartedAt = SystemClock.elapsedRealtime()
                    try {
                        attempt("refresh battery readings") {
                            events.refreshBattery { BatteryReader.batteryIntent(this@MonitorService)?.let(BatteryReader::state) }
                            val state = events.battery ?: return@attempt
                            val reading = reader.value.read(state.level)
                            if (activeFlags.value?.battery != true) return@attempt
                            val gauge = BatteryGauge(state, SystemClock.elapsedRealtime(), reading, null)
                            gaugeSource = reading.source
                            lastGauge = gauge
                            val read = BatteryRead(gauge)
                            request?.complete(read)
                            currentReads.trySend(read)
                        }
                    } finally {
                        request?.complete(null)
                        sensorStartedAt = null
                    }
                }
            } finally {
                currentReads.cancel()
                closeGauge()
            }
        }
        // Keep one current query in flight, independent of charge sampling.
        // A blocked Health HAL cannot stall subsequent sysfs measurements.
        scope.launch(Dispatchers.IO) {
            val calibration = BatteryCurrentCalibration()
            val cache by lazy { getSharedPreferences("battery_notification_power_android", MODE_PRIVATE) }
            val boot by lazy { bootCount() }
            var restorePending = true
            var persisted: BatteryNotificationPower? = null
            for (read in currentReads) {
                read.provideCurrent { gauge ->
                    val state = gauge.state
                    val started = gauge.at
                    if (activeFlags.value?.battery != true || SystemClock.elapsedRealtime() - started > 1_000) return@provideCurrent
                    if (restorePending) {
                        restorePending = false
                        persisted = attempt("restore battery notification power") {
                            BatteryNotificationPower.restore(cache, boot, started)
                        }
                        notificationPower = persisted
                        if (persisted != null) updates.powerChanged()
                    }
                    attempt("refresh battery current") {
                        val raw = BatteryReader.rawCurrent(this@MonitorService)
                        if (activeFlags.value?.battery != true || SystemClock.elapsedRealtime() - started > 1_000) return@attempt
                        val sample = calibration.sample(gauge, raw, CurrentScale.learned(this@MonitorService),
                            { BatteryReader.chargeCounterUah(this@MonitorService) }) { factor ->
                            CurrentScale.save(this@MonitorService, factor)
                        }
                        val current = sample.currentUa
                        lastCurrent = BatteryCurrentSample.afterRead(lastCurrent, state, started, current)
                        val power = current?.let {
                            BatteryNotificationPower(state.status, state.plugged, it, state.voltageMv, started)
                        }
                        if (power != null) notificationPower = power
                        read.completeCurrent(sample) { updates.powerChanged() }
                        if (power != null && boot >= 0 && power.shouldPersist(persisted)) {
                            power.persist(cache, boot)
                            persisted = power
                        }
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            val manager = getSystemService(NotificationManager::class.java)
            var lastReport = 0L
            notifications.receiveAsFlow().combine(launcherIconAccent) { _, accent -> accent }
                .collect { accent ->
                    attempt("publish notification") {
                        val active = activeFlags.value ?: return@attempt
                        if (!active.running) return@attempt
                        val screenOn = events.screenOn == true
                        val now = SystemClock.elapsedRealtime()
                        if (!updates.ready(now, verifyNotification.getAndSet(false), enabled = {
                                manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 26 ||
                                    manager.getNotificationChannel(Channels.MONITOR)?.importance != NotificationManager.IMPORTANCE_NONE)
                            }, posted = { manager.activeNotifications.any { it.id == NOTIF_ID } })) return@attempt
                        val battery = if (active.battery) events.battery?.let {
                            notificationPower?.applyTo(it, now) ?: it
                        } else null
                        val cpu = if (active.temp && screenOn) cpuTemperature?.takeIf { now - it.first <= 15_000L }?.second else null
                        val content = notificationContent(battery, cpu, active)
                        updates.publishIfChanged(content, accent, refreshPost.getAndSet(false)) {
                            publishStartedAt = SystemClock.elapsedRealtime()
                            try {
                                val notification = buildNotification(content, accent)
                                synchronized(notificationLock) {
                                    if (!scope.isActive) return@attempt
                                    manager.notify(NOTIF_ID, notification)
                                }
                                val submitted = SystemClock.elapsedRealtime()
                                notificationSubmittedAt = submitted
                                if (lastReport == 0L || submitted - lastReport >= DIAGNOSTIC_INTERVAL_MS) {
                                    Log.i(TAG, "Notification submitted at uptime=${SystemClock.uptimeMillis()}ms")
                                    lastReport = submitted
                                }
                            } finally {
                                publishStartedAt = null
                            }
                        }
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
                val load = statsReader.readReport()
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

    private fun monitorRegistration(filter: IntentFilter): Boolean = try {
        val sticky = ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        sticky?.let(BatteryReader::state)?.let(events::updateBattery)
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "Could not register battery monitor broadcasts", e)
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent == null && Build.VERSION.SDK_INT >= 34 && MonitorAccess.exempt(this)) {
            // A sticky restart loses the intent. The system allowlist alone does not
            // establish that the user chose the lower-priority service in Kernel Pilot.
            scope.launch {
                val selected = withTimeoutOrNull(1_000L) {
                    attempt("read monitor start preference") { settings.get(Settings.monitorBatteryExemption) }
                } == true
                withContext(Dispatchers.Main.immediate) {
                    if (lastStartId == startId) startMonitor(null, startId, selected)
                }
            }
            return START_STICKY
        }
        return startMonitor(intent, startId, intent?.getBooleanExtra(EXTRA_REGULAR_START, false) == true)
    }

    private fun startMonitor(intent: Intent?, startId: Int, regular: Boolean): Int {
        val previous = mode
        if (previous != MonitorMode.FOREGROUND) {
            Channels.ensure(this)
            val notification = buildNotification(MonitorNotificationContent(getString(R.string.app_name)))
            val accepted = tryForegroundStart(intent) {
                if (Build.VERSION.SDK_INT >= 34) {
                    mode = MonitorAccess.startMode(regular, { MonitorAccess.exempt(this) }) { startFg(notification) }
                } else {
                    startFg(notification)
                    mode = MonitorMode.FOREGROUND
                }
            }
            if (!accepted) {
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (previous == MonitorMode.EXEMPT && mode == MonitorMode.FOREGROUND) refreshPost.set(true)
        }
        if (previous == null) {
            startMonitoring()
        } else {
            // An explicit start can follow a grant or dismissal with unchanged content.
            verifyNotification.set(true)
        }
        MonitorStartIpc.report(intent, MonitorStartIpc.STARTED)
        scope.launch {
            attempt("check service start") {
                val prefs = settings.monitorPreferences.first()
                val temp = prefs[Settings.tempNotification.key] ?: Settings.tempNotification.default
                val battery = prefs[Settings.batteryService.key] ?: Settings.batteryService.default
                val charge = prefs.charging()
                if (!battery && !temp && !charge.needsService) {
                    stopSelfResult(startId)
                } else {
                    if (temp || charge.needsService) {
                        scope.launch { attempt("refresh monitor access") {
                            if (charge.needsService && temperatureRoot.state.value == RootState.DENIED &&
                                intent?.action == ACTION_RETRY_CHARGING) temperatureRoot.request() else temperatureRoot.onForeground()
                            if (charge.needsService) chargeChecks.trySend(Unit)
                        } }
                    }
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

    private suspend fun account(b: BatteryNow, event: MonitorObservation, flags: Flags,
        gauge: BatteryGauge?, powered: Boolean) {
        val interactive = event.screenOn ?: return
        val action = event.action
        val s = batterySession.value
        val connected = when (action) {
            Intent.ACTION_POWER_CONNECTED -> true
            Intent.ACTION_POWER_DISCONNECTED -> false
            else -> null
        }
        val elapsed = event.elapsed
        val time = elapsed to event.uptime
        val discharging = b.discharging(powered)
        val boot = if (!batteryEnabled) bootCount() else s.bootCount
        val levelReset = powered && (b.charging || b.full) && s.screenOnDrainMs + s.screenOffDrainMs > 60_000 &&
            flags.resetAtLevel && b.level >= flags.resetLevel
        val bootReset = !batteryEnabled && s.bootCount != boot && flags.resetOnReboot
        val plugReset = powered && (s.lastPowered == false || connected == true && s.lastPowered == null) &&
            flags.resetOnPlug
        // Never attach a cached pre-transition charge to a queued boundary.
        val reading = gauge?.reading
        // Never subtract counters from different pack or cell reporting domains.
        val changedSource = reading?.uah != null && historySource != null && historySource != reading.source
        val sample = BatterySample(event.wall, elapsed, event.uptime, boot, b.level, interactive,
            powered, b.charging, reading?.uah, b.currentMa, b.voltageMv, b.tempC, segmentStart = historyStart,
            counterStart = changedSource)
        if (history.offer(sample)) {
            historyStart = false
            if (reading?.uah != null) historySource = reading.source
        }
        if (s.startElapsed == 0L || bootReset || plugReset || levelReset) {
            tracker.reset(b.level, interactive, boot, powered, discharging, time, event.wall, gauge?.reading)
        } else {
            if (s.bootCount != boot) {
                batterySession.update(persist = false) { it.copy(bootCount = boot) }
                saves.trySend(Unit)
            }
            tracker.onTick(true, b.level, interactive, powered, connected != null, discharging, time, gauge?.reading)
        }
        val since = lastSnapshot?.let { elapsed - it }
        if (since == null || since >= SNAPSHOT_MS || (connected != null && since >= SNAPSHOT_MIN_MS)) {
            lastSnapshot = elapsed
            snapshotRequests.trySend(Unit)
        }
        batteryEnabled = true
    }

    private fun checkIdleDrain(b: BatteryNow, flags: Flags, elapsed: Long) {
        val (start, level) = offPeriodStart ?: return
        offPeriodStart = null
        if (!flags.idleAlert) return
        val dt = elapsed - start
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

    // Reuse the normal asynchronous read. Keep the wait for each reading bounded even
    // if the HAL stops responding. The event retains its original timestamps.
    private suspend fun requestGauge(event: MonitorObservation, needSample: Boolean): BatteryGauge? {
        val now = SystemClock.elapsedRealtime()
        val stalled = sensorStartedAt?.let { now - it >= 500L } == true
        val reply = if (needSample && !stalled && now - event.elapsed in 0..1_000L)
            CompletableDeferred<BatteryRead?>() else null
        batteryReads.trySend(reply)
        if (reply == null) return null
        val read = withTimeoutOrNull(500L) { reply.await() }
        if (read == null) {
            reply.cancel()
            return null
        }
        val gauge = read.sample()
        return gauge.takeIf {
            events.screenOn == event.screenOn && it.matches(event)
        }
    }

    private suspend fun tick(event: MonitorObservation, now: Long) {
        val action = event.action
        val active = activeFlags.value ?: return
        screenReads.trySend(Unit)
        if (active.charge.needsService) chargeChecks.trySend(Unit)
        val interactive = event.screenOn == true
        val screenChanged = wasInteractive != event.screenOn
        wasInteractive = event.screenOn
        sampleCpu.value = active.temp && interactive
        if (!active.battery && batteryEnabled) {
            batteryEnabled = false
            historyStart = true
            historySource = null
            offPeriodStart = null
            powerState = BatteryPowerState()
            tracker.onTick(false, 0f, interactive, false)
        }
        if (!active.battery && !active.temp) return
        val state = event.battery?.takeIf { active.battery }
        val powered = state?.let { powerState.resolve(action, it.powered, event.elapsed) }
        val current = state?.let { lastCurrent?.currentFor(it, event.elapsed) }
        val gauge = if (active.battery) {
            requestGauge(event, state != null && event.screenOn != null)
        } else null
        val battery = state?.copy(currentUa = gauge?.currentUa ?: current)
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
                tracker.reset(battery?.level, interactive, bootCount(), powered, powered?.let { battery?.discharging(it) },
                    event.elapsed to event.uptime, event.wall, gauge?.reading)
                batteryEnabled = true
                offPeriodStart = battery?.takeIf { !interactive && powered == false && !it.powered }
                    ?.let { batterySession.value.startElapsed to it.level }
            }
        } else if (battery != null && powered != null && event.screenOn != null) {
            if (powered || battery.powered) offPeriodStart = null
            else if (!interactive && offPeriodStart == null) offPeriodStart = event.elapsed to battery.level
            else if (interactive && screenChanged) attempt("check idle drain") {
                checkIdleDrain(battery, active, event.elapsed)
            }
            attempt("account for battery use") { account(battery, event, active, gauge, powered) }
        }
    }

    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        fun age(since: Long?): String = since?.let { (SystemClock.elapsedRealtime() - it).toString() } ?: "-"
        val flags = activeFlags.value
        writer.println("BatteryMonitor screenOn=${events.screenOn} displayState=$lastDisplayState batteryEnabled=${flags?.battery} " +
            "pollStartedAgoMs=${age(pollStartedAt)} pollCompletedAgoMs=${age(pollCompletedAt)}")
        writer.println("BatteryMonitor screenReadInFlightMs=${age(screenReadStartedAt)} sensorReadInFlightMs=${age(sensorStartedAt)} " +
            "notificationQueuedAgoMs=${age(notificationQueuedAt)} publishInFlightMs=${age(publishStartedAt)} " +
            "notificationSubmittedAgoMs=${age(notificationSubmittedAt)}")
        val restricted = if (Build.VERSION.SDK_INT >= 28) getSystemService(ActivityManager::class.java).isBackgroundRestricted else null
        val exempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        writer.println("BatteryMonitor backgroundRestricted=$restricted batteryOptimizationExempt=$exempt mode=$mode")
        writer.println("BatteryMonitor chargeSource=$gaugeSource measuringCharge=${flags?.battery == true && tracker.measuring}")
        val manager = getSystemService(NotificationManager::class.java)
        try {
            val importance = if (Build.VERSION.SDK_INT >= 26) manager.getNotificationChannel(Channels.MONITOR)?.importance else null
            val posted = manager.activeNotifications.any { it.id == NOTIF_ID }
            writer.println("BatteryMonitor notificationsEnabled=" + manager.areNotificationsEnabled() +
                " channelImportance=$importance monitorNotificationPosted=$posted")
        } catch (e: RuntimeException) {
            writer.println("BatteryMonitor notification state unavailable: " + e.javaClass.simpleName)
        }
    }

    private data class Flags(
        val battery: Boolean, val temp: Boolean, val icon: Boolean, val watts: Boolean, val fahr: Boolean, val batteryFahr: Boolean,
        val resetOnReboot: Boolean, val resetOnPlug: Boolean, val resetAtLevel: Boolean, val resetLevel: Int,
        val idleAlert: Boolean, val idleThreshold: Float, val charge: ChargeState,
    ) {
        val running get() = battery || temp || charge.needsService
    }

    private fun notificationContent(b: BatteryNow?, cpuTemp: Float?, f: Flags): MonitorNotificationContent {
        val s = batterySession.value
        val bf = f.batteryFahr; val fahr = f.fahr
        val chargeStatus = f.charge.takeIf { it.needsService }?.let { getString(it.statusLabel) }
        if (f.battery && b != null) {
            val ma = b.currentMa?.let(::abs)
            val watts = b.notificationWatts?.takeIf { f.watts }?.let { String.format(Locale.US, "%.1f", it) }
            fun status(expanded: Boolean) = when {
                b.full -> getString(R.string.battery_status_full)
                // Some drivers report DISCHARGING before the first current sample and at zero current.
                b.plugged > 0 && (ma == null || ma == 0) && f.charge.claim?.verified == true &&
                    f.charge.control?.levels == false ->
                    getString(if (ma == null) R.string.battery_plugged_in else R.string.battery_status_not_charging)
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
            val active = BatteryAccounting.sessionRate(s.screenOnDrain, s.screenOnDrainMs)
            val idle = BatteryAccounting.sessionRate(s.screenOffDrain, s.screenOffDrainMs)
            val screenOff = s.screenOffDrainMs
            val deepSleep = s.dischargeDeepSleepMs
            val text = getString(R.string.battery_notif_body,
                active?.let { String.format(Locale.US, "%.2f", it) } ?: "—", idle?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                Format.duration(s.screenOnDrainMs), Format.percent(s.screenOnDrain, 1),
                Format.duration(screenOff), Format.percent(s.screenOffDrain, 1),
                Format.duration(deepSleep), percentOf(deepSleep, screenOff),
                Format.duration(screenOff - deepSleep), percentOf(screenOff - deepSleep, screenOff))
            return MonitorNotificationContent(
                title = "$prefix${status(expanded = false)}$suffix",
                expandedTitle = "$prefix${status(expanded = true)}$suffix",
                body = if (chargeStatus != null) "$chargeStatus\n$text" else text,
                iconLevel = b.level.toInt().takeIf { f.icon },
            )
        }
        val title = if (f.temp) getString(R.string.cpu_temperature_value, Format.temperature(cpuTemp, fahr))
        else chargeStatus ?: getString(R.string.battery_status_unknown)
        return MonitorNotificationContent(title, body = chargeStatus.takeIf { f.temp })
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
        Log.i(TAG, "Monitor stopped")
        scope.cancel()
        if (mode != MonitorMode.FOREGROUND && Build.VERSION.SDK_INT >= 34) synchronized(notificationLock) {
            cancelRegularPost(this)
        }
        if (mode != null) lifecycleScope.launch {
            monitorAttempt({ Log.w(TAG, "Could not flush battery accounting", it) }) {
                tracker.flush()
                history.flush()
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BatteryMonitor"
        private const val EXTRA_REGULAR_START = "io.github.kernelpilot.extra.REGULAR_MONITOR_START"
        private const val ACTION_RETRY_CHARGING = "io.github.kernelpilot.action.RETRY_CHARGING"
        private const val DIAGNOSTIC_INTERVAL_MS = 60_000L
        private const val SNAPSHOT_MS = 60 * 60_000L
        private const val SNAPSHOT_MIN_MS = 10 * 60_000L
        const val NOTIF_ID = 20
        const val ALERT_ID = 21
        internal const val PROCESS_SUFFIX = ":battery_monitor"
        private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var session: JsonStore<BatterySession>? = null

        private fun cancelRegularPost(ctx: Context) {
            try {
                ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not remove the monitor notification", e)
            }
        }

        private fun sessionStore(ctx: Context): JsonStore<BatterySession> = synchronized(this) {
            session ?: JsonStore(File(ctx.filesDir, BatterySessionIpc.SESSION_FILE), BatterySession.serializer(), BatterySession())
                .also { session = it }
        }

        private suspend fun anyEnabled(settings: Settings): Boolean =
            settings.observe { prefs ->
                val battery = prefs[Settings.batteryService.key] ?: Settings.batteryService.default
                val temperature = prefs[Settings.tempNotification.key] ?: Settings.tempNotification.default
                battery || temperature || prefs.charging().needsService
            }.first()

        internal inline fun tryForegroundStart(intent: Intent? = null, start: () -> Unit): Boolean = try {
            start()
            true
        } catch (e: RuntimeException) {
            // Android can deny specialUse at promotion even when the manifest declares it.
            val restricted = Build.VERSION.SDK_INT >= 31 && e is ServiceStartNotAllowedException
            if (e !is SecurityException && !restricted) throw e
            Log.w(TAG, "Foreground start denied", e)
            val accessDenied = Build.VERSION.SDK_INT >= 34 && SpecialUseAccess.denied(e)
            MonitorStartIpc.report(intent, if (accessDenied) MonitorStartIpc.ACCESS_DENIED else MonitorStartIpc.START_RESTRICTED)
            false
        }

        private suspend fun requestStart(app: Context, id: Long, action: String? = null) {
            val intent = Intent(app, MonitorService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT < 34) {
                tryForegroundStart(intent) { ContextCompat.startForegroundService(app, intent) }
                return
            }
            val settings = Settings(app)
            val regular = settings.get(Settings.monitorBatteryExemption) && MonitorAccess.exempt(app)
            if (regular) intent.putExtra(EXTRA_REGULAR_START, true)
            val setup = MonitorAccess.setup
            setup.start(id, regular, dispatch = { reply ->
                val request = Intent(intent)
                MonitorStartIpc.attach(request, reply)
                tryForegroundStart(request) {
                    if (regular) app.startService(request) else ContextCompat.startForegroundService(app, request)
                }
            }) {
                monitorAttempt({ Log.w(TAG, "Could not restore monitor access", it) }) {
                    SpecialUseAccess.recover(app, graph.priv) {
                        setup.active(id) && if (action == ACTION_RESET_BATTERY_STATS)
                            settings.get(Settings.batteryService) else anyEnabled(settings)
                    }
                } == true
            }
        }

        private suspend fun updateStart(app: Context, id: Long, retryCharging: Boolean) {
            val setup = MonitorAccess.setup
            monitorAttempt({
                setup.checkFailed(id)
                Log.w(TAG, "Could not start or stop the battery monitor", it)
            }) {
                if (anyEnabled(Settings(app))) requestStart(app, id, ACTION_RETRY_CHARGING.takeIf { retryCharging })
                else if (setup.clear(id)) {
                    // A killed regular service can leave a post without an onDestroy callback.
                    if (!app.stopService(Intent(app, MonitorService::class.java)) && Build.VERSION.SDK_INT >= 34 &&
                        Settings(app).get(Settings.monitorBatteryExemption)) cancelRegularPost(app)
                }
            }
        }

        internal fun requestBatteryStatsReset(ctx: Context) {
            val app = ctx.applicationContext
            lifecycleScope.launch {
                monitorAttempt({ Log.w(TAG, "Could not request a battery stats reset", it) }) {
                    if (Settings(app).get(Settings.batteryService)) {
                        requestStart(app, MonitorAccess.setup.begin(), ACTION_RESET_BATTERY_STATS)
                    }
                }
            }
        }

        fun startIfEnabled(ctx: Context, check: Boolean = false, retryCharging: Boolean = false): Job {
            val app = ctx.applicationContext
            val id = MonitorAccess.setup.begin(check)
            return lifecycleScope.launch { updateStart(app, id, retryCharging) }
        }
    }
}

