package io.github.kernelpilot.flash

import android.content.Context
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.data.AppJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class FlashStep { INSPECT, BACKUP, VERIFY_BACKUP, WRITE, VERIFY_WRITE, INSTALL }

data class FlashExecution(
    val step: FlashStep,
    val target: String? = null,
    val progress: Float? = null,
    val completed: Int = 0,
    val total: Int = 1,
) {
    val overall get() = ((completed + (progress ?: 0f)) / total).coerceIn(0f, 1f)
}

/** Live log + progress of a flashing operation; always persisted to flash_logs. */
class FlashLog(private val dir: File?) {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()
    private val _progress = MutableStateFlow<Float?>(null)
    val progress: StateFlow<Float?> = _progress.asStateFlow()
    private val _execution = MutableStateFlow<FlashExecution?>(null)
    val execution: StateFlow<FlashExecution?> = _execution.asStateFlow()
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun add(msg: String) = _lines.update { it + "[${stamp.format(Date())}] $msg" }
    // Inspection, a copy and verification per backup, then installation or write + readback.
    fun beginManual(target: String?, backups: Int, installer: Boolean) {
        val total = 1 + 2 * backups + if (installer) 1 else 2
        _execution.value = FlashExecution(FlashStep.INSPECT, target, total = total)
    }

    fun step(step: FlashStep, target: String? = null) {
        val previous = _execution.value
        _execution.value = if (previous == null || previous.total == 1) FlashExecution(step, target)
            else FlashExecution(step, target, completed = previous.completed + 1, total = previous.total)
    }

    fun stepProgress(p: Float?) { _execution.update { it?.copy(progress = p) } }

    fun progress(p: Float?, updateStep: Boolean = true) {
        _progress.value = p
        if (updateStep && p != null) stepProgress(p)
    }

    fun save(name: String): File? = runCatching {
        dir?.mkdirs()
        File(dir, "$name-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.log").apply { writeText(_lines.value.joinToString("\n")) }
    }.getOrNull()
}

@Serializable
data class BackupMeta(
    val id: String,
    val date: Long,
    val partition: String,
    val slot: String,
    val size: Long,
    val sha256: String,
    val kernel: String? = null,
    val device: String? = null,
    val headerVersion: Int? = null,
)

data class Check(val label: String, val ok: Boolean, val detail: String, val warning: Boolean = false)

class FlashException(msg: String) : Exception(msg)

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

/** A partition write in progress, persisted so an interrupted write is reported after a restart. */
@Serializable
data class FlashJournal(val partition: String, val path: String, val size: Long, val sha256: String, val started: Long)

/**
 * Backups, restoration and raw image flashing. Every destructive step is preceded by a verified
 * backup and followed by a readback hash comparison. Block writes are not atomic: if a write
 * fails midway the partition is in an unknown state and the log says so plainly.
 *
 * Everything root writes to a partition comes from app-private storage ([Context.getFilesDir]):
 * other apps cannot swap an image or a backup (and its hash) between verification and the write.
 */
class Flasher(private val context: Context, private val priv: Privileged) {
    val backupsDir: File get() = File(context.filesDir, "partition_backups")
    /** Backups of older versions, in shared storage: never restored directly; import re-verifies them first. */
    val legacyBackupsDir: File? get() = context.getExternalFilesDir(null)?.let { File(it, "partition_backups") }
    /** Logs are informational only and stay where the user can read them. */
    val logsDir: File get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "flash_logs")
    private val jobDir get() = File(context.filesDir, "flash/job").apply { mkdirs() }
    private val journalFile get() = File(context.filesDir, "flash/journal.json")
    private val journalLock = Any()
    private val backupRoot by lazy {
        backupsDir.also { root ->
            root.listFiles { file -> file.name.startsWith(".pending-") }?.forEach { it.deleteRecursively() }
        }
    }

    fun fileSha256(f: File) = f.inputStream().use { sha256(it, f.length()) }

    /** Rejects device-mapper (dynamic/logical) targets; this app only writes physical kernel partitions. */
    private suspend fun physicalPath(path: String): String? =
        priv.run("readlink -f ${q(path)}").out.firstOrNull()?.takeUnless { it.isBlank() || it.contains("/dm-") }

    private suspend fun isPhysical(path: String) = physicalPath(path) != null

    suspend fun backup(part: Partition, kernel: String?, log: FlashLog): BackupMeta = withContext(Dispatchers.IO) {
        log.step(FlashStep.BACKUP, part.fullName)
        val free = backupRoot.apply { mkdirs() }.usableSpace
        if (free < part.size + 64L * 1024 * 1024) throw FlashException("Not enough free storage for a ${part.size / 1_048_576} MiB backup")
        val stamp = "${part.fullName}-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}"
        val id = if (File(backupsDir, stamp).exists()) "$stamp-${UUID.randomUUID()}" else stamp
        val folder = File(backupsDir, id)
        check(folder.mkdir()) { "Could not create the backup directory" }
        try {
            writeMeta(folder, backupInto(folder, id, part, kernel, log, trackStep = true) { log.progress(it, updateStep = false) }).also {
                log.add("Backup saved: ${folder.path}")
            }
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw e
        } finally {
            log.progress(null)
        }
    }

    private suspend fun backupInto(
        dir: File, id: String, part: Partition, kernel: String?, log: FlashLog, trackStep: Boolean = false,
        progress: (Float) -> Unit,
    ): BackupMeta {
        val img = File(dir, "${part.fullName}.img")
        log.add("Backing up ${part.fullName} (${part.size / 1_048_576} MiB) from ${part.path}")
        val md = MessageDigest.getInstance("SHA-256")
        RootStream.read("dd if=${q(part.path)} bs=1048576") { input ->
            img.outputStream().use { out ->
                val buf = ByteArray(1 shl 20)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > part.size) throw FlashException("Partition size changed during backup")
                    out.write(buf, 0, n)
                    md.update(buf, 0, n)
                    val fraction = total.toFloat() / part.size
                    if (trackStep) log.stepProgress(fraction)
                    progress(0.5f * fraction)
                }
                if (total != part.size) throw FlashException("Backup read $total of ${part.size} bytes")
                out.fd.sync()
            }
        }
        val hash = md.digest().hex()
        if (trackStep) log.step(FlashStep.VERIFY_BACKUP, part.fullName)
        log.add("Verifying ${part.fullName} against the partition…")
        val dev = deviceSha256(part.path, part.size) {
            if (trackStep) log.stepProgress(it)
            progress(0.5f + 0.5f * it)
        }
        if (dev != hash) throw FlashException("Backup verification failed (hash mismatch)")
        log.add("${part.fullName} SHA-256 $hash")
        return BackupMeta(id, System.currentTimeMillis(), part.name, part.slot, part.size, hash, kernel,
            Partitions.prop("ro.product.device"), Images.parseFile(img).headerVersion)
    }

    internal suspend fun backupSet(
        name: String,
        parts: List<Partition>,
        kernel: String?,
        log: FlashLog,
        components: List<ExportableComponent> = emptyList(),
    ) = withContext(Dispatchers.IO) {
        val root = backupRoot.apply { mkdirs() }
        val total = parts.sumOf { it.size } + components.sumOf { it.size }
        if (root.usableSpace < total + 64L * 1024 * 1024) throw FlashException("Not enough free storage for this backup")
        val id = UUID.randomUUID().toString()
        val pending = File(root, ".pending-$id")
        check(pending.mkdir()) { "Could not create the backup directory" }
        try {
            var finished = 0L
            val images = parts.map { part ->
                val image = backupInto(pending, id, part, kernel, log) { progress ->
                    if (total > 0L) log.progress((finished + part.size * progress.toDouble()).toFloat() / total)
                }
                finished += part.size
                image
            }
            val savedComponents = components.map { component ->
                val dest = File(pending, component.suggestedFilename)
                require(dest.canonicalFile.parentFile == pending.canonicalFile)
                val kindName = component.kind.name.lowercase()
                log.add("Extracting ${component.fullName} $kindName (${component.size / 1_048_576} MiB)…")
                val sha = dest.outputStream().use { out ->
                    SlotImageInspector.exportComponent(component, out) { progress ->
                        if (total > 0L) log.progress((finished + component.size * progress.toDouble()).toFloat() / total)
                    }.also { out.fd.sync() }
                }
                finished += component.size
                log.add("${component.suggestedFilename} SHA-256 $sha")
                BackupComponentMeta(
                    partition = component.partitionName,
                    slot = component.partition?.slot ?: "",
                    kind = kindName,
                    filename = component.suggestedFilename,
                    compression = component.compression.label,
                    size = component.size,
                    sha256 = sha,
                )
            }
            BackupSet(id, name, System.currentTimeMillis(), images, savedComponents).writeTo(pending)
            check(pending.renameTo(File(root, id))) { "Could not save the backup" }
            log.add("Backup saved: ${File(root, id).path}")
        } finally {
            log.progress(null)
            pending.deleteRecursively()
        }
    }

    internal fun backupSets(): List<SavedBackup> = backupRoot.listFiles()?.mapNotNull { dir ->
        if (dir.name.startsWith('.')) return@mapNotNull null
        runCatching {
            val group = BackupSet.readFrom(dir)
                ?: AppJson.decodeFromString(BackupMeta.serializer(), File(dir, "backup.json").readText()).let(BackupSet::fromImage)
            SavedBackup(dir, group)
        }.getOrNull()
    }.orEmpty()

    internal suspend fun verifyImage(dir: File, meta: BackupMeta) = withContext(Dispatchers.IO) {
        val img = backupImage(dir, meta)
        if (!img.isFile) throw FlashException("Backup image missing")
        if (img.length() != meta.size || fileSha256(img) != meta.sha256) throw FlashException("Backup file is corrupted (size or SHA-256 mismatch)")
    }

    private fun writeMeta(dir: File, meta: BackupMeta): BackupMeta {
        File(dir, "backup.json").writeText(AppJson.encodeToString(BackupMeta.serializer(), meta)); return meta
    }

    fun legacyBackups(): List<Pair<File, BackupMeta>> {
        val root = legacyBackupsDir?.canonicalFile ?: return emptyList()
        return root.listFiles()?.mapNotNull { dir ->
            runCatching {
                check(dir.canonicalFile == dir && dir.isDirectory)
                val image = AppJson.decodeFromString(BackupMeta.serializer(), File(dir, "backup.json").readText())
                backupImage(dir, image)
                dir to image
            }.getOrNull()
        }?.sortedByDescending { it.second.date }.orEmpty()
    }

    internal fun backupImage(dir: File, meta: BackupMeta): File {
        val filename = "${meta.partition}${meta.slot}.img"
        require('/' !in filename)
        return File(dir, filename).also { require(it.canonicalFile.parentFile == dir.canonicalFile) }
    }

    internal fun backupComponentFile(dir: File, component: BackupComponentMeta): File {
        require('/' !in component.filename && '\\' !in component.filename && !component.filename.startsWith('.'))
        return File(dir, component.filename).also { require(it.canonicalFile.parentFile == dir.canonicalFile) }
    }

    /**
     * Copies a shared-storage backup into private storage after the user confirmed they trust it.
     * Its stored hash proves nothing about authenticity (it sat next to the image), but a mismatch
     * still reveals corruption, so the copy is re-hashed and must match.
     */
    suspend fun importLegacy(dir: File, meta: BackupMeta): BackupMeta = withContext(Dispatchers.IO) {
        val src = backupImage(dir, meta)
        if (dir.canonicalFile.parentFile != legacyBackupsDir?.canonicalFile ||
            !src.isFile ||
            meta.partition !in Partitions.KERNEL_PARTS + Partitions.BACKUP_ONLY ||
            meta.slot !in listOf("", "_a", "_b")
        ) throw FlashException("Invalid legacy backup")
        val root = backupRoot.apply { mkdirs() }
        val id = meta.id.takeIf { it == dir.name && !it.startsWith('.') && !File(root, it).exists() }
            ?: UUID.randomUUID().toString()
        val imported = meta.copy(id = id)
        val pending = File(root, ".pending-${UUID.randomUUID()}")
        check(pending.mkdir()) { "Could not create the backup directory" }
        try {
            val img = backupImage(pending, imported)
            src.inputStream().use { input -> img.outputStream().use { out -> input.copyTo(out, 1 shl 20); out.fd.sync() } }
            verifyImage(pending, imported)
            writeMeta(pending, imported)
            check(pending.renameTo(File(root, id))) { "Could not save the backup" }
            imported
        } finally {
            pending.deleteRecursively()
        }
    }

    /** Everything that must hold before writing [image] to [target]. All must pass. */
    suspend fun preflight(
        image: File,
        info: ImageInfo,
        target: Partition,
        backupEnabled: Boolean = true,
    ): List<Check> = withContext(Dispatchers.IO) {
        val checks = ArrayList<Check>()
        val tree = info.kind == ImageKind.DTB
        val embedded = tree && target.name != "dtb"
        val section = if (embedded) SlotImageInspector.embeddedTree(target) else null
        checks += if (tree) {
            Check("Device tree", (!embedded || section != null) && DeviceTree.validImage(image),
                if (embedded) "Replace the existing DTB inside ${target.fullName}" else "Dedicated DTB partition")
        } else if (target.name == "recovery") {
            Check("Image type", info.supportsRecovery, "Recovery requires an Android boot-format image containing a ramdisk")
        } else {
            Check("Image type", target.name in info.kind.partitions,
                if (info.kind.partitions.isEmpty()) "Unrecognised or unsupported image (${info.kind})" else "${info.kind} image for ${info.kind.partitions.joinToString("/")}")
        }
        checks += Check("Writable partition", target.name !in Partitions.BACKUP_ONLY, if (target.name in Partitions.BACKUP_ONLY) "${target.name} is backup-only" else target.fullName)
        val capacity = section?.size ?: target.size
        checks += Check(if (embedded) "Fits DTB section" else "Fits partition", info.size <= capacity,
            "${info.size} of $capacity bytes")
        val resolved = physicalPath(target.path)
        checks += Check("Physical partition", resolved != null, resolved ?: target.path)
        if (tree) {
            checks += Check("Verified boot", true,
                "Use a compatible tree on an unlocked device. Changing the DTB invalidates the original signature.",
                warning = true)
        } else {
            checks += headerCheck(target, info)
        }
        val copies = (if (backupEnabled) 1 else 0) + (if (embedded) 1 else 0)
        if (copies > 0) {
            checks += Check("Storage space", backupRoot.apply { mkdirs() }.usableSpace > target.size * copies + 64L * 1024 * 1024,
                "${backupsDir.usableSpace / 1_048_576} MiB free")
        }
        checks
    }

    private fun headerCheck(target: Partition, info: ImageInfo): Check {
        val current = runCatching {
            RootStream.read("dd if=${q(target.path)} bs=16384 count=1") { it.readBytes() }
        }.getOrNull()?.let { Images.parse(it, target.size) }
        val sameVersion = current == null || current.kind == ImageKind.UNKNOWN || current.headerVersion == info.headerVersion
        return Check("Header version", sameVersion,
            "Image v${info.headerVersion ?: "-"}, partition v${current?.headerVersion ?: "-"}" +
                if (current == null || current.kind == ImageKind.UNKNOWN) " (partition header unavailable)" else "",
            warning = info.headerVersion != null && (current == null || current.kind == ImageKind.UNKNOWN))
    }

    /** Never write a bare DTB over a boot image. Patch a private copy and verify the full write. */
    internal suspend fun flashEmbeddedTree(tree: File, target: Partition, log: FlashLog) = withContext(Dispatchers.IO) {
        require(target.name in setOf("boot", "vendor_boot", "vendor_kernel_boot") && isPhysical(target.path))
        val image = File(jobDir, "repacked.img")
        try {
            log.add("Preparing ${target.fullName} with the selected DTB…")
            RootStream.read("dd if=${q(target.path)} bs=1048576") { input ->
                image.outputStream().use { output ->
                    check(input.copyTo(output, 1 shl 20) == target.size) { "Incomplete boot image" }
                }
            }
            val component = SlotImageInspector.discoverFileExportables(image, target.name, target.fullName)
                .singleOrNull { it.kind == ComponentKind.DTB } ?: throw FlashException("DTB section unavailable")
            DeviceTree.replace(image, tree, component)
            flashImage(image, target, log)
        } finally {
            image.delete()
        }
    }

    /**
     * Writes [image] to [target] and verifies by readback. Caller must have passed preflight and
     * taken a backup. Not cancellable once started: a half-written partition is worse than waiting.
     *
     * The copy runs root-side (`dd` from the private file to the block device), so the data no
     * longer streams through this process. The root shell also leaves the app's cgroup when the
     * kernel allows it, so neither the cached-app freezer nor a kill of this process's group can
     * stop it midway; its result is written to a status file. This narrows, but cannot remove, the
     * dependence on this process: a root manager may still tie its shell to the requesting app.
     */
    suspend fun flashImage(image: File, target: Partition, log: FlashLog) = withContext(NonCancellable + Dispatchers.IO) {
        if (target.name in Partitions.BACKUP_ONLY) throw FlashException("${target.fullName} is backup-only: this app never writes it")
        if (!image.canonicalPath.startsWith(context.filesDir.canonicalPath + "/"))
            throw FlashException("Refusing to write an image outside private storage")
        log.step(FlashStep.WRITE, target.fullName)
        val hash = fileSha256(image)
        log.add("Image SHA-256 $hash")
        log.add("Writing ${image.length()} bytes to ${target.fullName} (${target.path})")
        log.progress(null)
        val status = File(jobDir, "status").apply { delete() }
        val err = File(jobDir, "stderr").apply { delete() }
        writeJournal(FlashJournal(target.fullName, target.path, image.length(), hash, System.currentTimeMillis()))
        // Only a process death leaves the journal behind; outcomes seen here are reported live and logged.
        try { writeAndVerify(image, target, hash, status, err, log) } finally { clearJournal() }
    }

    private fun writeAndVerify(image: File, target: Partition, hash: String, status: File, err: File, log: FlashLog) {
        val script = DETACH + "dd if=${q(image.absolutePath)} of=${q(target.path)} bs=1048576 conv=fsync 2>${q(err.absolutePath)}; rc=\$?; sync; " +
            "echo \$rc > ${q(status.absolutePath)}.tmp && mv ${q(status.absolutePath)}.tmp ${q(status.absolutePath)}; exit \$rc"
        val code = runCatching { RootStream.run(script) }.getOrElse { -1 }
        val rc = status.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: code
        if (rc != 0) {
            log.add("WRITE FAILED (exit $rc): ${err.takeIf { it.exists() }?.readText()?.trim().orEmpty()}")
            log.add("The partition may be partially written. Restore the backup before rebooting.")
            throw FlashException("Write failed (exit $rc)")
        }
        log.step(FlashStep.VERIFY_WRITE, target.fullName)
        log.add("Verifying written data…")
        val dev = deviceSha256(target.path, image.length()) { log.progress(it) }
        log.progress(null)
        if (dev != hash) {
            log.add("VERIFICATION FAILED: device hash $dev")
            log.add("The write finished but the partition does not match the image. Restore the backup before rebooting.")
            throw FlashException("Readback verification failed")
        }
        log.add("Verified. ${target.fullName} now matches the image.")
    }

    /** Restores a private backup with the same safety checks as flashing. */
    suspend fun restore(dir: File, meta: BackupMeta, layout: PartitionLayout, log: FlashLog) =
        restoreSet(dir, listOf(meta), layout, log)

    internal suspend fun restoreSet(
        dir: File, images: List<BackupMeta>, layout: PartitionLayout, log: FlashLog,
    ) = withContext(Dispatchers.IO) {
        // Validate every selected image and target before the first partition write.
        val checked = images.map { prepareRestore(dir, it, layout, log) }
        for ((image, target) in checked) flashImage(image, target, log)
    }

    private suspend fun prepareRestore(
        dir: File, meta: BackupMeta, layout: PartitionLayout, log: FlashLog,
    ): Pair<File, Partition> {
        if (meta.partition in Partitions.BACKUP_ONLY) throw FlashException("${meta.partition} is backup-only: this app never writes it")
        if (dir.canonicalFile.parentFile != backupsDir.canonicalFile) throw FlashException("Only backups in private storage can be restored; import it first")
        val img = backupImage(dir, meta)
        log.add("Checking backup for ${meta.partition}${meta.slot}…")
        verifyImage(dir, meta)
        val target = layout.find(meta.partition, meta.slot) ?: throw FlashException("Partition ${meta.partition}${meta.slot} not found")
        if (target.size != meta.size) throw FlashException("Partition size changed (${target.size} vs ${meta.size})")
        if (!isPhysical(target.path)) throw FlashException("Target is not a physical partition")
        return img to target
    }

    private fun writeJournal(j: FlashJournal) = synchronized(journalLock) {
        journalFile.parentFile?.mkdirs()
        val tmp = File(journalFile.path + ".tmp")
        tmp.outputStream().use { it.write(AppJson.encodeToString(FlashJournal.serializer(), j).toByteArray()); it.fd.sync() }
        tmp.renameTo(journalFile)
    }
    private fun clearJournal() = synchronized(journalLock) { journalFile.delete() }

    /** A write that started but was never confirmed (the app died during it), with its root-side exit code if it finished. */
    fun interrupted(): Pair<FlashJournal, Int?>? {
        val j = runCatching { AppJson.decodeFromString(FlashJournal.serializer(), journalFile.readText()) }.getOrNull() ?: return null
        return j to runCatching { File(jobDir, "status").readText().trim().toIntOrNull() }.getOrNull()
    }

    /** Compares the partition with the interrupted write's image hash; true when the write completed intact. */
    suspend fun verifyInterrupted(j: FlashJournal): Boolean = withContext(Dispatchers.IO) { deviceSha256(j.path, j.size) == j.sha256 }

    fun dismissInterrupted(expected: FlashJournal? = null) = synchronized(journalLock) {
        if (expected == null || interrupted()?.first == expected) clearJournal()
    }

    /**
     * Runs an AnyKernel3 package (validated with [AnyKernel.inspect]) the way recoveries do:
     * update-binary under the package's own busybox, inside a private tmpfs. AK3 targets the
     * active slot; this app does not fake the slot to flash the inactive one.
     */
    suspend fun flashAk3(zip: File, inspection: Ak3Check.Valid, log: FlashLog): Boolean = withContext(Dispatchers.IO) {
        inspection.verifyUnchanged(zip)
        log.step(FlashStep.INSTALL)
        val work = File(context.filesDir, "ak3").apply { deleteRecursively(); mkdirs() }
        java.util.zip.ZipFile(zip).use { z ->
            for ((entry, name) in listOf("tools/busybox" to "busybox", "META-INF/com/google/android/update-binary" to "update-binary")) {
                z.getInputStream(z.getEntry(entry)).use { i -> File(work, name).outputStream().use { i.copyTo(it) } }
            }
        }
        val f = work.absolutePath
        val script = """
            F=${q(f)}; Z=${q(zip.absolutePath)}; TMP=${'$'}F/tmp
            chmod 755 ${'$'}F/busybox ${'$'}F/update-binary; chown 0:0 ${'$'}F/busybox ${'$'}F/update-binary
            ${'$'}F/busybox umount ${'$'}TMP 2>/dev/null; rm -rf ${'$'}TMP; mkdir -p ${'$'}TMP
            ${'$'}F/busybox mount -t tmpfs -o noatime tmpfs ${'$'}TMP || { echo "tmpfs mount failed"; exit 1; }
            AKHOME=${'$'}TMP/anykernel ${'$'}F/busybox ash ${'$'}F/update-binary 3 1 "${'$'}Z" 2>&1
            RC=${'$'}?
            ${'$'}F/busybox umount ${'$'}TMP; rm -rf ${'$'}TMP ${'$'}F/busybox ${'$'}F/update-binary
            echo "__AK3_RC=${'$'}RC"
        """.trimIndent()
        log.add("Running AnyKernel3 installer…")
        // A long privileged job in its own shell: monitoring reads can neither delay nor kill it.
        val r = priv.runLong(DETACH + script, timeoutMs = 10 * 60_000L) { line ->
            val t = line.removePrefix("ui_print").trim()
            if (t.isNotBlank() && !t.startsWith("__AK3_RC=")) log.add(t)
        }
        val rc = r.out.lastOrNull { it.startsWith("__AK3_RC=") }?.removePrefix("__AK3_RC=")?.toIntOrNull()
        work.deleteRecursively()
        val success = r.ok && rc == 0
        when {
            !r.ok -> log.add("AnyKernel3 shell failed (exit ${r.code}).")
            rc == null -> log.add("AnyKernel3 did not report an exit status.")
            rc != 0 -> log.add("AnyKernel3 failed (exit $rc).")
            else -> log.add("AnyKernel3 finished successfully.")
        }
        success
    }

    fun reboot(target: String? = null) = runCatching { RootStream.write("svc power reboot ${target ?: ""} || reboot ${target ?: ""}") {} }

    companion object {
        /**
         * Script preamble for partition-writing jobs: ignore hangups and broken pipes (the app may go
         * away) and move out of the app's cgroup, which Android freezes when the app is cached and
         * kills as a group when the app dies. Harmless where not permitted.
         */
        const val DETACH = "trap '' HUP PIPE; for c in /sys/fs/cgroup/cgroup.procs /acct/cgroup.procs; do " +
            "[ -e \"\$c\" ] && echo \$\$ > \"\$c\" 2>/dev/null && break; done; "

        /**
         * SHA-256 of exactly the first [length] bytes of [path], read as root. `dd` reads whole MiB
         * blocks, so up to 1 MiB more arrives; it is drained rather than left in the pipe, where
         * closing early would kill dd with SIGPIPE (exit 141) and fail a good write.
         */
        internal fun deviceSha256(path: String, length: Long, onProgress: (Float) -> Unit = {}): String {
            val blocks = (length + 1_048_575) / 1_048_576
            return RootStream.read("dd if=${q(path)} bs=1048576 count=$blocks") { input ->
                sha256(input, length, onProgress).also { val buf = ByteArray(1 shl 16); while (input.read(buf) >= 0) Unit }
            }
        }

        /** Hash of exactly [limit] bytes; a stream that ends early is an error, never a shorter hash. */
        internal fun sha256(input: InputStream, limit: Long, onProgress: (Float) -> Unit = {}): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 20)
            var left = limit
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                md.update(buf, 0, n); left -= n
                onProgress(1f - left.toFloat() / limit)
            }
            if (left != 0L) throw FlashException("Short read: ${limit - left} of $limit bytes")
            return md.digest().hex()
        }
    }
}
