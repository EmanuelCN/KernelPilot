package io.github.kernelpilot.boot

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.ServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.kernelpilot.MainActivity
import io.github.kernelpilot.R
import io.github.kernelpilot.core.SpecialUseAccess
import io.github.kernelpilot.core.io.WriteOutcome
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.data.pendingBootAlert
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import io.github.kernelpilot.launcherIconAccent
import io.github.kernelpilot.kernel.Eem
import io.github.kernelpilot.kernel.Props
import io.github.kernelpilot.monitor.MonitorService
import io.github.kernelpilot.ui.validCustomPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.kernelpilot.kernel.migrateSaved
import java.util.concurrent.atomic.AtomicReference

object Channels {
    const val BOOT = "boot"
    const val MONITOR = "monitor"
    const val ALERTS = "alerts"
    const val FLASH = "flash"
    const val APP_UPDATES = "app_updates"

    fun ensure(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(BOOT, ctx.getString(R.string.channel_boot), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(MONITOR, ctx.getString(R.string.channel_monitor), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ALERTS, ctx.getString(R.string.channel_alerts), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(FLASH, ctx.getString(R.string.channel_flash), NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(APP_UPDATES, ctx.getString(R.string.app_updates), NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    internal fun notification(ctx: Context, channel: String, accent: Accent = ctx.launcherIconAccent.value) =
        NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_kernelpilot)
            .setColor(ctx.getColor(accent.swatch))
            .apply { extras.putBoolean(NotificationCompat.EXTRA_PREFER_SMALL_ICON, true) }
}

internal object BootDisabledAlert {
    const val OPEN = "io.github.kernelpilot.action.OPEN_BOOT_SETTINGS"
    private const val ID = 12

    suspend fun observe(context: Context) {
        graph.settingsSnapshot.filterNotNull().map { it.pendingBootAlert() }.distinctUntilChanged().collect { reason ->
            if (reason == null) context.getSystemService(NotificationManager::class.java).cancel(ID)
            else show(context, reason)
        }
    }

    fun refresh(context: Context) {
        graph.settingsSnapshot.value?.pendingBootAlert()?.let { show(context, it) }
    }

    private fun show(context: Context, reason: String) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val open = PendingIntent.getActivity(context, ID,
            Intent(context, MainActivity::class.java).setAction(OPEN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val text = reason.ifBlank { context.getString(R.string.boot_restore_reason) }
        val notification = Channels.notification(context, Channels.ALERTS)
            .setContentTitle(context.getString(R.string.boot_guard_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java).notify(ID, notification)
        } catch (_: SecurityException) {
            // Keep the alert pending if notification access was revoked.
        }
    }
}

internal suspend fun finishBootBroadcast(monitor: Job, boot: Job? = null, finish: () -> Unit) {
    try {
        // Leave headroom for the broadcast deadline. A slow root session can
        // continue independently after we release the broadcast.
        val finished = withTimeoutOrNull(8_000L) {
            monitor.join()
            boot?.join()
            true
        }
        if (finished == null) {
            Log.w("BootApply", "Service startup is still pending after the broadcast wait")
        }
    } finally {
        finish()
    }
}

private const val EXTRA_BOOT_RETRIED = "io.github.kernelpilot.extra.BOOT_RETRIED"

private suspend fun startBootForeground(app: Context, retried: Boolean = false, start: (Boolean) -> Unit): Boolean {
    if (Build.VERSION.SDK_INT >= 34) {
        return startBootForeground(retried, { recoverBootAccess(app) }, start)
    }
    // Older releases have no specialUse permission to repair.
    start(false)
    return true
}

/** The system can reject the launch or the service's own foreground promotion. */
@RequiresApi(34)
internal suspend fun startBootForeground(
    retried: Boolean,
    recover: suspend () -> Boolean,
    start: (retry: Boolean) -> Unit,
): Boolean {
    var retry = retried
    while (true) {
        try {
            start(retry)
            return true
        } catch (e: RuntimeException) {
            if (e !is SecurityException && e !is ServiceStartNotAllowedException) throw e
            Log.w("BootApply", "Boot foreground start denied", e)
            if (retry || !SpecialUseAccess.denied(e)) return false
        }
        try {
            if (!recover()) return false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("BootApply", "Could not restore boot foreground access", e)
            return false
        }
        retry = true
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val boot = intent.action == Intent.ACTION_BOOT_COMPLETED
        if (!boot && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        initGraph(context)
        val pending = goAsync()
        val monitor = MonitorService.startIfEnabled(context)
        val app = context.applicationContext
        val apply = if (boot) graph.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                startBootForeground(app) { retry ->
                    val request = Intent(app, BootApplyService::class.java)
                    if (retry) request.putExtra(EXTRA_BOOT_RETRIED, true)
                    ContextCompat.startForegroundService(app, request)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Log.w("BootApply", "Could not start boot apply", e)
            }
        } else null
        graph.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            finishBootBroadcast(monitor, apply, pending::finish)
        }
    }
}

/** Persisted boot-loop guard: whether apply-on-boot is on, whether an apply is unconfirmed, and failures in a row. */
data class BootGuardState(val enabled: Boolean, val inProgress: Boolean, val strikes: Int)

/**
 * The guard's transitions, kept pure so every path is unit-tested. [BootGuardState.inProgress] is
 * set only right before kernel writes and cleared once the system stayed up for the observation
 * period, so finding it set at boot means the last apply was followed by a reboot or crash.
 */
object BootGuard {
    const val MAX_STRIKES = 2

    /** At boot: counts an unconfirmed previous apply as a strike, then clears the flag (that attempt is accounted for). */
    fun onBoot(s: BootGuardState, protection: Boolean = true): Pair<BootGuardState, Boolean> {
        if (!s.enabled) return s to false
        if (!protection) return onStable(s) to true
        if (!s.inProgress) return s to true
        val strikes = s.strikes + 1
        return if (strikes >= MAX_STRIKES) BootGuardState(false, false, strikes) to false else BootGuardState(true, false, strikes) to true
    }

    fun beforeWrites(s: BootGuardState, protection: Boolean = true) = s.copy(inProgress = protection)

    /** The system stayed up after applying: the settings are safe. */
    fun onStable(s: BootGuardState) = s.copy(inProgress = false, strikes = 0)

    /** Cancelled before any write: nothing was applied, so nothing to observe; earlier strikes stay. */
    fun onCancelled(s: BootGuardState) = s.copy(inProgress = false)
}

// Keep the usual settling window for EEM, including when the user's general delay is zero.
internal fun bootApplyDelaySeconds(configured: Int, settlingEem: Boolean): Int =
    configured.coerceIn(if (settlingEem) 30 else 0, 300)

private suspend fun loadGuard() = graph.settings.let { s ->
    BootGuardState(s.get(Settings.bootEnabled), s.get(Settings.bootInProgress), s.get(Settings.bootStrikes))
}

private suspend fun nextBootGuard(app: Context, imported: Boolean): BootGuardState? {
    val previous = loadGuard()
    val (guard, proceed) = BootGuard.onBoot(previous, graph.settings.get(Settings.bootProtection) || imported)
    if (proceed) return guard
    if (previous.enabled && !guard.enabled) {
        graph.settings.disableBootAfterRestarts(guard.strikes, app.getString(R.string.boot_guard_reason, guard.strikes))
    }
    return null
}

@RequiresApi(34)
private suspend fun recoverBootAccess(app: Context): Boolean = withContext(Dispatchers.IO) {
    fun hasSettings() = graph.boot.value.values.isNotEmpty() || graph.props.value.props.values.any { it.onBoot }
    if (!graph.settings.get(Settings.bootEnabled)) return@withContext false
    if (!hasSettings() && graph.scripts.bootSnapshot().isEmpty()) return@withContext false
    // Avoid re-reading and hashing scripts on every root availability check.
    suspend fun enabled() = graph.settings.get(Settings.bootEnabled) &&
        (hasSettings() || graph.tiles.value.bootScripts.isNotEmpty())
    // Only runApply persists a continuing guard. A retry must not count the
    // previous boot twice or let a disabled boot plan repair the AppOp.
    nextBootGuard(app, graph.boot.value.imported.isNotEmpty()) ?: return@withContext false
    recoverBootAccess(graph.priv, ::enabled) {
        SpecialUseAccess.recover(app, graph.priv, ::enabled)
    }
}

internal suspend fun recoverBootAccess(
    root: Privileged,
    enabled: suspend () -> Boolean,
    repair: suspend () -> Boolean,
): Boolean {
    // The root manager may still be starting. Do not retry an explicit denial
    // or hold the shared AppOps lock while waiting for it to appear.
    if (!enabled()) return false
    var ready = root.ensure()
    for (attempt in 1 until 12) {
        if (ready) break
        if (root.state.value == RootState.DENIED) return false
        delay(5_000)
        if (!enabled() || root.state.value == RootState.DENIED) return false
        ready = root.request()
    }
    if (!ready || !enabled() || skipBoot(root)) return false
    return repair()
}

internal suspend fun skipBoot(root: Privileged) =
    root.run("[ -e /data/local/tmp/kernelpilot_noboot ]").ok

/**
 * Applies opt-in boot settings after a delay, guarded by [BootGuard]. The user can cancel while
 * waiting; once writing starts the job runs to the end of the observation period (cancelling
 * half way would leave unobserved settings applied). Creating
 * /data/local/tmp/kernelpilot_noboot (e.g. with `adb shell`) also skips it.
 */
class BootApplyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private enum class Phase { WAITING, APPLYING, CANCELLED }
    private val phase = AtomicReference(Phase.WAITING)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        initGraph(this)
        Channels.ensure(this)
        if (intent?.action == ACTION_CANCEL) {
            if (phase.compareAndSet(Phase.WAITING, Phase.CANCELLED)) {
                job?.cancel()
                graph.scope.launch { saveGuard(BootGuard.onCancelled(loadGuard())); withContext(Dispatchers.Main) { finish(getString(R.string.boot_cancelled)) } }
            }
            return START_NOT_STICKY
        }
        if (job == null) job = scope.launch(Dispatchers.Main.immediate) {
            val retried = intent?.getBooleanExtra(EXTRA_BOOT_RETRIED, false) == true
            val started = startBootForeground(applicationContext, retried) {
                startFg(getString(R.string.boot_waiting), cancellable = true)
            }
            if (started) withContext(Dispatchers.Default) { runApply() }
            else stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun saveGuard(g: BootGuardState) = graph.settings.let { s ->
        s.set(Settings.bootInProgress, g.inProgress)
        s.set(Settings.bootStrikes, g.strikes)
    }

    private fun startFg(text: String, cancellable: Boolean) {
        val b = Channels.notification(this, Channels.BOOT)
            .setContentTitle(getString(R.string.boot_title)).setContentText(text).setOngoing(true)
        if (cancellable) b.addAction(0, getString(R.string.cancel),
            PendingIntent.getService(this, 1, Intent(this, BootApplyService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE))
        ServiceCompat.startForeground(this, NOTIF_ID, b.build(), if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
    }

    private suspend fun runApply() {
        val s = graph.settings
        if (!s.get(Settings.bootEnabled)) { done(null); return }
        val initialBoot = graph.boot.value
        val initialProps = graph.props.value.props.filterValues { it.onBoot }
        val initialScripts = graph.scripts.bootSnapshot()
        if (initialBoot.values.isEmpty() && initialProps.isEmpty() && initialScripts.isEmpty()) { done(null); return }

        val guard = nextBootGuard(this, initialBoot.imported.isNotEmpty()) ?: return done(null)
        saveGuard(guard)

        // Root managers can take a while after BOOT_COMPLETED.
        var root = false
        repeat(12) { if (!root) { root = graph.priv.request(); if (!root) delay(5000) } }
        if (!root) { alert(getString(R.string.boot_title), getString(R.string.boot_no_root)); done(null); return }
        if (skipBoot(graph.priv)) {
            alert(getString(R.string.boot_title), getString(R.string.boot_skipped_file)); done(null); return
        }

        val eemIds = initialBoot.values.keys.filterTo(HashSet()) {
            it !in initialBoot.imported && Eem.isFirmwareOffsetId(it)
        }
        // BOOT_COMPLETED follows the property change, but init processes its actions asynchronously.
        val eemReady = eemIds.isEmpty() || graph.priv.run("getprop sys.boot_completed").let {
            it.ok && it.text.trim() == "1"
        }
        val delaySec = bootApplyDelaySeconds(s.get(Settings.bootDelaySec), eemReady && eemIds.isNotEmpty())
        for (left in delaySec downTo 1) { if (left % 5 == 0) startFg(getString(R.string.boot_countdown, left), cancellable = true); delay(1000) }

        // From here on the user can no longer cancel. Check the saved switch after the countdown.
        if (!phase.compareAndSet(Phase.WAITING, Phase.APPLYING)) return
        val writing = loadGuard()
        if (!writing.enabled) { done(null); return }
        val latestBoot = graph.boot.value
        // New imports or changed values during the countdown wait for another boot.
        val boot = initialBoot.values.filter { (id, value) ->
            latestBoot.values[id] == value && latestBoot.imported[id] == initialBoot.imported[id]
        }
        val props = initialProps.filter { (name, value) -> graph.props.value.props[name] == value }
        val scripts = initialScripts.filterKeys { it in graph.tiles.value.bootScripts }
        if (boot.isEmpty() && props.isEmpty() && scripts.isEmpty()) { done(null); return }
        val portableIds = boot.keys.intersect(initialBoot.imported.keys)
        val protection = s.get(Settings.bootProtection) || portableIds.isNotEmpty()
        saveGuard(BootGuard.beforeWrites(writing, protection))
        startFg(getString(R.string.boot_applying), cancellable = false)
        val otherValues = boot.filterKeys { it !in eemIds }
        val specs = if (otherValues.isEmpty()) emptyMap() else graph.discoverAll().associateBy { it.id }
        val entries = otherValues.mapNotNull { (id, v) ->
            val spec = specs[id] ?: return@mapNotNull null
            if (id.startsWith("custom:")) {
                val target = graph.custom.value.items.firstOrNull { it.path == spec.path }?.bootPath
                if (target == null || id in portableIds || !validCustomPath(spec.path) || !validCustomPath(target) ||
                    graph.io.guard.quarantined(spec.path) ||
                    graph.io.canonicalPaths(listOf(spec.path))[spec.path] != target) return@mapNotNull null
                spec.copy(path = target, allowBoot = true) to v
            } else spec to if (id in portableIds) v else spec.migrateSaved(v)
        }
        var applied = 0
        var failed = 0
        var overridden = 0
        var requested = 0
        var matching = 0
        fun count(out: WriteOutcome) {
            when (out) {
                is WriteOutcome.Applied -> applied++
                is WriteOutcome.Overridden -> overridden++
                is WriteOutcome.Requested -> {
                    requested++
                    if (out.requested == out.readback) matching++
                }
                else -> failed++
            }
        }
        var thermalDeferred = false
        graph.tunables.applyAll(entries, includeManual = true, portableIds = portableIds,
            onThermalDeferred = { thermalDeferred = true }) { _, out -> count(out) }
        for (name in props.keys) {
            when (graph.propertyEditor.applyOnBoot(name)) {
                Props.Result.Ok -> applied++
                is Props.Result.Error -> failed++
                null -> Unit // Override was removed during the countdown.
            }
        }
        val activeEem = eemIds.intersect(boot.keys)
        val eemSpecs = if (eemReady) Eem.bootSpecs(graph.io, activeEem).filterNot { it.readOnly } else emptyList()
        graph.tunables.applyAll(eemSpecs.map { it to boot.getValue(it.id) }) { _, out -> count(out) }

        var scriptsRun = 0
        var scriptsFailed = 0
        for ((filename, digest) in scripts) {
            try {
                val result = graph.scripts.runBootScript(filename, digest) ?: continue
                if (result.ok) scriptsRun++ else scriptsFailed++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scriptsFailed++
                Log.w("BootApply", "Could not run boot script $filename", e)
            }
        }

        val skipped = if (eemReady) 0 else activeEem.size
        val missing = boot.size - entries.size - eemSpecs.size - skipped
        val summary = buildString {
            append(getString(R.string.boot_summary, applied, overridden, failed, missing))
            if (requested > 0) append("\n").append(
                resources.getQuantityString(R.plurals.boot_eem_requests, requested, requested, matching))
            if (thermalDeferred) append("\n").append(getString(R.string.boot_thermal_deferred))
            if (skipped > 0) append("\n").append(getString(R.string.boot_eem_skipped))
            if (scripts.isNotEmpty()) append("\n").append(getString(R.string.boot_script_summary,
                scriptsRun, scriptsFailed, scripts.size - scriptsRun - scriptsFailed))
        }
        alert(getString(R.string.boot_done), summary)
        if (!protection) { done(null); return }
        startFg(getString(R.string.boot_stabilising), cancellable = false)
        delay(STABLE_MS)
        saveGuard(BootGuard.onStable(loadGuard()))
        done(null)
    }

    private fun alert(title: String, text: String) {
        val n = Channels.notification(this, Channels.ALERTS)
            .setContentTitle(title).setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(Channels.openApp(this)).setAutoCancel(true).build()
        runCatching { getSystemService(NotificationManager::class.java).notify(ALERT_ID, n) }
    }

    private suspend fun done(message: String?) = withContext(Dispatchers.Main) { finish(message) }

    private fun finish(message: String?) {
        message?.let { alert(getString(R.string.boot_title), it) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        const val ACTION_CANCEL = "cancel"
        const val NOTIF_ID = 10
        const val ALERT_ID = 11
        const val STABLE_MS = 90_000L
    }
}

