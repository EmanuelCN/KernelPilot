package io.github.kernelpilot.core

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.onLane
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Repair only an explicit specialUse denial for this installation and Android user. */
internal object SpecialUseAccess {
    private const val TAG = "SpecialUseAccess"
    private val repair = Mutex()

    @RequiresApi(34)
    suspend fun recover(app: Context, root: Privileged, enabled: suspend () -> Boolean): Boolean =
        recover(root, Process.myUid(), { mode(app) }, enabled)

    @RequiresApi(34)
    fun denied(error: RuntimeException): Boolean =
        error is SecurityException && error.message?.contains(Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE) == true

    @RequiresApi(34)
    private fun mode(app: Context): Int? {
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

    /** The monitor and boot apply share this lock in the main process. Recheck the mode after acquiring it. */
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
            Log.i(TAG, "Allowed specialUse for this app (previous mode $before)")
        }
        enabled()
    }
}
