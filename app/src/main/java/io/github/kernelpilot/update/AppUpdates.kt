package io.github.kernelpilot.update

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import io.github.kernelpilot.BuildConfig
import io.github.kernelpilot.MainActivity
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val REPOSITORY = "EmanuelCN/KernelPilot"
private const val RELEASES = "https://github.com/" + REPOSITORY + "/releases"
private const val LATEST_RELEASE = "https://api.github.com/repos/" + REPOSITORY + "/releases/latest"
private const val HOUR_MS = 60 * 60 * 1000L
private const val MAX_APK_BYTES = 128 * 1024 * 1024L
internal const val OPEN_APP_UPDATE = "io.github.kernelpilot.action.OPEN_APP_UPDATE"

internal data class AppRelease(val version: String, val page: String, val apk: String?)

@Serializable
internal data class GitHubRelease(
    @SerialName("tag_name") val tag: String,
    val assets: List<Asset> = emptyList(),
) {
    @Serializable
    data class Asset(val name: String, @SerialName("browser_download_url") val url: String)

    fun newerThan(installed: String): AppRelease? {
        val version = stableVersion(tag) ?: return null
        val current = stableVersion(installed) ?: return null
        val newerComponent = version.zip(current).firstOrNull { (remote, local) -> remote != local }
        if (newerComponent == null || newerComponent.first < newerComponent.second) return null

        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) && it.url.startsWith("$RELEASES/download/$tag/") }
        val displayVersion = tag.removePrefix("v")
        val apk = apks.firstOrNull { it.name.equals("KernelPilot-$displayVersion.apk", ignoreCase = true) }
            ?: apks.singleOrNull()
        return AppRelease(displayVersion, "$RELEASES/tag/$tag", apk?.url)
    }
}

private val stableVersionPattern = Regex("v?([0-9]+)\\.([0-9]+)\\.([0-9]+)")

private fun stableVersion(tag: String): List<Int>? =
    stableVersionPattern.matchEntire(tag)?.groupValues?.drop(1)?.map { it.toIntOrNull() ?: return null }

internal class AppUpdates(private val context: Context, private val settings: Settings) {
    private val cache = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val scheduler = context.getSystemService(JobScheduler::class.java)
    private val checkLock = Mutex()
    private val installLock = Mutex()
    private val available = MutableStateFlow<AppRelease?>(null)
    val release = available.asStateFlow()
    private var checkedAt: Long? = null

    fun schedule(enabled: Boolean) {
        if (!enabled) {
            scheduler.cancel(JOB_ID)
            dismissNotification()
        } else if (scheduler.getPendingJob(JOB_ID) == null) {
            scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, AppUpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(24 * HOUR_MS)
                .setPersisted(true)
                .build())
        }
    }

    suspend fun check(force: Boolean, automatic: Boolean = false): AppRelease? = checkLock.withLock {
        if (automatic && !settings.get(Settings.automaticAppUpdates)) return null
        val lastCheck = checkedAt
        if (force || lastCheck == null || SystemClock.elapsedRealtime() - lastCheck >= HOUR_MS) {
            available.value = withContext(Dispatchers.IO) {
                readRelease(LATEST_RELEASE)?.newerThan(BuildConfig.VERSION_NAME)
            }
            checkedAt = SystemClock.elapsedRealtime()
        }
        val found = available.value
        if (found == null) dismissNotification()
        else if (automatic && settings.get(Settings.automaticAppUpdates)) notify(found)
        found
    }

    suspend fun checkAutomatically() {
        try {
            check(force = false, automatic = true)
        } catch (_: IOException) {
            // Foreground checks retry on the next visit. The background job has its own retry.
        } catch (_: IllegalArgumentException) {
            // An invalid release response can't be used.
        }
    }

    fun dismissNotification() = notifications.cancel(NOTIFICATION_ID)

    private fun notify(release: AppRelease) {
        if (cache.getString("notified_version", null) == release.version ||
            !NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (Build.VERSION.SDK_INT >= 26 &&
            notifications.getNotificationChannel(Channels.APP_UPDATES)?.importance == NotificationManager.IMPORTANCE_NONE) return

        val open = PendingIntent.getActivity(context, NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).setAction(OPEN_APP_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Channels.notification(context, Channels.APP_UPDATES)
            .setContentTitle(context.getString(R.string.app_update_available))
            .setContentText(context.getString(R.string.app_update_version, release.version))
            .setContentIntent(open)
            .addAction(0, context.getString(R.string.app_update_action), open)
            .setAutoCancel(true)
            .build()
        try {
            notifications.notify(NOTIFICATION_ID, notification)
            cache.edit { putString("notified_version", release.version) }
        } catch (_: SecurityException) {
            // Notification permission may have been revoked since checking it.
        }
    }

    suspend fun download(release: AppRelease): File = withContext(Dispatchers.IO) {
        installLock.withLock {
            val url = requireNotNull(release.apk)
            val dir = File(context.cacheDir, "app_update")
            dir.mkdirs()
            val apk = File(dir, "KernelPilot.apk")
            if (upgradeVersionCode(apk, release) != null) return@withLock apk
            val partial = File(dir, ".pending.apk")
            try {
                connect(url) { connection ->
                    if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("APK download failed")
                    connection.inputStream.use { input ->
                        partial.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var total = 0L
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > MAX_APK_BYTES) throw IOException("APK is too large")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                if (upgradeVersionCode(partial, release) == null) throw IOException("APK is not an update to this installation")
                if (!partial.renameTo(apk)) throw IOException("Could not save the update APK")
                apk
            } finally {
                partial.delete()
            }
        }
    }

    // Only Android 9-14 need an installer to supply the profile alongside the APK.
    suspend fun installWithProfile(apk: File, release: AppRelease): Boolean {
        if (Build.VERSION.SDK_INT !in 28..34) return false
        return withContext(Dispatchers.IO) {
            installLock.withLock {
                // A different download may have replaced the cache while the user was in Settings.
                val version = upgradeVersionCode(apk, release) ?: throw IOException("Update APK changed")
                val dm = UpdateDexMetadata.forApk(apk, Build.VERSION.SDK_INT, context.packageName, version)
                    ?: return@withLock false
                installUpdate(context, apk, dm)
                true
            }
        }
    }

    private fun upgradeVersionCode(file: File, release: AppRelease): Long? {
        if (!file.isFile) return null
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0) ?: return null
        if (info.packageName != context.packageName ||
            stableVersion(info.versionName.orEmpty()) != stableVersion(release.version)) return null
        return PackageInfoCompat.getLongVersionCode(info).takeIf { it > BuildConfig.VERSION_CODE }
    }

    private companion object {
        const val JOB_ID = 43
        const val NOTIFICATION_ID = 31
    }
}

private fun readRelease(url: String): GitHubRelease? = connect(url) { connection ->
    when (connection.responseCode) {
        HttpURLConnection.HTTP_NOT_FOUND -> null
        HttpURLConnection.HTTP_OK -> connection.inputStream.bufferedReader().use {
            AppJson.decodeFromString<GitHubRelease>(it.readText())
        }
        else -> throw IOException("Could not check the latest release")
    }
}

private inline fun <T> connect(url: String, read: (HttpURLConnection) -> T): T {
    val connection = URL(url).openConnection() as HttpURLConnection
    return try {
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("User-Agent", "KernelPilot/${BuildConfig.VERSION_NAME}")
        read(connection)
    } finally {
        connection.disconnect()
    }
}

class AppUpdateFileProvider : FileProvider()

class AppUpdateJob : JobService() {
    private var task: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        task = graph.scope.launch {
            val retry = try {
                graph.appUpdates.check(force = true, automatic = true)
                false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                true
            } catch (_: IllegalArgumentException) {
                false
            }
            ensureActive()
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        task?.cancel()
        return true
    }
}
