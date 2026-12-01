package io.github.kernelpilot.flash

import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import androidx.core.app.NotificationCompat
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Kernel download configurations: a developer publishes a small JSON file describing the
 * latest build; users import it once and can then check, download and flash updates.
 * Only HTTPS is accepted. Network use is always user-initiated or the opt-in daily check.
 */
@Serializable
data class KernelConfigFile(val schema: Int = 1, val configUrl: String? = null, val kernel: KernelSource)

object KernelUpdates {
    private val lenient = Json { ignoreUnknownKeys = true }

    fun parse(json: String): Result<KernelConfigFile> = runCatching {
        val cfg = lenient.decodeFromString(KernelConfigFile.serializer(), json)
        val k = cfg.kernel
        require(k.name.isNotBlank()) { "kernel.name is required" }
        require(k.version.isNotBlank()) { "kernel.version is required" }
        require(k.url.startsWith("https://")) { "kernel.url must use https" }
        require(cfg.configUrl == null || cfg.configUrl.startsWith("https://")) { "configUrl must use https" }
        require(k.type == "ak3" || k.type == "image") { "kernel.type must be \"ak3\" or \"image\"" }
        require(k.type != "image" || k.partition in ImageKind.entries.flatMap { it.partitions }) { "kernel.partition must name a kernel partition" }
        require(k.sha256 == null || k.sha256.matches(Regex("^[0-9a-fA-F]{64}$"))) { "kernel.sha256 must be 64 hex characters" }
        cfg
    }

    fun template(): String = AppJson.encodeToString(KernelConfigFile.serializer(), KernelConfigFile(
        configUrl = "https://example.org/kernel/config.json",
        kernel = KernelSource(name = "My Kernel", version = "r42", url = "https://example.org/kernel/MyKernel-r42-AK3.zip",
            sha256 = "0".repeat(64), type = "ak3", changelogUrl = "https://example.org/kernel/changelog", date = "2026-11-24"),
    ))

    /** The installed kernel matches when its release/version string names the advertised version. */
    fun isInstalled(k: KernelSource): Boolean =
        versionMatches((System.getProperty("os.version") ?: "") + " " + (runCatching { File("/proc/version").readText() }.getOrDefault("")), k.version)

    /**
     * True when [version] appears in [running] as a whole token: not preceded by a letter, digit or
     * '.', and not followed by a digit or a '.'+digit. So "r4" matches "5.10.198-MyKernel-r4" and
     * "...-r4-gki" but not "r42", and "12" does not match "5.12" or "120". Custom names are not
     * assumed to be semantic versions; the advertised string is matched literally (escaped).
     */
    fun versionMatches(running: String, version: String): Boolean {
        val v = version.trim()
        if (v.isEmpty()) return false
        return Regex("(?<![A-Za-z0-9.])" + Regex.escape(v) + "(?![0-9]|\\.[0-9])").containsMatchIn(running)
    }

    suspend fun fetch(url: String, maxBytes: Long = 64 * 1024): String = withContext(Dispatchers.IO) {
        require(url.startsWith("https://")) { "Only https is allowed" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            c.inputStream.use { i -> String(i.readNBytesCompat(maxBytes)) }
        } finally { c.disconnect() }
    }

    /** Downloads to [dest], verifying sha256 when the config provides one. */
    suspend fun download(k: KernelSource, dest: File, onProgress: (Float?) -> Unit): File = withContext(Dispatchers.IO) {
        require(k.url.startsWith("https://")) { "Only https is allowed" }
        val c = URL(k.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val len = c.contentLengthLong
            if (len > 512L * 1024 * 1024) error("File too large")
            val md = MessageDigest.getInstance("SHA-256")
            dest.parentFile?.mkdirs()
            c.inputStream.use { i -> dest.outputStream().use { o ->
                val buf = ByteArray(1 shl 16); var total = 0L
                while (true) {
                    val n = i.read(buf); if (n < 0) break
                    o.write(buf, 0, n); md.update(buf, 0, n); total += n
                    if (total > 512L * 1024 * 1024) error("File too large")
                    onProgress(if (len > 0) total.toFloat() / len else null)
                }
            } }
            val hash = md.digest().hex()
            if (k.sha256 != null && !hash.equals(k.sha256, true)) { dest.delete(); error("Checksum mismatch: expected ${k.sha256}, got $hash") }
            dest
        } finally { c.disconnect(); onProgress(null) }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0L
        while (true) { val n = read(buf); if (n < 0) break; total += n; if (total > max) error("Response too large"); out.write(buf, 0, n) }
        return out.toByteArray()
    }

    /** Refreshes the stored config from configUrl (if any) and records whether an update is available. */
    suspend fun check(): Boolean {
        val store = graph.kernelSource
        var k = store.value.kernel ?: return false
        storedConfigUrl?.let { k = parse(fetch(it)).getOrThrow().kernel }
        val available = !isInstalled(k)
        store.update { it.copy(kernel = k, lastCheck = System.currentTimeMillis(), updateAvailable = available) }
        return available
    }

    /** configUrl is kept next to the config (separate file so the persisted model stays simple). */
    private val storedConfigUrl: String? get() = runCatching { File(graph.app.filesDir, "kernel_config_url").readText().trim().ifBlank { null } }.getOrNull()

    suspend fun saveImported(cfg: KernelConfigFile) {
        withContext(Dispatchers.IO) { File(graph.app.filesDir, "kernel_config_url").writeText(cfg.configUrl ?: "") }
        graph.kernelSource.update { it.copy(kernel = cfg.kernel, updateAvailable = !isInstalled(cfg.kernel)) }
    }

    fun schedule(ctx: Context, enabled: Boolean) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (!enabled) { js.cancel(JOB_ID); return }
        js.schedule(JobInfo.Builder(JOB_ID, ComponentName(ctx, KernelCheckJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(24 * 3_600_000L).setPersisted(true).build())
    }

    const val JOB_ID = 42
}

class KernelCheckJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        initGraph(this)
        graph.scope.launch {
            val available = runCatching { KernelUpdates.check() }.getOrDefault(false)
            if (available) {
                Channels.ensure(this@KernelCheckJob)
                val k = graph.kernelSource.value.kernel
                val n = NotificationCompat.Builder(this@KernelCheckJob, Channels.ALERTS).setSmallIcon(R.drawable.ic_stat_chip)
                    .setContentTitle(getString(R.string.kernel_update_title)).setContentText("${k?.name} ${k?.version}")
                    .setContentIntent(Channels.openApp(this@KernelCheckJob)).setAutoCancel(true).build()
                runCatching { getSystemService(NotificationManager::class.java).notify(30, n) }
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
