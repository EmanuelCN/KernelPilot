package io.github.kernelpilot.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast
import androidx.core.content.IntentCompat
import io.github.kernelpilot.R
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

internal suspend fun installUpdate(context: Context, apk: File, metadata: ByteArray) {
    val installer = context.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
        setAppPackageName(context.packageName)
        setSize(apk.length() + metadata.size)
        if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
    }
    val job = currentCoroutineContext()
    job.ensureActive()
    val id = installer.createSession(params)
    var committed = false
    try {
        installer.openSession(id).use { session ->
            // Android pairs dex metadata with the APK by their shared filename stem.
            session.openWrite("base.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
                session.fsync(output)
            }
            session.openWrite("base.dm", 0, metadata.size.toLong()).use { output ->
                output.write(metadata)
                session.fsync(output)
            }
            // PackageInstaller supplies the status and the system confirmation intent.
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val callback = PendingIntent.getBroadcast(context, id, Intent(context, AppUpdateInstallReceiver::class.java), flags)
            job.ensureActive()
            session.commit(callback.intentSender)
            committed = true
        }
    } finally {
        if (!committed) runCatching { installer.abandonSession(id) }
    }
}

class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> return
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                if (confirm != null) {
                    try {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        return
                    } catch (_: RuntimeException) {
                        // The system confirmation activity is unavailable.
                    }
                }
                val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                if (id >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(id) }
            }
        }
        Toast.makeText(context, R.string.app_update_rejected, Toast.LENGTH_LONG).show()
    }
}
