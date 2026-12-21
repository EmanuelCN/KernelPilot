package io.github.kernelpilot.monitor

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class MonitorSetup { CLEAR, NEEDED, LATER, SETTINGS_OPEN, SETTINGS_UNAVAILABLE, CHECKING, FAILED }

internal enum class MonitorMode { FOREGROUND, EXEMPT }

/** Ignore late replies from the service or root after a newer start or stop. */
internal class MonitorSetupState {
    private val current = MutableStateFlow(MonitorSetup.CLEAR)
    val status = current.asStateFlow()
    private var request = 0L

    @Synchronized fun begin(check: Boolean = false): Long {
        if (current.value == MonitorSetup.SETTINGS_OPEN ||
            (check && current.value != MonitorSetup.CLEAR && current.value != MonitorSetup.LATER)) {
            current.value = MonitorSetup.CHECKING
        }
        return ++request
    }
    @Synchronized fun active(id: Long) = request == id

    @Synchronized fun clear(id: Long): Boolean {
        if (!active(id)) return false
        request++
        current.value = MonitorSetup.CLEAR
        return true
    }

    @Synchronized fun started(id: Long) {
        if (active(id)) current.value = MonitorSetup.CLEAR
    }

    @Synchronized fun denied(id: Long) {
        if (!active(id)) return
        current.value = when (current.value) {
            MonitorSetup.LATER -> MonitorSetup.LATER
            MonitorSetup.CHECKING, MonitorSetup.FAILED -> MonitorSetup.FAILED
            else -> MonitorSetup.NEEDED
        }
    }

    @Synchronized fun dismiss() {
        if (current.value != MonitorSetup.CLEAR) current.value = MonitorSetup.LATER
    }

    @Synchronized fun show() {
        if (current.value != MonitorSetup.CLEAR && current.value != MonitorSetup.CHECKING)
            current.value = MonitorSetup.NEEDED
    }

    @Synchronized fun settingsOpened(opened: Boolean) {
        if (current.value == MonitorSetup.NEEDED) {
            current.value = if (opened) MonitorSetup.SETTINGS_OPEN else MonitorSetup.SETTINGS_UNAVAILABLE
        }
    }

    @Synchronized fun saveFailed() {
        if (current.value == MonitorSetup.NEEDED) current.value = MonitorSetup.FAILED
    }

    @Synchronized fun checkFailed(id: Long) {
        if (active(id) && current.value == MonitorSetup.CHECKING) current.value = MonitorSetup.FAILED
    }

    /** Keep startup, including at most one root repair, in the caller's coroutine. */
    suspend fun start(id: Long, regular: Boolean, dispatch: ((Int) -> Unit) -> Unit, repair: suspend () -> Boolean) {
        if (!active(id)) return
        suspend fun attempt(): Int? {
            val reply = CompletableDeferred<Int>()
            dispatch { reply.complete(it) }
            return withTimeoutOrNull(10_000L) { reply.await() }
        }
        var result = attempt()
        if (result == MonitorStartIpc.ACCESS_DENIED && active(id) && repair() && active(id)) {
            result = attempt()
        }
        when (result) {
            MonitorStartIpc.STARTED -> started(id)
            MonitorStartIpc.ACCESS_DENIED -> denied(id)
            MonitorStartIpc.START_RESTRICTED -> if (regular) denied(id) else checkFailed(id)
            else -> checkFailed(id)
        }
    }
}

internal object MonitorAccess {
    private const val TAG = "BatteryMonitor"
    private val repair = Mutex()
    val setup = MonitorSetupState()

    fun adbCommand(packageName: String, uid: Int): String =
        "adb shell cmd appops set --user ${uid / 100_000} --uid $packageName FOREGROUND_SERVICE_SPECIAL_USE allow"

    fun exempt(app: Context): Boolean = try {
        app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
    } catch (e: RuntimeException) {
        Log.w(TAG, "Could not check the battery exemption", e)
        false
    }

    // Even an exempt service should regain foreground priority after an ADB grant.
    @RequiresApi(34)
    inline fun startMode(regularStart: Boolean, exempt: () -> Boolean, promote: () -> Unit): MonitorMode =
        try {
            promote()
            MonitorMode.FOREGROUND
        } catch (e: SecurityException) {
            if (!regularStart || !specialUseDenied(e) || !exempt()) throw e
            MonitorMode.EXEMPT
        }

    @RequiresApi(34)
    fun specialUseDenied(error: RuntimeException): Boolean =
        error is SecurityException && error.message?.contains(Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE) == true

    @RequiresApi(34)
    fun mode(app: Context): Int? {
        val permission = Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE
        val op = AppOpsManager.permissionToOp(permission) ?: return null
        val ops = app.getSystemService(AppOpsManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 36) ops.checkOpRawNoThrow(op, Process.myUid(), app.packageName, null)
            else ops.unsafeCheckOpRawNoThrow(op, Process.myUid(), app.packageName)
        if (mode == AppOpsManager.MODE_DEFAULT) {
            // In default mode Android falls back to the installed permission grant.
            val granted = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            Log.i(TAG, "Default specialUse mode, permission granted=$granted")
        }
        return mode
    }

    /** Only called after Android explicitly refused this app's specialUse permission. */
    suspend fun recover(
        root: Privileged,
        uid: Int,
        mode: () -> Int?,
        enabled: suspend () -> Boolean,
    ): Boolean = repair.withLock {
        if (!enabled()) return@withLock false
        val before = mode() ?: return@withLock false
        if (before != AppOpsManager.MODE_ALLOWED) {
            if (!root.ensure() || !enabled()) return@withLock false
            // This AppOp is UID-scoped. The full process UID includes the Android user.
            val result = onLane(Lane.INTERACTIVE) {
                root.run("cmd appops set $uid FOREGROUND_SERVICE_SPECIAL_USE allow", timeoutMs = 3_000)
            }
            val after = mode()
            if (!result.ok || after != AppOpsManager.MODE_ALLOWED) {
                Log.w(TAG, "Could not allow specialUse (mode $before -> $after, exit ${result.code})")
                return@withLock false
            }
            Log.i(TAG, "Allowed specialUse for the monitor (previous mode $before)")
        }
        enabled()
    }
}
