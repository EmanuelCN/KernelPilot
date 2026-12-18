package io.github.kernelpilot.flash

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * Header parsing for partition images (AOSP system/tools/mkbootimg bootimg.h):
 * - boot/init_boot/recovery: magic "ANDROID!", kernel_size @8, header_version @40 (v0..v4 keep it there).
 *   v3/v4 ramdisk_size @12; v0..v2 ramdisk_size @16. init_boot is a v4 header with no kernel.
 * - vendor_boot / vendor_kernel_boot: magic "VNDRBOOT", header_version @8.
 * - dtbo: dt_table_header magic 0xd7b7ab1e (big-endian) @0.
 * - vbmeta "AVB0" is recognised only to refuse it.
 */
enum class ImageKind(val partitions: List<String>) {
    BOOT(listOf("boot")),
    INIT_BOOT(listOf("init_boot")),
    RECOVERY_RAMDISK(emptyList()),
    VENDOR_BOOT(listOf("vendor_boot", "vendor_kernel_boot")),
    DTBO(listOf("dtbo")),
    DTB(emptyList()), // Manual only. The containing partition depends on the device layout.
    VBMETA(emptyList()),
    UNKNOWN(emptyList()),
}

enum class CompressionFormat(val label: String, val extension: String) {
    GZIP("gzip", "gz"),
    BZIP2("bzip2", "bz2"),
    LZMA("lzma", "lzma"),
    XZ("xz", "xz"),
    LZO("lzo", "lzo"),
    LZ4("lz4", "lz4"),
    LZ4_LEGACY("lz4_legacy", "lz4"),
    LZ4_LG("lz4_lg", "lz4"),
    ZSTD("zstd", "zst"),
    NONE("none", ""),
}

data class BootImageLayout(
    val kind: ImageKind,
    val headerVersion: Int,
    val pageSize: Int,
    val kernelOffset: Long,
    val kernelSize: Long,
    val ramdiskOffset: Long,
    val ramdiskSize: Long,
    val cmdline: String,
    val dtbOffset: Long = 0,
    val dtbSize: Long = 0,
)

data class ImageInfo(
    val kind: ImageKind,
    val headerVersion: Int?,
    val kernelSize: Long,
    val ramdiskSize: Long,
    val kernelFormat: String?,
    val hasAvbFooter: Boolean,
    val size: Long,
    val supportsRecovery: Boolean = false,
)

object Images {
    private val recoveryName = Regex("""recovery(?:[_. (\-].*)?""", RegexOption.IGNORE_CASE)

    internal fun isRecoveryName(name: String): Boolean =
        recoveryName.matches(name.substringBeforeLast('.'))

    private val treeName = Regex("""dtb(?:[_. (\-].*)?""", RegexOption.IGNORE_CASE)

    internal fun manualImage(file: File, name: String): ImageInfo {
        val info = parseFile(file)
        // Android uses the same table magic for DTB and DTBO images.
        val namedTree = treeName.matches(name) || name.endsWith(".dtb", ignoreCase = true)
        if (info.kind == ImageKind.DTB && (name.endsWith(".dtbo", true) || name.startsWith("dtbo.", true))) {
            return info.copy(kind = ImageKind.UNKNOWN)
        }
        val candidate = info.kind == ImageKind.DTB || (info.kind == ImageKind.DTBO && namedTree)
        if (!candidate) return info
        return info.copy(kind = if (DeviceTree.validImage(file)) ImageKind.DTB else ImageKind.UNKNOWN)
    }

    internal fun manualPartitions(info: ImageInfo, name: String): List<String> = when {
        isRecoveryName(name) -> if (info.supportsRecovery) listOf("recovery") else emptyList()
        info.kind == ImageKind.VENDOR_BOOT -> {
            val stem = name.substringBeforeLast('.').lowercase().removeSuffix("_a").removeSuffix("_b")
            if (stem in info.kind.partitions) listOf(stem) else info.kind.partitions
        }
        info.kind.partitions.any { it.equals(name.substringBeforeLast('.'), ignoreCase = true) } -> info.kind.partitions
        info.supportsRecovery -> info.kind.partitions + "recovery"
        else -> info.kind.partitions
    }

    private fun align(size: Long, pageSize: Int): Long =
        if (size <= 0L) 0L else ((size + pageSize - 1L) / pageSize) * pageSize

    private fun cString(bytes: ByteArray, offset: Int, maxLen: Int): String {
        if (offset >= bytes.size || maxLen <= 0) return ""
        val limit = minOf(bytes.size, offset + maxLen)
        var end = offset
        while (end < limit && bytes[end] != 0.toByte()) end++
        return bytes.copyOfRange(offset, end).decodeToString()
    }

    /**
     * Parses full binary section layout (kernel/ramdisk offsets, sizes, and cmdline) for
     * Android boot images (boot, init_boot: v0..v4) and vendor boot images (vendor_boot,
     * vendor_kernel_boot: v3..v4).
     */
    fun parseLayout(header: ByteArray, totalSize: Long, legacyDt: Boolean = false): BootImageLayout? {
        if (header.size < 44) return null
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        fun u32(off: Int) = if (header.size >= off + 4) bb.getInt(off).toLong() and 0xffffffffL else 0L
        val magic8 = header.copyOfRange(0, 8).decodeToString()
        return when (magic8) {
            "ANDROID!" -> {
                // Early mkbootimg used the header_version field for the device tree size.
                val oldSize = if (legacyDt && u32(40) > 4) u32(40) else 0L
                val ver = if (oldSize > 0) 0 else u32(40).toInt()
                if (ver !in 0..4) return null
                val kernel = u32(8)
                val ramdisk = if (ver >= 3) u32(12) else u32(16)
                val declaredPageSize = if (ver >= 3) 4096L else u32(36)
                val pageSize = declaredPageSize.takeIf { it in 2048..65536 && it.toInt().countOneBits() == 1 }?.toInt()
                    ?: return null
                val kernelOffset = pageSize.toLong()
                val ramdiskOffset = pageSize.toLong() + align(kernel, pageSize)
                if (kernel > 0 && kernelOffset + kernel > totalSize) return null
                if (ramdisk > 0 && ramdiskOffset + ramdisk > totalSize) return null
                val cmdline = if (ver >= 3) {
                    cString(header, 44, 1536).trim()
                } else {
                    val primary = cString(header, 64, 512)
                    val extra = cString(header, 608, 1024)
                    when {
                        extra.isEmpty() -> primary.trim()
                        primary.isEmpty() -> extra.trim()
                        primary.length >= 511 || primary.last().isWhitespace() || extra.first().isWhitespace() ->
                            (primary + extra).trim()
                        else -> "$primary $extra".trim()
                    }
                }
                val kind = when {
                    ver >= 4 && kernel == 0L && ramdisk > 0 -> ImageKind.INIT_BOOT
                    kernel > 0 -> ImageKind.BOOT
                    ramdisk > 0 -> ImageKind.RECOVERY_RAMDISK
                    else -> ImageKind.UNKNOWN
                }
                val dtbSize = if (ver == 2) u32(1648) else oldSize
                val dtbOffset = ramdiskOffset + align(ramdisk, pageSize) + align(u32(24), pageSize) +
                    if (ver == 2) align(u32(1632), pageSize) else 0L
                if (oldSize > 0 && dtbOffset + oldSize > totalSize) return null
                BootImageLayout(kind, ver, pageSize, kernelOffset, kernel, ramdiskOffset, ramdisk, cmdline,
                    dtbOffset, dtbSize)
            }
            "VNDRBOOT" -> {
                val ver = u32(8).toInt()
                if (ver !in 3..4) return null
                val pageSize = u32(12).takeIf { it in 2048..65536 && it.toInt().countOneBits() == 1 }?.toInt()
                    ?: return null
                val ramdisk = u32(24)
                val cmdline = cString(header, 28, 2048).trim()
                val defaultHeaderSize = if (ver >= 4) 2128L else 2112L
                val headerSize = u32(2096).takeIf { it >= 2112L } ?: defaultHeaderSize
                val ramdiskOffset = align(headerSize, pageSize)
                if (ramdisk > 0 && ramdiskOffset + ramdisk > totalSize) return null
                BootImageLayout(ImageKind.VENDOR_BOOT, ver, pageSize, 0L, 0L, ramdiskOffset, ramdisk, cmdline,
                    ramdiskOffset + align(ramdisk, pageSize), u32(2100))
            }
            else -> null
        }
    }

    fun parse(header: ByteArray, totalSize: Long, tail: ByteArray? = null): ImageInfo {
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        fun u32(off: Int) = if (header.size >= off + 4) bb.getInt(off).toLong() and 0xffffffffL else 0L
        val magic8 = header.copyOfRange(0, minOf(8, header.size)).decodeToString()
        val avb = tail != null && tail.size >= 64 && tail.copyOfRange(tail.size - 64, tail.size - 60).decodeToString() == "AVBf"
        return when {
            magic8 == "ANDROID!" -> {
                val ver = u32(40).toInt()
                val kernel = u32(8)
                val ramdisk = if (ver >= 3) u32(12) else u32(16)
                val declaredPageSize = if (ver >= 3) 4096L else u32(36)
                val pageSize = declaredPageSize.takeIf { it in 2048..65536 }?.toInt() ?: 2048
                val kFmt = if (kernel > 0 && header.size >= pageSize + 64) kernelFormat(header.copyOfRange(pageSize, pageSize + 64)) else null
                // A dedicated recovery image can contain just a ramdisk on A/B devices.
                val ramdiskOffset = pageSize + ((kernel + pageSize - 1) / pageSize) * pageSize
                val supportsRecovery = ver in 0..4 && header.size >= 44 && ramdisk > 0 &&
                    declaredPageSize == pageSize.toLong() && pageSize.countOneBits() == 1 &&
                    ramdiskOffset + ramdisk <= totalSize
                val kind = when {
                    ver >= 4 && kernel == 0L && ramdisk > 0 -> ImageKind.INIT_BOOT
                    kernel > 0 -> ImageKind.BOOT
                    supportsRecovery -> ImageKind.RECOVERY_RAMDISK
                    else -> ImageKind.UNKNOWN
                }
                ImageInfo(kind, ver, kernel, ramdisk, kFmt, avb, totalSize, supportsRecovery)
            }
            magic8 == "VNDRBOOT" -> ImageInfo(ImageKind.VENDOR_BOOT, u32(8).toInt(), 0, u32(24), null, avb, totalSize)
            header.size >= 4 && ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int == 0xd7b7ab1e.toInt() ->
                ImageInfo(ImageKind.DTBO, null, 0, 0, null, avb, totalSize)
            DeviceTree.validHeader(header, totalSize) -> ImageInfo(ImageKind.DTB, null, 0, 0, null, avb, totalSize)
            magic8.startsWith("AVB0") -> ImageInfo(ImageKind.VBMETA, null, 0, 0, null, false, totalSize)
            else -> ImageInfo(ImageKind.UNKNOWN, null, 0, 0, null, avb, totalSize)
        }
    }

    /** Detects full Linux kernel-supported compression formats from leading payload bytes. */
    fun detectCompression(b: ByteArray): CompressionFormat = when {
        b.size >= 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte() -> CompressionFormat.GZIP
        b.size >= 3 && b[0] == 'B'.code.toByte() && b[1] == 'Z'.code.toByte() && b[2] == 'h'.code.toByte() -> CompressionFormat.BZIP2
        b.size >= 6 && b[0] == 0xfd.toByte() && b[1] == 0x37.toByte() && b[2] == 0x7a.toByte() &&
            b[3] == 0x58.toByte() && b[4] == 0x5a.toByte() && b[5] == 0x00.toByte() -> CompressionFormat.XZ
        b.size >= 9 && b[0] == 0x89.toByte() && b[1] == 0x4c.toByte() && b[2] == 0x5a.toByte() &&
            b[3] == 0x4f.toByte() && b[4] == 0x00.toByte() && b[5] == 0x0d.toByte() &&
            b[6] == 0x0a.toByte() && b[7] == 0x1a.toByte() && b[8] == 0x0a.toByte() -> CompressionFormat.LZO
        b.size >= 4 && b[0] == 0x04.toByte() && b[1] == 0x22.toByte() &&
            b[2] == 0x4d.toByte() && b[3] == 0x18.toByte() -> CompressionFormat.LZ4
        b.size >= 4 && b[0] == 0x02.toByte() && b[1] == 0x21.toByte() &&
            b[2] == 0x4c.toByte() && b[3] == 0x18.toByte() -> CompressionFormat.LZ4_LEGACY
        b.size >= 4 && b[0] == 0x28.toByte() && b[1] == 0xb5.toByte() &&
            b[2] == 0x2f.toByte() && b[3] == 0xfd.toByte() -> CompressionFormat.ZSTD
        b.size >= 3 && b[0] == 0x5d.toByte() && b[1] == 0x00.toByte() && b[2] == 0x00.toByte() -> CompressionFormat.LZMA
        else -> CompressionFormat.NONE
    }

    fun kernelFormat(b: ByteArray): String = when (val fmt = detectCompression(b)) {
        CompressionFormat.GZIP -> "gzip"
        CompressionFormat.BZIP2 -> "bzip2"
        CompressionFormat.LZMA -> "lzma"
        CompressionFormat.XZ -> "xz"
        CompressionFormat.LZO -> "lzo"
        CompressionFormat.LZ4 -> "lz4"
        CompressionFormat.LZ4_LEGACY, CompressionFormat.LZ4_LG -> "lz4 (legacy)"
        CompressionFormat.ZSTD -> "zstd"
        CompressionFormat.NONE -> if (b.size >= 0x3c && b.copyOfRange(0x38, 0x3c).decodeToString() == "ARMd") {
            "raw (arm64 Image)"
        } else {
            "unknown"
        }
    }

    fun parseFile(f: File): ImageInfo = RandomAccessFile(f, "r").use { r ->
        val head = ByteArray(minOf(16384L, r.length()).toInt()); r.readFully(head)
        val tail = ByteArray(minOf(64L, r.length()).toInt()); r.seek(r.length() - tail.size); r.readFully(tail)
        parse(head, r.length(), tail)
    }
}

/** AnyKernel3 package inspection. The zip is executable content; nothing runs until the user confirms. */
data class Ak3Info(
    val kernelString: String?,
    val deviceCheck: Boolean,
    val devices: List<String>,
    val supportedVersions: String?,
)

private fun File.ak3Digest() = inputStream().use { Flasher.sha256(it, length()) }

sealed interface Ak3Check {
    data class Valid(val info: Ak3Info, val sha256: String) : Ak3Check {
        fun verifyUnchanged(zip: File) {
            if (zip.ak3Digest() != sha256) {
                throw FlashException("The ZIP changed after inspection. Select it again.")
            }
        }
    }
    data class Invalid(val reason: String) : Ak3Check
}

object AnyKernel {
    const val MAX_ENTRIES = 20_000
    const val MAX_UNCOMPRESSED = 1L shl 30 // 1 GiB guards against zip bombs

    private val required = setOf("anykernel.sh", "META-INF/com/google/android/update-binary", "tools/ak3-core.sh", "tools/busybox")

    fun inspect(zip: File): Ak3Check = runCatching {
        ZipFile(zip).use { z ->
            var total = 0L; var count = 0
            val names = HashSet<String>()
            for (e in z.entries()) {
                count++
                if (count > MAX_ENTRIES) return Ak3Check.Invalid("Too many entries")
                val n = e.name
                if (n.startsWith("/") || n.split('/', '\\').any { it == ".." } || n.contains('\u0000'))
                    return Ak3Check.Invalid("Unsafe entry path: $n")
                if (!names.add(n)) return Ak3Check.Invalid("Duplicate ZIP entry: $n")
                if (e.size < 0 || e.crc < 0) return Ak3Check.Invalid("Invalid ZIP entry: $n")
                if (e.size > MAX_UNCOMPRESSED - total) return Ak3Check.Invalid("Package expands beyond 1 GiB")
                total += e.size
            }
            for (name in required) {
                if (name !in names) return Ak3Check.Invalid("Not an AnyKernel3 package ($name missing)")
                if (z.getEntry(name).size == 0L) return Ak3Check.Invalid("Empty installer file: $name")
            }

            // ZipFile can open an intact directory even when the kernel payload is corrupt.
            val buffer = ByteArray(64 * 1024)
            val crc = CRC32()
            for (entry in z.entries()) {
                crc.reset()
                var size = 0L
                z.getInputStream(entry).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        if (size > entry.size) return Ak3Check.Invalid("Invalid ZIP size: ${entry.name}")
                        crc.update(buffer, 0, n)
                    }
                }
                if (size != entry.size || crc.value != entry.crc) {
                    return Ak3Check.Invalid("Corrupt ZIP entry: ${entry.name}")
                }
            }
            val script = z.getInputStream(z.getEntry("anykernel.sh")).use { it.readBytes().decodeToString() }
            Ak3Check.Valid(parseProps(script), zip.ak3Digest())
        }
    }.getOrElse { Ak3Check.Invalid("Unreadable zip: ${it.message}") }

    /** Reads the `properties()` block values (kernel.string=, do.devicecheck=, device.nameN=, ...). */
    fun parseProps(script: String): Ak3Info {
        val props = HashMap<String, String>()
        Regex("^\\s*([a-zA-Z0-9_.]+)=(.*)$", RegexOption.MULTILINE).findAll(script).forEach { m ->
            props.putIfAbsent(m.groupValues[1], m.groupValues[2].trim().trim(';').trim().trim('\'', '"'))
        }
        val devices = props.filterKeys { it.startsWith("device.name") }.toSortedMap().values.filter { it.isNotBlank() }
        return Ak3Info(props["kernel.string"], props["do.devicecheck"] == "1", devices, props["supported.versions"]?.takeIf { it.isNotBlank() })
    }

    fun deviceMatches(info: Ak3Info, deviceNames: Collection<String>): Boolean =
        !info.deviceCheck || info.devices.any { d -> deviceNames.any { it.equals(d, ignoreCase = true) } }
}
