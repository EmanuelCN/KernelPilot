package io.github.kernelpilot.flash

import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.app.NotificationCompat
import io.github.kernelpilot.AppGraph
import io.github.kernelpilot.R
import io.github.kernelpilot.boot.Channels
import io.github.kernelpilot.data.AppJson
import io.github.kernelpilot.data.KernelSource
import io.github.kernelpilot.data.KernelSourceConfig
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.graph
import io.github.kernelpilot.initGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val configLock = Mutex()
    private var configGeneration = 0L
    private val lenient = Json { ignoreUnknownKeys = true }
    private val checksumPattern = Regex("^[0-9a-fA-F]{64}$")
    val imagePartitions = ImageKind.entries.flatMap { it.partitions }
    const val CONFIG_LIMIT_BYTES = 64L * 1024
    const val DOWNLOAD_LIMIT_BYTES = 512L * 1024 * 1024

    fun isHttps(value: String) = value.startsWith("https://")
    fun isChecksum(value: String) = checksumPattern.matches(value)
    fun downloadsDir(context: Context) = File(context.filesDir, "downloads")

    suspend fun import(context: Context, uri: Uri): KernelConfigFile = withContext(Dispatchers.IO) {
        val text = context.contentResolver.openInputStream(uri)?.use {
            it.readNBytesCompat(CONFIG_LIMIT_BYTES).decodeToString()
        } ?: error("Configuration could not be opened")
        parse(text).getOrThrow().also { saveImported(it) }
    }

    fun parse(json: String): Result<KernelConfigFile> = runCatching {
        validate(lenient.decodeFromString(KernelConfigFile.serializer(), json))
    }

    fun validate(cfg: KernelConfigFile): KernelConfigFile {
        val k = cfg.kernel
        require(k.name.isNotBlank()) { "kernel.name is required" }
        require(k.version.isNotBlank()) { "kernel.version is required" }
        require(isHttps(k.url)) { "kernel.url must use https" }
        require(cfg.configUrl == null || isHttps(cfg.configUrl)) { "configUrl must use https" }
        require(k.type == "ak3" || k.type == "image") { "kernel.type must be \"ak3\" or \"image\"" }
        require(k.type != "image" || k.partition in imagePartitions) { "kernel.partition must name a kernel partition" }
        require(k.sha256 == null || isChecksum(k.sha256)) { "kernel.sha256 must be 64 hex characters" }
        return cfg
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

    suspend fun fetch(url: String, maxBytes: Long = CONFIG_LIMIT_BYTES): String = withContext(Dispatchers.IO) {
        require(isHttps(url)) { "Only https is allowed" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            c.inputStream.use { i -> String(i.readNBytesCompat(maxBytes)) }
        } finally { c.disconnect() }
    }

    /** Downloads to [dest], verifying sha256 when the config provides one. */
    suspend fun download(k: KernelSource, dest: File, onProgress: (Float?) -> Unit): File = withContext(Dispatchers.IO) {
        require(isHttps(k.url)) { "Only https is allowed" }
        val c = URL(k.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val len = c.contentLengthLong
            if (len > DOWNLOAD_LIMIT_BYTES) error("File too large")
            val md = MessageDigest.getInstance("SHA-256")
            dest.parentFile?.mkdirs()
            c.inputStream.use { i -> dest.outputStream().use { o ->
                val buf = ByteArray(1 shl 16); var total = 0L
                while (true) {
                    val n = i.read(buf); if (n < 0) break
                    o.write(buf, 0, n); md.update(buf, 0, n); total += n
                    if (total > DOWNLOAD_LIMIT_BYTES) error("File too large")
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
        val (kernel, url, generation) = configLock.withLock {
            val k = store.value.kernel ?: return false
            Triple(k, withContext(Dispatchers.IO) { configUrl(store.value) }, configGeneration)
        }
        val latest = if (url == null) kernel else parse(fetch(url)).getOrThrow().kernel
        val available = withContext(Dispatchers.IO) { !isInstalled(latest) }
        return configLock.withLock {
            if (generation != configGeneration) return@withLock false
            store.update { it.copy(kernel = latest, lastCheck = System.currentTimeMillis(), updateAvailable = available) }
            available
        }
    }

    private fun configUrl(config: KernelSourceConfig, context: Context = graph.app): String? =
        (config.configUrl ?: runCatching { File(context.filesDir, "kernel_config_url").readText().trim() }.getOrNull())
            ?.ifBlank { null }

    internal suspend fun exportConfiguration(target: AppGraph): Pair<KernelSource?, String?> =
        configLock.withLock {
            val config = target.kernelSource.value
            config.kernel to configUrl(config, target.app).takeIf { config.kernel != null }
        }

    internal suspend fun restoreConfiguration(
        kernel: KernelSource?, url: String?, target: AppGraph = graph,
    ) = configLock.withLock {
        val available = kernel != null && !isInstalled(kernel)
        target.kernelSource.restore { KernelSourceConfig(kernel = kernel, updateAvailable = available, configUrl = url.orEmpty()) }
        configGeneration++
    }

    suspend fun saveImported(cfg: KernelConfigFile) = withContext(Dispatchers.IO) {
        restoreConfiguration(cfg.kernel, cfg.configUrl)
    }

    suspend fun removeImported(context: Context) {
        withContext(Dispatchers.IO) { restoreConfiguration(null, null) }
        graph.settings.set(Settings.dailyKernelCheck, false)
        schedule(context, false)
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
