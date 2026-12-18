package io.github.kernelpilot.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.kernelpilot.data.Settings
import io.github.kernelpilot.flash.Ak3Check
import io.github.kernelpilot.flash.AnyKernel
import io.github.kernelpilot.flash.Check
import io.github.kernelpilot.flash.FlashException
import io.github.kernelpilot.flash.FlashOps
import io.github.kernelpilot.flash.ImageInfo
import io.github.kernelpilot.flash.ImageKind
import io.github.kernelpilot.flash.Images
import io.github.kernelpilot.flash.Partition
import io.github.kernelpilot.flash.PartitionLayout
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.flash.SlotImageInspector
import io.github.kernelpilot.graph
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** A downloaded update handed off from the Flasher menu. */
internal data class DownloadedFlash(val file: File, val type: String, val partition: String?)
internal object PendingFlash { var download: DownloadedFlash? = null }

// AnyKernel installers may select device variants from the ZIPFILE basename.
internal fun stagedInput(filesDir: File, displayName: String): File {
    val name = displayName.substringAfterLast('/').substringAfterLast('\\')
    require(name.isNotBlank() && name != "." && name != ".." && name.none(Char::isISOControl)) {
        "Invalid package filename"
    }
    val directory = File(filesDir, "flash/input")
    // Older versions used the directory path itself as the input file.
    if (directory.exists()) check(directory.deleteRecursively()) { "Could not replace the previous input" }
    check(directory.mkdirs()) { "Could not prepare private storage" }
    return File(directory, name)
}

internal sealed interface Picked {
    val name: String
    data class Image(
        val file: File,
        override val name: String,
        val info: ImageInfo,
        val partitions: List<String>,
        val treeTargets: List<Partition> = emptyList(),
    ) : Picked {
        fun targets(layout: PartitionLayout?) = layout?.partitions?.filter {
            if (info.kind == ImageKind.DTB) it in treeTargets else it.name in partitions
        }.orEmpty()

        fun defaultTarget(layout: PartitionLayout?): Partition? {
            // Boot and recovery can share a header. Require deliberate selection in that case.
            val targets = targets(layout)
            if (targets.any { it.name == "recovery" } || targets.map { it.name }.distinct().size > 1) return null
            return targets.firstOrNull { it.slot == layout?.activeSlot }
                ?: targets.singleOrNull { it.slot.isEmpty() }
        }
    }

    data class Ak3(val file: File, override val name: String, val size: Long, val inspection: Ak3Check.Valid, val deviceOk: Boolean) : Picked {
        val info get() = inspection.info
    }
    data class Invalid(override val name: String, val reason: String) : Picked
}

internal data class FlashUi(
    val layout: PartitionLayout? = null,
    val layoutError: Boolean = false,
    val inspecting: Boolean = false,
    val copyProgress: Float? = null,
    val picked: Picked? = null,
    val target: Partition? = null,
    val checking: Boolean = false,
    val checks: List<Check> = emptyList(),
    val confirming: Boolean = false,
    val confirmReboot: Boolean = false,
    val busy: Boolean = false,
) {
    val canFlash get() = !checking && checks.isNotEmpty() && checks.all { it.ok }
}

internal fun PartitionLayout.anyKernelBackupTargets() =
    partitions.filter { it.slot == activeSlot && it.name in setOf("boot", "init_boot", "vendor_boot", "dtbo") }

internal class FlashViewModel : ViewModel() {
    private val flasher = graph.flasher
    private val _ui = MutableStateFlow(FlashUi())
    val ui = _ui.asStateFlow()
    val operations = graph.flashOps.current
    private var checking: Job? = null

    init {
        viewModelScope.launch {
            val layout = Partitions.discover(graph.priv)
            _ui.value = _ui.value.copy(layout = layout, layoutError = layout == null)
            PendingFlash.download?.let { download ->
                PendingFlash.download = null
                if (operations.value?.running != true) {
                    inspect(download.file.name) { readPackage(download.file, download.file.name, download) }
                }
            }
        }
    }

    fun pick(uri: Uri) {
        if (_ui.value.inspecting || operations.value?.running == true) return
        viewModelScope.launch {
            inspect(uri.lastPathSegment ?: "File") {
                val resolver = graph.app.contentResolver
                var size = 0L
                val name = runCatching {
                    resolver.query(uri, null, null, null, null)
                        ?.use { cursor ->
                            if (!cursor.moveToFirst()) return@use null
                            val display = cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                            size = runCatching { cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)) }.getOrDefault(0L)
                            display
                        }
                }.getOrNull() ?: uri.lastPathSegment ?: "File"
                val dest = stagedInput(graph.app.filesDir, name)
                try {
                    val stream = resolver.openInputStream(uri) ?: error("File could not be opened")
                    stream.use { input ->
                        dest.outputStream().use { output ->
                            val buffer = ByteArray(256 * 1024)
                            var copied = 0L
                            var percent = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                copied += count
                                if (size > 0) {
                                    val next = (100 * copied / size).coerceAtMost(100).toInt()
                                    if (next != percent) {
                                        percent = next
                                        _ui.update { it.copy(copyProgress = next / 100f) }
                                    }
                                }
                            }
                        }
                    }
                    check(dest.length() > 0) { "The file is empty" }
                    readPackage(dest, name)
                } catch (e: Exception) {
                    dest.delete()
                    throw e
                }
            }
        }
    }

    private suspend fun inspect(name: String, inspectFile: () -> Picked) {
        checking?.cancel()
        reset()
        _ui.value = _ui.value.copy(inspecting = true)
        val picked = try {
            withContext(Dispatchers.IO) { inspectFile() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Picked.Invalid(name, e.message ?: "Could not read the file")
        }
        val s = _ui.value
        _ui.value = s.copy(inspecting = false, picked = picked, target = (picked as? Picked.Image)?.defaultTarget(s.layout))
        runChecks()
    }

    private fun readPackage(f: File, name: String, download: DownloadedFlash? = null): Picked {
        val zip = f.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }
        if (download != null && zip != (download.type == "ak3")) {
            return Picked.Invalid(name, "The file does not match the configured package type.")
        }
        if (!zip && name.endsWith(".zip", ignoreCase = true)) return Picked.Invalid(name, "Invalid ZIP header")
        if (zip) {
            return when (val c = AnyKernel.inspect(f)) {
                is Ak3Check.Invalid -> Picked.Invalid(name, c.reason)
                is Ak3Check.Valid -> {
                    val names = listOf("ro.product.device", "ro.build.product", "ro.product.vendor.device", "ro.product.name")
                        .map(Partitions::prop).filter(String::isNotBlank)
                    Picked.Ak3(f, name, f.length(), c, AnyKernel.deviceMatches(c.info, names))
                }
            }
        }
        val info = if (download == null) Images.manualImage(f, name) else Images.parseFile(f)
        if (info.kind == ImageKind.DTB && download == null && !Images.isRecoveryName(name)) {
            val exported = Regex("""dtb-(boot|vendor_boot|vendor_kernel_boot|dtb)(?:_[ab])?\.img""")
                .matchEntire(name.lowercase())?.groupValues?.get(1)
            val targets = _ui.value.layout?.partitions.orEmpty().filter {
                (exported == null || it.name == exported) &&
                    (it.name == "dtb" || SlotImageInspector.embeddedTree(it) != null)
            }
            return Picked.Image(f, name, info, targets.map { it.name }.distinct(), targets)
        }
        val partitions = if (download == null) Images.manualPartitions(info, name)
            else info.kind.partitions.filter { it == download.partition }
        return when {
            partitions.isNotEmpty() -> Picked.Image(f, name, info, partitions)
            download != null -> Picked.Invalid(name, "Image format does not match the configured partition (${download.partition}).")
            Images.isRecoveryName(name) -> Picked.Invalid(name, "Recovery requires an Android boot-format image containing a ramdisk.")
            else -> Picked.Invalid(name, "Unsupported image (${info.kind}). Select an image for a supported partition.")
        }
    }

    fun choose(partition: Partition) {
        val s = _ui.value
        if (!s.confirming && partition != s.target && partition in (s.picked as? Picked.Image)?.targets(s.layout).orEmpty()) {
            _ui.value = s.copy(target = partition, checks = emptyList())
            runChecks()
        }
    }

    fun runChecks() {
        checking?.cancel()
        val s = _ui.value
        if (s.picked !is Picked.Ak3 && (s.picked !is Picked.Image || s.target == null)) return
        _ui.value = s.copy(checking = true, checks = emptyList())
        checking = viewModelScope.launch {
            val backupEnabled = graph.settings.get(Settings.flashAutoBackup)
            val checks = try {
                checksFor(s, backupEnabled)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                listOf(Check("Preflight", false, e.message ?: "Could not check the target"))
            }
            _ui.value = _ui.value.copy(checking = false, checks = checks)
        }
    }

    private suspend fun checksFor(s: FlashUi, backupEnabled: Boolean): List<Check> = when (val p = s.picked) {
        is Picked.Image -> flasher.preflight(p.file, p.info, requireNotNull(s.target), backupEnabled)
        is Picked.Ak3 -> buildList {
            add(Check("AnyKernel3 package", true, p.info.kernelString ?: p.name))
            add(Check("Device check", p.deviceOk,
                if (p.info.deviceCheck) "Supports: ${p.info.devices.joinToString()}" else "Package does not restrict devices",
                warning = !p.info.deviceCheck))
            add(Check("Root", graph.priv.ensure(), "Required to run the installer"))
            add(Check("Partitions found", s.layout != null, s.layout?.byNameDir ?: "Partition layout unavailable"))
            if (backupEnabled) {
                val backupTargets = s.layout?.anyKernelBackupTargets().orEmpty()
                add(Check("Backup targets", backupTargets.isNotEmpty(),
                    backupTargets.joinToString { it.fullName }.ifEmpty { "No supported targets on the active slot" }))
            }
        }
        else -> error("Nothing to flash")
    }

    fun confirm(rebootAfter: Boolean = false) {
        val s = _ui.value
        if (s.canFlash && operations.value?.running != true) {
            _ui.value = s.copy(confirming = true, confirmReboot = rebootAfter, busy = false)
        }
    }

    fun cancel() { _ui.value = _ui.value.copy(confirming = false, confirmReboot = false) }

    fun run(backupEnabled: Boolean, rebootAfter: Boolean = _ui.value.confirmReboot, direct: Boolean = false) {
        val s = _ui.value
        if ((!direct && !s.confirming) || !s.canFlash) return
        val layout = s.layout ?: return
        val picked = s.picked ?: return
        val target = s.target?.fullName ?: layout.activeSlot.takeIf(String::isNotEmpty)?.uppercase()?.removePrefix("_")
        val kernel = System.getProperty("os.version")
        val started = graph.flashOps.launch(
            KIND, graph.app.getString(io.github.kernelpilot.R.string.nav_flasher),
            recoveryImage = s.target?.name == "recovery",
            manualTarget = FlashOps.ManualTarget(picked.name, target, picked is Picked.Ak3, backup = backupEnabled, rebootAfter = rebootAfter),
            onSuccess = if (rebootAfter) ({ withContext(Dispatchers.IO) { flasher.reboot() } }) else null,
        ) { log ->
            val backups = when {
                !backupEnabled -> emptyList()
                picked is Picked.Ak3 -> layout.anyKernelBackupTargets()
                else -> listOfNotNull(s.target)
            }
            log.beginManual(s.target?.fullName, backups.size, picked is Picked.Ak3)
            log.add("Inspecting ${picked.name}…")
            // Recheck the selected target before backup/write in case root or storage changed during review.
            val results = checksFor(s, backupEnabled)
            results.forEach { log.add("${it.label}: ${it.detail}") }
            val failures = results.filterNot(Check::ok)
            if (failures.isNotEmpty()) throw FlashException(failures.joinToString("\n") { "${it.label}: ${it.detail}" })
            if (backupEnabled) backups.forEach { flasher.backup(it, kernel, log) }
            else log.add("Automatic backup disabled; skipping backup.")
            when (picked) {
                is Picked.Image -> {
                    val t = requireNotNull(s.target)
                    if (picked.info.kind == ImageKind.DTB && t.name != "dtb") {
                        flasher.flashEmbeddedTree(picked.file, t, log)
                    } else flasher.flashImage(picked.file, t, log)
                }
                is Picked.Ak3 -> {
                    if (!flasher.flashAk3(picked.file, picked.inspection, log)) throw FlashException("AnyKernel3 installer failed")
                }
                else -> throw FlashException("Nothing to flash")
            }
            if (rebootAfter) log.add("Flash complete. Rebooting…")
        }
        _ui.value = s.copy(confirming = false, confirmReboot = false, busy = !started)
    }

    fun reset() {
        checking?.cancel()
        if (operations.value?.kind == KIND) graph.flashOps.acknowledge()
        _ui.value = FlashUi(layout = _ui.value.layout, layoutError = _ui.value.layoutError)
    }

    fun reboot(target: String? = null) {
        viewModelScope.launch(Dispatchers.IO) { flasher.reboot(target) }
    }

    companion object { const val KIND = "flash" }
}
