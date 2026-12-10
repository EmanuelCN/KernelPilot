package io.github.kernelpilot.flash

import androidx.core.util.AtomicFile
import io.github.kernelpilot.data.AppJson
import kotlinx.serialization.Serializable
import java.io.File
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Serializable
data class BackupComponentMeta(
    val partition: String,
    val slot: String,
    val kind: String,
    val filename: String,
    val compression: String,
    val size: Long,
    val sha256: String,
)

/** One library entry. Older backups expose their existing metadata as a single-image entry. */
@Serializable
internal data class BackupSet(
    val id: String,
    val name: String,
    val date: Long,
    val images: List<BackupMeta>,
    val components: List<BackupComponentMeta> = emptyList(),
) {
    fun writeTo(folder: File) {
        val manifest = AtomicFile(File(folder, manifestName))
        val output = manifest.startWrite()
        try {
            output.write(manifestBytes())
            manifest.finishWrite(output)
        } catch (e: Exception) {
            manifest.failWrite(output)
            throw e
        }
    }

    private fun manifestBytes() = AppJson.encodeToString(serializer(), this).encodeToByteArray()

    fun export(folder: File, flasher: Flasher, output: OutputStream) {
        if (images.size == 1 && components.isEmpty()) {
            flasher.backupImage(folder, images.single()).inputStream().use { it.copyTo(output) }
            return
        }
        ZipOutputStream(output).use { zip ->
            zip.setLevel(Deflater.NO_COMPRESSION)
            zip.putNextEntry(ZipEntry(manifestName))
            zip.write(manifestBytes())
            zip.closeEntry()
            for (image in images) {
                val file = flasher.backupImage(folder, image)
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zip, 64 * 1024) }
                zip.closeEntry()
            }
            for (component in components) {
                val file = flasher.backupComponentFile(folder, component)
                if (!file.isFile) continue
                zip.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(zip, 64 * 1024) }
                zip.closeEntry()
            }
        }
    }

    companion object {
        private const val manifestName = "backup-set.json"

        fun readFrom(folder: File): BackupSet? {
            val file = File(folder, manifestName)
            return if (file.isFile) AppJson.decodeFromString(serializer(), AtomicFile(file).readFully().decodeToString()) else null
        }

        fun fromImage(image: BackupMeta) = BackupSet(image.id, image.partition + image.slot, image.date, listOf(image))
    }
}

internal data class SavedBackup(val dir: File, val set: BackupSet) {
    val size = set.images.sumOf { it.size } + set.components.sumOf { it.size }
    val partitions = (set.images.map { it.partition + it.slot } +
        set.components.map { "${it.partition}${it.slot} (${it.kind})" }).joinToString(" · ")
    val slots = (set.images.map { it.slot } + set.components.map { it.slot })
        .filter(String::isNotEmpty).distinct().sorted()
}
