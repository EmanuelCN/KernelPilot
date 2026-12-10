package io.github.kernelpilot.flash

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.Accent
import io.github.kernelpilot.graph
import io.github.kernelpilot.launcherIconAccent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File

/**
 * Runs backups, restores and flashes one at a time in the process scope, so leaving the screen,
 * recreating the activity or clearing a ViewModel never cancels a partition write. A foreground
 * service keeps the process at foreground priority while an operation runs; screens re-attach
 * to [current] when they come back.
 */
class FlashOps(private val app: Context, private val scope: CoroutineScope, private val logsDir: () -> File) {
    data class ManualTarget(
        val fileName: String,
        val target: String?,
        val anyKernel: Boolean,
        val backup: Boolean = true,
        val rebootAfter: Boolean = false,
    )

    data class Op(
        val kind: String, val title: String, val log: FlashLog, val running: Boolean = true,
        val ok: Boolean? = null, val message: String? = null, val recoveryImage: Boolean = false,
        val manualTarget: ManualTarget? = null,
    )

    private val _current = MutableStateFlow<Op?>(null)
    val current: StateFlow<Op?> = _current.asStateFlow()
    private val mutex = Mutex()

    /** Starts [block] unless another operation is running (returns false then). */
    fun launch(
        kind: String, title: String, recoveryImage: Boolean = false, manualTarget: ManualTarget? = null,
        onSuccess: (suspend () -> Unit)? = null,
        block: suspend (FlashLog) -> Unit,
    ): Boolean {
        if (!mutex.tryLock()) return false
        val log = FlashLog(logsDir())
        val op = Op(kind, title, log, recoveryImage = recoveryImage, manualTarget = manualTarget)
        _current.value = op
        FlashService.start(app, title)
        scope.launch(NonCancellable) {
            val r = runCatching { block(log) }
            r.exceptionOrNull()?.let { log.add("ERROR: ${it.message}") }
            log.save(kind)?.let { log.add("Log saved to ${it.path}") }
            _current.value = op.copy(running = false, ok = r.isSuccess, message = r.exceptionOrNull()?.message)
            if (r.isSuccess && onSuccess != null) runCatching { onSuccess() }
            FlashService.stop(app)
            mutex.unlock()
        }
        return true
    }

    /** Forgets a finished operation once its screen has shown the result. */
    fun acknowledge() { _current.value?.takeIf { !it.running }?.let { _current.value = null } }
}

/** Foreground presence while a partition operation runs (FLASH channel). */
class FlashService : Service() {
    private var appearance: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Channels.ensure(this)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.nav_flasher)
        var published = launcherIconAccent.value
        ServiceCompat.startForeground(this, ID, notification(title, published),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        appearance?.cancel()
        appearance = graph.scope.launch(Dispatchers.Main.immediate) {
            launcherIconAccent.collect { accent ->
                if (accent != published) {
                    getSystemService(NotificationManager::class.java).notify(ID, notification(title, accent))
                    published = accent
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(title: String, accent: Accent) = Channels.notification(this, Channels.FLASH, accent)
        .setContentTitle(title).setContentText(getString(R.string.flash_in_progress))
        .setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true)
        .setContentIntent(Channels.openApp(this)).build()

    override fun onDestroy() {
        appearance?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 30
        private const val EXTRA_TITLE = "title"
        fun start(ctx: Context, title: String) {
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, FlashService::class.java).putExtra(EXTRA_TITLE, title)) }
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, FlashService::class.java)) }
    }
}
