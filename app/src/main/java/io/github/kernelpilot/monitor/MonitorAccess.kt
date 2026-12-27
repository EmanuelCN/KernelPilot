package io.github.kernelpilot.monitor

import android.content.Context
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.kernelpilot.core.SpecialUseAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
            if (!regularStart || !SpecialUseAccess.denied(e) || !exempt()) throw e
            MonitorMode.EXEMPT
        }
}
