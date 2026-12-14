package io.github.kernelpilot.flash

import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.q
import io.github.kernelpilot.kernel.KernelInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class KernelComponentInfo(
    val sha256: String,
    val size: Long,
    val compression: CompressionFormat,
    val versionString: String?,
    val buildTimestamp: String?,
)

data class RamdiskComponentInfo(
    val sha256: String,
    val size: Long,
    val compression: CompressionFormat,
)

data class SlotImageDetails(
    val partitionName: String,
    val fullName: String,
    val path: String,
    val partitionSize: Long,
    val headerVersion: Int? = null,
    val cmdline: String? = null,
    val kernel: KernelComponentInfo? = null,
    val ramdisk: RamdiskComponentInfo? = null,
    val error: String? = null,
)

data class ExportableComponent(
    val partitionName: String,
    val fullName: String,
    val kind: ComponentKind,
    val offset: Long,
    val size: Long,
    val compression: CompressionFormat,
    val partition: Partition? = null,
    val file: File? = null,
) {
    val suggestedFilename: String
        get() = SlotImageInspector.suggestedFilename(fullName, kind, compression)
}

enum class ComponentKind { KERNEL, RAMDISK, DTB }

object SlotImageInspector {
    val SLOT_IMAGE_PARTITIONS = listOf("boot", "init_boot", "vendor_boot", "vendor_kernel_boot")
    private const val HEADER_READ_SIZE = 16_384

    fun suggestedFilename(fullName: String, kind: ComponentKind, compression: CompressionFormat): String {
        val ext = compression.extension
        return when (kind) {
            ComponentKind.DTB -> "dtb-$fullName.img"
            ComponentKind.KERNEL -> if (ext.isEmpty()) "kernel-$fullName.img" else "kernel-$fullName.$ext"
            ComponentKind.RAMDISK -> if (ext.isEmpty()) "ramdisk-$fullName.cpio" else "ramdisk-$fullName.cpio.$ext"
        }
    }

    /** Inspects boot, init_boot, vendor_boot, and vendor_kernel_boot for [slot] (active or inactive). */
    suspend fun inspectSlot(priv: Privileged, slot: BootSlot): List<SlotImageDetails> = withContext(Dispatchers.IO) {
        val layout = Partitions.discover(priv) ?: return@withContext emptyList()
        val targets = SLOT_IMAGE_PARTITIONS.mapNotNull { name -> layout.find(name, slot.suffix) }
        targets.map { part -> inspectPartition(part) }
    }

    private val componentSources = SLOT_IMAGE_PARTITIONS + listOf("recovery", "dtb")

    suspend fun discoverLiveExportables(layout: PartitionLayout, slotSuffix: String): List<ExportableComponent> =
        withContext(Dispatchers.IO) {
            componentSources.mapNotNull { name ->
                layout.find(name, slotSuffix) ?: layout.find(name, "")
            }.flatMap { part -> exportables(part) }
        }

    suspend fun discoverFileExportables(file: File, partitionName: String, fullName: String): List<ExportableComponent> =
        withContext(Dispatchers.IO) {
            if (!file.isFile || partitionName !in componentSources) return@withContext emptyList()
            exportables(Partition(partitionName, fullName.removePrefix(partitionName), file.path, file.length()), file)
        }

    internal fun embeddedTree(source: Partition): ExportableComponent? {
        if (source.name !in setOf("boot", "vendor_boot", "vendor_kernel_boot")) return null
        return exportables(source).singleOrNull { it.kind == ComponentKind.DTB }
    }

    /** Use the same section boundaries for live partitions and saved images. */
    private fun exportables(source: Partition, file: File? = null): List<ExportableComponent> = runCatching {
        fun read(offset: Long, length: Int): ByteArray =
            if (file != null) readFileMagic(file, offset, length)
            else readPartitionMagic(source.path, offset, length.toLong())

        fun component(kind: ComponentKind, offset: Long, size: Long): ExportableComponent {
            val compression = if (kind == ComponentKind.DTB) CompressionFormat.NONE
                else Images.detectCompression(read(offset, minOf(16L, size).toInt()))
            return ExportableComponent(source.name, source.fullName, kind, offset, size, compression,
                partition = source.takeIf { file == null }, file = file)
        }

        val header = read(0, minOf(HEADER_READ_SIZE.toLong(), source.size).toInt())
        val standalone = source.name == "dtb"
        val layout = Images.parseLayout(header, source.size, legacyDt = true)
        if (!standalone && layout == null) return@runCatching emptyList()
        buildList {
            if (layout != null && source.name != "recovery") {
                if (layout.kernelSize > 0) add(component(ComponentKind.KERNEL, layout.kernelOffset, layout.kernelSize))
                if (layout.ramdiskSize > 0) add(component(ComponentKind.RAMDISK, layout.ramdiskOffset, layout.ramdiskSize))
            }
            if (layout != null && layout.dtbSize > 0) {
                val size = layout.dtbSize
                if (layout.dtbOffset + size <= source.size &&
                    DeviceTree.validHeader(read(layout.dtbOffset, minOf(40L, size).toInt()), size))
                    add(component(ComponentKind.DTB, layout.dtbOffset, size))
            } else if (standalone || layout != null && layout.headerVersion < 3 && layout.kernelSize > 0) {
                // Older kernels carry the DTB after the compressed kernel, inside kernel_size.
                val offset = layout?.kernelOffset ?: 0L
                val size = layout?.kernelSize ?: source.size
                fun scan(input: InputStream) = DeviceTree.find(input, size, standalone)
                val tree = if (file == null) readPartitionRange(source.path, offset, size, ::scan)
                    else FileInputStream(file).use { skipExact(it, offset); scan(it) }
                if (tree != null) add(component(ComponentKind.DTB, offset + tree.offset, tree.size))
            }
        }
    }.getOrDefault(emptyList())

    /** Streams the exact raw component bytes of [component] into [output], returning SHA-256. */
    suspend fun exportComponent(
        component: ExportableComponent,
        output: OutputStream,
        onProgress: (Float) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val part = component.partition
        val file = component.file
        when {
            part != null -> readPartitionRange(part.path, component.offset, component.size) { input ->
                copyExactAndHash(input, output, component.size, onProgress)
            }
            file != null -> FileInputStream(file).use { input ->
                skipExact(input, component.offset)
                copyExactAndHash(input, output, component.size, onProgress)
            }
            else -> throw IOException("No source available for export")
        }
    }

    /** Exports multiple extracted components into a single uncompressed zip archive. */
    suspend fun exportComponentsZip(components: List<ExportableComponent>, output: OutputStream) =
        withContext(Dispatchers.IO) {
            ZipOutputStream(output).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION)
                for (component in components) {
                    zip.putNextEntry(ZipEntry(component.suggestedFilename))
                    exportComponent(component, zip)
                    zip.closeEntry()
                }
            }
        }

    internal fun inspectPartition(part: Partition): SlotImageDetails {
        val header = runCatching {
            readPartitionHeader(part.path, minOf(HEADER_READ_SIZE.toLong(), part.size))
        }.getOrElse { err ->
            return SlotImageDetails(part.name, part.fullName, part.path, part.size, error = err.message ?: "Unreadable partition")
        }
        val layout = Images.parseLayout(header, part.size)
            ?: return SlotImageDetails(part.name, part.fullName, part.path, part.size, error = "No valid boot image header")

        val kernel = if (layout.kernelSize > 0L) {
            runCatching {
                val parsed = readPartitionRange(part.path, layout.kernelOffset, layout.kernelSize) { input ->
                    inspectKernelStream(input, layout.kernelSize)
                }
                if (parsed.versionString == null && parsed.compression.shellDecompressor != null) {
                    val banner = shellExtractKernelBanner(part.path, layout.kernelOffset, layout.kernelSize, parsed.compression)
                    if (banner != null) {
                        parsed.copy(versionString = banner, buildTimestamp = extractBuildTimestamp(banner))
                    } else parsed
                } else parsed
            }.getOrNull()
        } else null

        val ramdisk = if (layout.ramdiskSize > 0L) {
            runCatching {
                readPartitionRange(part.path, layout.ramdiskOffset, layout.ramdiskSize) { input ->
                    inspectRamdiskStream(input, layout.ramdiskSize)
                }
            }.getOrNull()
        } else null

        return SlotImageDetails(
            partitionName = part.name,
            fullName = part.fullName,
            path = part.path,
            partitionSize = part.size,
            headerVersion = layout.headerVersion,
            cmdline = layout.cmdline,
            kernel = kernel,
            ramdisk = ramdisk,
        )
    }

    /** Inspects an image file directly (also used by unit tests). */
    fun inspectFile(file: File, partitionName: String, fullName: String = partitionName): SlotImageDetails {
        val total = file.length()
        val header = RandomAccessFile(file, "r").use { raf ->
            ByteArray(minOf(HEADER_READ_SIZE.toLong(), total).toInt()).also { raf.readFully(it) }
        }
        val layout = Images.parseLayout(header, total)
            ?: return SlotImageDetails(partitionName, fullName, file.path, total, error = "No valid boot image header")

        val kernel = if (layout.kernelSize > 0L) {
            FileInputStream(file).use { input ->
                skipExact(input, layout.kernelOffset)
                inspectKernelStream(input, layout.kernelSize)
            }
        } else null

        val ramdisk = if (layout.ramdiskSize > 0L) {
            FileInputStream(file).use { input ->
                skipExact(input, layout.ramdiskOffset)
                inspectRamdiskStream(input, layout.ramdiskSize)
            }
        } else null

        return SlotImageDetails(
            partitionName = partitionName,
            fullName = fullName,
            path = file.path,
            partitionSize = total,
            headerVersion = layout.headerVersion,
            cmdline = layout.cmdline,
            kernel = kernel,
            ramdisk = ramdisk,
        )
    }

    internal fun inspectKernelStream(raw: InputStream, size: Long): KernelComponentInfo {
        val hashed = BoundedHashInputStream(raw, size)
        val pushback = PushbackInputStream(hashed, 16)
        val probe = ByteArray(minOf(16L, size).toInt())
        val got = readFullyUpTo(pushback, probe)
        val magic = probe.copyOf(got)
        val compression = Images.detectCompression(magic)
        if (got > 0) pushback.unread(probe, 0, got)

        val scanner = KernelVersionScanner()
        runCatching {
            when (compression) {
                CompressionFormat.NONE -> scanRawStream(pushback, scanner)
                CompressionFormat.GZIP -> GZIPInputStream(pushback, 16_384).use { gz ->
                    scanRawStream(gz, scanner)
                }
                CompressionFormat.LZ4 -> Lz4StreamReader.decompressFrame(pushback, scanner::feed, scanner::isComplete)
                CompressionFormat.LZ4_LEGACY, CompressionFormat.LZ4_LG ->
                    Lz4StreamReader.decompressLegacy(pushback, scanner::feed, scanner::isComplete)
                else -> Unit
            }
        }
        scanner.finish()
        hashed.drainRemaining()
        val version = scanner.bestMatch()
        return KernelComponentInfo(
            sha256 = hashed.digestHex(),
            size = size,
            compression = compression,
            versionString = version,
            buildTimestamp = version?.let(::extractBuildTimestamp),
        )
    }

    internal fun inspectRamdiskStream(raw: InputStream, size: Long): RamdiskComponentInfo {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        val probe = ByteArray(16)
        var probeFilled = 0
        var remaining = size
        var lgSniffer: Lz4LgSniffer? = null

        while (remaining > 0L) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = raw.read(buf, 0, want)
            if (n < 0) throw EOFException("Short ramdisk read: ${size - remaining} of $size bytes")
            md.update(buf, 0, n)
            if (probeFilled < probe.size) {
                val take = minOf(n, probe.size - probeFilled)
                System.arraycopy(buf, 0, probe, probeFilled, take)
                probeFilled += take
                if (probeFilled >= 4 && lgSniffer == null &&
                    Images.detectCompression(probe.copyOf(probeFilled)) == CompressionFormat.LZ4_LEGACY
                ) {
                    lgSniffer = Lz4LgSniffer(size).also {
                        it.feed(probe, 0, probeFilled)
                        if (n > take) it.feed(buf, take, n - take)
                    }
                } else {
                    lgSniffer?.feed(buf, 0, n)
                }
            } else {
                lgSniffer?.feed(buf, 0, n)
            }
            remaining -= n
        }
        var format = Images.detectCompression(probe.copyOf(probeFilled))
        if (format == CompressionFormat.LZ4_LEGACY && lgSniffer?.isLgVariant() == true) {
            format = CompressionFormat.LZ4_LG
        }
        return RamdiskComponentInfo(
            sha256 = md.digest().hex(),
            size = size,
            compression = format,
        )
    }

    internal fun extractBuildTimestamp(versionString: String): String? =
        KernelInfo.buildDetails(versionString).compiledOn?.replace('\n', ' ')

    private val CompressionFormat.shellDecompressor: String?
        get() = when (this) {
            CompressionFormat.BZIP2 -> "(bzcat || bzip2 -dc || busybox bzcat)"
            CompressionFormat.XZ -> "(xz -dc || xzcat || busybox xzcat)"
            CompressionFormat.LZMA -> "(unlzma || lzma -dc || xz -dc || busybox unlzma)"
            CompressionFormat.LZO -> "(lzop -dc || busybox lzop -dc)"
            CompressionFormat.ZSTD -> "(zstd -dc || zstdcat)"
            else -> null
        }

    private fun shellExtractKernelBanner(path: String, offset: Long, size: Long, compression: CompressionFormat): String? {
        val tool = compression.shellDecompressor ?: return null
        val (bs, skip, lead, count) = blockPlan(offset, size)
        val cmd = if (lead == 0) {
            "dd if=${q(path)} bs=$bs skip=$skip count=$count 2>/dev/null | head -c $size | $tool 2>/dev/null"
        } else {
            "dd if=${q(path)} bs=$bs skip=$skip count=$count 2>/dev/null | tail -c +${lead + 1} | head -c $size | $tool 2>/dev/null"
        }
        val scanner = KernelVersionScanner()
        runCatching {
            RootStream.read(cmd) { input ->
                scanRawStream(input, scanner)
            }
        }
        scanner.finish()
        return scanner.bestMatch()
    }

    private fun scanRawStream(input: InputStream, scanner: KernelVersionScanner) {
        val buf = ByteArray(32_768)
        while (!scanner.isComplete()) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) scanner.feed(buf, 0, n)
        }
    }

    private fun readPartitionHeader(path: String, length: Long): ByteArray =
        readPartitionRange(path, 0L, length) { input ->
            val out = ByteArray(length.toInt())
            val got = readFullyUpTo(input, out)
            if (got == out.size) out else out.copyOf(got)
        }

    private fun readPartitionMagic(path: String, offset: Long, length: Long): ByteArray =
        readPartitionRange(path, offset, length) { input ->
            val out = ByteArray(length.toInt())
            val got = readFullyUpTo(input, out)
            if (got == out.size) out else out.copyOf(got)
        }

    private fun readFileMagic(file: File, offset: Long, length: Int): ByteArray =
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val out = ByteArray(length)
            val got = raf.read(out)
            if (got <= 0) ByteArray(0) else if (got == out.size) out else out.copyOf(got)
        }

    private data class BlockPlan(val bs: Long, val skip: Long, val lead: Int, val count: Long)

    private fun blockPlan(offset: Long, size: Long): BlockPlan {
        val bs = when {
            offset % 4096L == 0L -> 4096L
            offset % 2048L == 0L -> 2048L
            else -> 512L
        }
        val skip = offset / bs
        val lead = (offset % bs).toInt()
        val count = (lead + size + bs - 1L) / bs
        return BlockPlan(bs, skip, lead, count)
    }

    private fun <T> readPartitionRange(path: String, offset: Long, size: Long, consume: (InputStream) -> T): T {
        val (bs, skip, lead, count) = blockPlan(offset, size)
        return RootStream.read("dd if=${q(path)} bs=$bs skip=$skip count=$count") { input ->
            if (lead > 0) skipExact(input, lead.toLong())
            val result = consume(input)
            val drain = ByteArray(8192)
            while (input.read(drain) >= 0) Unit
            result
        }
    }

    private fun copyExactAndHash(
        input: InputStream,
        output: OutputStream,
        length: Long,
        onProgress: (Float) -> Unit = {},
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65_536)
        var left = length
        while (left > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("Short read: ${length - left} of $length bytes")
            output.write(buf, 0, n)
            md.update(buf, 0, n)
            left -= n
            if (length > 0L) onProgress(1f - left.toFloat() / length)
        }
        output.flush()
        return md.digest().hex()
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var left = bytes
        val buf = ByteArray(8192)
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped > 0L) {
                left -= skipped
            } else {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw EOFException("Unexpected EOF while seeking")
                left -= n
            }
        }
    }

    private fun readFullyUpTo(input: InputStream, target: ByteArray): Int {
        var offset = 0
        while (offset < target.size) {
            val n = input.read(target, offset, target.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }
}

/** Wraps an InputStream up to [limit] bytes while computing SHA-256 over every byte read. */
private class BoundedHashInputStream(
    private val source: InputStream,
    private val limit: Long,
) : InputStream() {
    private val md = MessageDigest.getInstance("SHA-256")
    private var remaining = limit

    override fun read(): Int {
        if (remaining <= 0L) return -1
        val b = source.read()
        if (b < 0) throw EOFException("Short read: ${limit - remaining} of $limit bytes")
        md.update(b.toByte())
        remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0L) return -1
        val want = minOf(len.toLong(), remaining).toInt()
        val n = source.read(b, off, want)
        if (n < 0) throw EOFException("Short read: ${limit - remaining} of $limit bytes")
        md.update(b, off, n)
        remaining -= n
        return n
    }

    fun drainRemaining() {
        val buf = ByteArray(65_536)
        while (remaining > 0L) {
            val n = read(buf, 0, buf.size)
            if (n < 0) break
        }
    }

    fun digestHex(): String = md.digest().hex()
}

/**
 * Distinguishes LG's lz4_lg ramdisk format (magic 02 21 4C 18 + standard legacy blocks +
 * 4-byte little-endian uncompressed size footer) from standard lz4_legacy in a single pass.
 */
private class Lz4LgSniffer(private val totalSize: Long) {
    private var pos = 0L
    private var headerBytes = 0
    private var sizeBytes = 0
    private var currentSize = 0L
    private var skipRemaining = 0L
    private var blocks = 0
    private var valid = true
    private var tailBytes = 0
    private var tailValue = 0

    fun feed(buf: ByteArray, off: Int, len: Int) {
        if (!valid) return
        var i = off
        val end = off + len
        while (i < end && valid) {
            if (headerBytes < 4) {
                headerBytes++
                pos++
                i++
                continue
            }
            if (skipRemaining > 0L) {
                val take = minOf((end - i).toLong(), skipRemaining)
                skipRemaining -= take
                pos += take
                i += take.toInt()
                continue
            }
            val bytesLeft = totalSize - pos
            if (sizeBytes == 0 && blocks >= 1 && bytesLeft == 4L) {
                while (i < end && tailBytes < 4) {
                    tailValue = tailValue or ((buf[i].toInt() and 0xFF) shl (tailBytes * 8))
                    tailBytes++
                    pos++
                    i++
                }
                continue
            }
            val b = buf[i].toInt() and 0xFF
            currentSize = currentSize or (b.toLong() shl (sizeBytes * 8))
            sizeBytes++
            pos++
            i++
            if (sizeBytes == 4) {
                val blockSize = currentSize
                currentSize = 0L
                sizeBytes = 0
                if (blockSize in 1L..(8L * 1024L * 1024L) && blockSize <= totalSize - pos) {
                    blocks++
                    skipRemaining = blockSize
                } else {
                    valid = false
                }
            }
        }
    }

    fun isLgVariant(): Boolean = valid && blocks >= 1 && tailBytes == 4 && tailValue != 0
}

/** Scans a stream of uncompressed kernel bytes for the `Linux version ...` banner. */
internal class KernelVersionScanner {
    private val prefix = "Linux version ".encodeToByteArray()
    private val overlap = ByteArray(640)
    private var overlapLen = 0
    private var fallback: String? = null
    private var complete: String? = null

    fun isComplete(): Boolean = complete != null
    fun bestMatch(): String? = complete ?: fallback
    fun finish() {
        if (complete == null && overlapLen > 0) feed(byteArrayOf(0), 0, 1)
    }

    fun feed(data: ByteArray, off: Int, len: Int) {
        if (complete != null || len <= 0) return
        val combined = ByteArray(overlapLen + len)
        if (overlapLen > 0) System.arraycopy(overlap, 0, combined, 0, overlapLen)
        System.arraycopy(data, off, combined, overlapLen, len)

        var i = 0
        val searchLimit = combined.size - prefix.size
        while (i <= searchLimit) {
            if (matchesPrefix(combined, i)) {
                val start = i + prefix.size
                // Require numeric kernel release (e.g. "6.1.75...") to skip printk "%s" format strings.
                if (start + 2 < combined.size && combined[start] in '0'.code.toByte()..'9'.code.toByte()) {
                    var end = start
                    val maxEnd = minOf(combined.size, i + 512)
                    while (end < maxEnd) {
                        val c = combined[end].toInt() and 0xFF
                        if (c < 0x20 || c > 0x7E) break
                        end++
                    }
                    // If the match reached the buffer edge without a terminator, wait for the next chunk.
                    if (end < combined.size || end - i >= 512) {
                        val candidate = combined.copyOfRange(i, end).decodeToString().trim()
                        if (looksLikeKernelBanner(candidate)) {
                            if (fallback == null || candidate.length > fallback!!.length) fallback = candidate
                            if ('#' in candidate && KernelInfo.buildDetails(candidate).compiledOn != null) {
                                complete = candidate
                                return
                            }
                        }
                    }
                }
            }
            i++
        }

        val keep = minOf(overlap.size, combined.size)
        System.arraycopy(combined, combined.size - keep, overlap, 0, keep)
        overlapLen = keep
    }

    private fun matchesPrefix(buf: ByteArray, offset: Int): Boolean {
        for (j in prefix.indices) {
            if (buf[offset + j] != prefix[j]) return false
        }
        return true
    }

    private fun looksLikeKernelBanner(s: String): Boolean {
        if (s.length < 20) return false
        val afterPrefix = s.removePrefix("Linux version ")
        val dot = afterPrefix.indexOf('.')
        if (dot <= 0 || dot > 3) return false
        if (!afterPrefix.substring(0, dot).all(Char::isDigit)) return false
        if (dot + 1 >= afterPrefix.length || !afterPrefix[dot + 1].isDigit()) return false
        return true
    }
}

/** Pure-Kotlin streaming LZ4 frame (04 22 4D 18) and legacy (02 21 4C 18) decompressor. */
internal object Lz4StreamReader {
    private const val MAX_BLOCK = 8 * 1024 * 1024
    private const val RING_SIZE = 65_536
    private const val RING_MASK = RING_SIZE - 1

    fun decompressFrame(
        input: InputStream,
        onOutput: (ByteArray, Int, Int) -> Unit,
        shouldStop: () -> Boolean,
    ) {
        val magic = readExactOrNull(input, 4) ?: return
        if (magic[0] != 0x04.toByte() || magic[1] != 0x22.toByte() ||
            magic[2] != 0x4d.toByte() || magic[3] != 0x18.toByte()
        ) return
        val flg = input.read()
        val bd = input.read()
        if (flg < 0 || bd < 0) return
        val independent = (flg and 0x20) != 0
        val blockChecksum = (flg and 0x10) != 0
        val hasContentSize = (flg and 0x08) != 0
        val hasDictId = (flg and 0x01) != 0
        if (hasContentSize && !skipBytes(input, 8)) return
        if (hasDictId && !skipBytes(input, 4)) return
        if (input.read() < 0) return // header checksum

        val ring = ByteArray(RING_SIZE)
        var ringPos = 0
        val outBuf = ByteArray(65_536)

        while (!shouldStop()) {
            val sizeBytes = readExactOrNull(input, 4) ?: break
            val rawSize = le32(sizeBytes)
            if (rawSize == 0) break // EndMark
            val uncompressed = (rawSize and 0x80000000.toInt()) != 0
            val blockSize = rawSize and 0x7FFFFFFF
            if (blockSize <= 0 || blockSize > MAX_BLOCK) break
            val block = readExactOrNull(input, blockSize) ?: break
            if (blockChecksum && !skipBytes(input, 4)) break
            if (independent) ringPos = 0
            if (uncompressed) {
                if (!independent) {
                    for (b in block) {
                        ring[ringPos and RING_MASK] = b
                        ringPos++
                    }
                }
                onOutput(block, 0, block.size)
            } else {
                ringPos = decodeBlock(block, ring, ringPos, outBuf, onOutput, shouldStop)
            }
        }
    }

    fun decompressLegacy(
        input: InputStream,
        onOutput: (ByteArray, Int, Int) -> Unit,
        shouldStop: () -> Boolean,
    ) {
        val magic = readExactOrNull(input, 4) ?: return
        if (magic[0] != 0x02.toByte() || magic[1] != 0x21.toByte() ||
            magic[2] != 0x4c.toByte() || magic[3] != 0x18.toByte()
        ) return
        val ring = ByteArray(RING_SIZE)
        val outBuf = ByteArray(65_536)

        while (!shouldStop()) {
            val sizeBytes = readExactOrNull(input, 4) ?: break
            val blockSize = le32(sizeBytes)
            if (blockSize == 0x184C2102) continue // concatenated legacy stream magic
            if (blockSize <= 0 || blockSize > MAX_BLOCK) break
            val block = readExactOrNull(input, blockSize) ?: break
            decodeBlock(block, ring, 0, outBuf, onOutput, shouldStop)
        }
    }

    private fun decodeBlock(
        src: ByteArray,
        ring: ByteArray,
        initialRingPos: Int,
        outBuf: ByteArray,
        onOutput: (ByteArray, Int, Int) -> Unit,
        shouldStop: () -> Boolean,
    ): Int {
        var pos = 0
        val end = src.size
        var ringPos = initialRingPos
        var outLen = 0

        fun flush() {
            if (outLen > 0) {
                onOutput(outBuf, 0, outLen)
                outLen = 0
            }
        }

        fun emit(b: Byte) {
            ring[ringPos and RING_MASK] = b
            ringPos++
            outBuf[outLen++] = b
            if (outLen == outBuf.size) flush()
        }

        while (pos < end && !shouldStop()) {
            val token = src[pos++].toInt() and 0xFF
            var litLen = token ushr 4
            if (litLen == 15) {
                while (pos < end) {
                    val extra = src[pos++].toInt() and 0xFF
                    litLen += extra
                    if (extra != 255) break
                }
            }
            if (litLen < 0 || pos + litLen > end) break
            var litEnd = pos + litLen
            while (pos < litEnd) emit(src[pos++])
            if (pos >= end || shouldStop()) break

            if (pos + 2 > end) break
            val offset = (src[pos].toInt() and 0xFF) or ((src[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            if (offset <= 0 || offset > RING_SIZE) break

            var matchLen = (token and 0x0F) + 4
            if ((token and 0x0F) == 15) {
                while (pos < end) {
                    val extra = src[pos++].toInt() and 0xFF
                    matchLen += extra
                    if (extra != 255) break
                }
            }
            if (matchLen < 0) break
            repeat(matchLen) {
                val b = ring[(ringPos - offset) and RING_MASK]
                emit(b)
            }
        }
        flush()
        return ringPos
    }

    private fun le32(b: ByteArray): Int =
        (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)

    private fun readExactOrNull(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return buf
    }

    private fun skipBytes(input: InputStream, count: Int): Boolean =
        readExactOrNull(input, count) != null
}
