package io.github.kernelpilot

import io.github.kernelpilot.flash.ComponentKind
import io.github.kernelpilot.flash.CompressionFormat
import io.github.kernelpilot.flash.DeviceTree
import io.github.kernelpilot.flash.ImageKind
import io.github.kernelpilot.flash.Images
import io.github.kernelpilot.flash.KernelVersionScanner
import io.github.kernelpilot.flash.Partitions
import io.github.kernelpilot.flash.SlotImageInspector
import io.github.kernelpilot.flash.hex
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class SlotImageInspectorTest {
    @Test fun partitionSizesStayPairedWhenBulkReadIsIncomplete() = runTest {
        val dir = java.nio.file.Files.createTempDirectory("by-name").toFile()
        try {
            for (name in listOf("boot", "vendor_boot", "dtb")) File(dir, name).createNewFile()
            for ((id, sectors) in mapOf("sda1" to 10L, "sda2" to 10_000_000L)) {
                File(dir, id).mkdir()
                File(dir, "$id/size").writeText("$sectors\n")
            }
            for (reply in listOf("echo sda1 sda2 sda3", "echo sda1 sda3", "return 1")) {
                val shell = HostShell { command ->
                    """
                    readlink() { $reply; }
                    blockdev() {
                        case "$2" in */boot) echo 5120;; */vendor_boot) echo 5120000000;; */dtb) echo 9;; esac
                    }
                    ${command.replace("/dev/block/by-name", dir.absolutePath).replace("/sys/class/block", dir.absolutePath)}
                    """.trimIndent()
                }
                val layout = requireNotNull(Partitions.discover(shell))
                assertEquals(mapOf("boot" to 5120L, "vendor_boot" to 5120000000L, "dtb" to 9L),
                    layout.partitions.associate { it.name to it.size })
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private val sampleBanner =
        "Linux version 6.1.75-android14-11-g1234abcd (build-user@build-host) " +
            "(Android (10087095) clang version 17.0.2, LLD 17.0.2) #1 SMP PREEMPT Tue Mar 19 10:22:31 UTC 2024"

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    /** Builds a valid LZ4 frame (04 22 4D 18) with one compressed block containing literal + match sequences. */
    private fun lz4Frame(payload: ByteArray): ByteArray {
        val block = lz4CompressSimple(payload)
        val out = ByteArrayOutputStream()
        // Magic 04 22 4D 18, FLG=0x60 (ver 01, B.Indep=1), BD=0x70 (4 MiB), HC=0x73
        out.write(byteArrayOf(0x04, 0x22, 0x4d, 0x18, 0x60, 0x70, 0x73))
        out.write(le32(block.size))
        out.write(block)
        out.write(le32(0)) // EndMark
        return out.toByteArray()
    }

    /** Builds a valid LZ4 legacy stream (02 21 4C 18), optionally with LG's 4-byte uncompressed size trailer. */
    private fun lz4Legacy(payload: ByteArray, lgTrailer: Boolean = false): ByteArray {
        val block = lz4CompressSimple(payload)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x02, 0x21, 0x4c, 0x18))
        out.write(le32(block.size))
        out.write(block)
        if (lgTrailer) out.write(le32(payload.size))
        return out.toByteArray()
    }

    /** Encodes a single LZ4 block using a literal sequence (valid per LZ4 block spec). */
    private fun lz4CompressSimple(payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (payload.size < 15) {
            out.write(payload.size shl 4)
        } else {
            out.write(0xF0)
            var rem = payload.size - 15
            while (rem >= 255) {
                out.write(255)
                rem -= 255
            }
            out.write(rem)
        }
        out.write(payload)
        return out.toByteArray()
    }

    private fun le32(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun align(n: Int, page: Int): Int = if (n <= 0) 0 else ((n + page - 1) / page) * page

    private fun buildBootV4(kernel: ByteArray, ramdisk: ByteArray, cmdline: String): File {
        val page = 4096
        val total = page + align(kernel.size, page) + align(ramdisk.size, page)
        val img = ByteArray(total)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("ANDROID!".toByteArray())
        bb.putInt(8, kernel.size)
        bb.putInt(12, ramdisk.size)
        bb.putInt(20, 1584) // header_size
        bb.putInt(40, 4)    // header_version
        val cmd = cmdline.toByteArray()
        System.arraycopy(cmd, 0, img, 44, minOf(cmd.size, 1535))
        if (kernel.isNotEmpty()) System.arraycopy(kernel, 0, img, page, kernel.size)
        if (ramdisk.isNotEmpty()) System.arraycopy(ramdisk, 0, img, page + align(kernel.size, page), ramdisk.size)
        return File.createTempFile("boot-v4-", ".img").apply { writeBytes(img); deleteOnExit() }
    }

    private fun buildBootV2(kernel: ByteArray, ramdisk: ByteArray, cmdline: String, extraCmdline: String): File {
        val page = 4096
        val total = page + align(kernel.size, page) + align(ramdisk.size, page)
        val img = ByteArray(total)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("ANDROID!".toByteArray())
        bb.putInt(8, kernel.size)
        bb.putInt(16, ramdisk.size)
        bb.putInt(36, page)
        bb.putInt(40, 2)
        val cmd = cmdline.toByteArray()
        System.arraycopy(cmd, 0, img, 64, minOf(cmd.size, 511))
        val extra = extraCmdline.toByteArray()
        System.arraycopy(extra, 0, img, 608, minOf(extra.size, 1023))
        if (kernel.isNotEmpty()) System.arraycopy(kernel, 0, img, page, kernel.size)
        if (ramdisk.isNotEmpty()) System.arraycopy(ramdisk, 0, img, page + align(kernel.size, page), ramdisk.size)
        return File.createTempFile("boot-v2-", ".img").apply { writeBytes(img); deleteOnExit() }
    }

    private fun buildVendorBoot(version: Int, ramdisk: ByteArray, cmdline: String): File {
        val page = 4096
        val headerSize = if (version >= 4) 2128 else 2112
        val ramdiskOffset = align(headerSize, page)
        val total = ramdiskOffset + align(ramdisk.size, page)
        val img = ByteArray(total)
        val bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("VNDRBOOT".toByteArray())
        bb.putInt(8, version)
        bb.putInt(12, page)
        bb.putInt(24, ramdisk.size)
        val cmd = cmdline.toByteArray()
        System.arraycopy(cmd, 0, img, 28, minOf(cmd.size, 2047))
        bb.putInt(2096, headerSize)
        if (ramdisk.isNotEmpty()) System.arraycopy(ramdisk, 0, img, ramdiskOffset, ramdisk.size)
        return File.createTempFile("vendor-boot-v$version-", ".img").apply { writeBytes(img); deleteOnExit() }
    }

    @Test fun detectsAllKernelSupportedCompressionFormats() {
        assertEquals(CompressionFormat.GZIP, Images.detectCompression(byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00)))
        assertEquals(CompressionFormat.BZIP2, Images.detectCompression("BZh91AY".toByteArray()))
        assertEquals(CompressionFormat.LZMA, Images.detectCompression(byteArrayOf(0x5d, 0x00, 0x00, 0x80.toByte(), 0x00)))
        assertEquals(CompressionFormat.XZ, Images.detectCompression(byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)))
        assertEquals(
            CompressionFormat.LZO,
            Images.detectCompression(byteArrayOf(0x89.toByte(), 0x4c, 0x5a, 0x4f, 0x00, 0x0d, 0x0a, 0x1a, 0x0a)),
        )
        assertEquals(CompressionFormat.LZ4, Images.detectCompression(byteArrayOf(0x04, 0x22, 0x4d, 0x18)))
        assertEquals(CompressionFormat.LZ4_LEGACY, Images.detectCompression(byteArrayOf(0x02, 0x21, 0x4c, 0x18)))
        assertEquals(CompressionFormat.ZSTD, Images.detectCompression(byteArrayOf(0x28, 0xb5.toByte(), 0x2f, 0xfd.toByte())))
        assertEquals(CompressionFormat.NONE, Images.detectCompression("07070100000000".toByteArray()))
        val arm64 = ByteArray(64).also { "ARMd".toByteArray().copyInto(it, 0x38) }
        assertEquals(CompressionFormat.NONE, Images.detectCompression(arm64))
    }

    @Test fun inspectsGkiBootWithUncompressedGzipLz4AndLz4LegacyKernels() {
        val rawKernel = ByteArray(2048).also {
            "ARMd".toByteArray().copyInto(it, 0x38)
            // Include a printk format string before the real banner to verify the scanner skips it.
            val fake = "Linux version %s (%s) %s\u0000".toByteArray()
            fake.copyInto(it, 128)
            "$sampleBanner\u0000".toByteArray().copyInto(it, 512)
        }
        val cases = listOf(
            CompressionFormat.NONE to rawKernel,
            CompressionFormat.GZIP to gzip(rawKernel),
            CompressionFormat.LZ4 to lz4Frame(rawKernel),
            CompressionFormat.LZ4_LEGACY to lz4Legacy(rawKernel, lgTrailer = false),
        )
        for ((expectedFormat, payload) in cases) {
            val file = buildBootV4(payload, ByteArray(0), "console=ttyMSM0,115200n8 earlycon")
            val details = SlotImageInspector.inspectFile(file, "boot", "boot_a")
            assertNull(details.error)
            assertEquals(4, details.headerVersion)
            assertEquals("console=ttyMSM0,115200n8 earlycon", details.cmdline)
            assertNull(details.ramdisk)
            val kernel = requireNotNull(details.kernel)
            assertEquals(expectedFormat, kernel.compression)
            assertEquals(payload.size.toLong(), kernel.size)
            assertEquals(sha256(payload), kernel.sha256)
            assertEquals(sampleBanner, kernel.versionString)
            assertEquals("Mar 19, 2024 10:22:31 UTC", kernel.buildTimestamp)
        }
    }

    @Test fun inspectsBootV2ExtraCmdlineAndRamdisk() {
        val rawKernel = ("padding\u0000$sampleBanner\u0000").toByteArray()
        val ramdisk = gzip("070701initrd".toByteArray())
        val file = buildBootV2(rawKernel, ramdisk, "androidboot.hardware=qcom", "quiet loglevel=4")
        val details = SlotImageInspector.inspectFile(file, "boot", "boot_b")
        assertEquals(2, details.headerVersion)
        assertEquals("androidboot.hardware=qcom quiet loglevel=4", details.cmdline)
        assertEquals(sha256(rawKernel), details.kernel?.sha256)
        assertEquals(CompressionFormat.GZIP, details.ramdisk?.compression)
        assertEquals(ramdisk.size.toLong(), details.ramdisk?.size)
        assertEquals(sha256(ramdisk), details.ramdisk?.sha256)
    }

    @Test fun inspectsInitBootVendorBootAndVendorKernelBootIncludingLz4LgRamdisk() {
        val cpio = "07070100000000TRAILER!!!".toByteArray()
        val initRamdisk = lz4Frame(cpio)
        val initBoot = buildBootV4(ByteArray(0), initRamdisk, "androidboot.init_boot=1")
        val initDetails = SlotImageInspector.inspectFile(initBoot, "init_boot", "init_boot_b")
        assertNull(initDetails.kernel)
        assertEquals("androidboot.init_boot=1", initDetails.cmdline)
        assertEquals(CompressionFormat.LZ4, initDetails.ramdisk?.compression)
        assertEquals(initRamdisk.size.toLong(), initDetails.ramdisk?.size)
        assertEquals(sha256(initRamdisk), initDetails.ramdisk?.sha256)

        val vendorRamdisk = lz4Legacy(cpio, lgTrailer = true)
        val vendorBoot = buildVendorBoot(4, vendorRamdisk, "androidboot.vendor=1")
        val vendorDetails = SlotImageInspector.inspectFile(vendorBoot, "vendor_boot", "vendor_boot_a")
        assertNull(vendorDetails.kernel)
        assertEquals(4, vendorDetails.headerVersion)
        assertEquals("androidboot.vendor=1", vendorDetails.cmdline)
        assertEquals(CompressionFormat.LZ4_LG, vendorDetails.ramdisk?.compression)
        assertEquals(vendorRamdisk.size.toLong(), vendorDetails.ramdisk?.size)
        assertEquals(sha256(vendorRamdisk), vendorDetails.ramdisk?.sha256)

        val vkbRamdisk = lz4Legacy(cpio, lgTrailer = false)
        val vendorKernelBoot = buildVendorBoot(4, vkbRamdisk, "module.async_probe=1")
        val vkbDetails = SlotImageInspector.inspectFile(vendorKernelBoot, "vendor_kernel_boot", "vendor_kernel_boot_b")
        assertNull(vkbDetails.kernel)
        assertEquals("module.async_probe=1", vkbDetails.cmdline)
        assertEquals(CompressionFormat.LZ4_LEGACY, vkbDetails.ramdisk?.compression)
        assertEquals(vkbRamdisk.size.toLong(), vkbDetails.ramdisk?.size)
        assertEquals(sha256(vkbRamdisk), vkbDetails.ramdisk?.sha256)
    }

    @Test fun exportsExactKernelAndRamdiskBytesWithExpectedFilenames() = runTest {
        val kernelBytes = gzip(("ARMd$sampleBanner\u0000").toByteArray())
        val bootFile = buildBootV4(kernelBytes, ByteArray(0), "")
        val bootExports = SlotImageInspector.discoverFileExportables(bootFile, "boot", "boot_a")
        assertEquals(1, bootExports.size)
        val kernelExport = bootExports.single()
        assertEquals(ComponentKind.KERNEL, kernelExport.kind)
        assertEquals("kernel-boot_a.gz", kernelExport.suggestedFilename)
        val exportedKernel = ByteArrayOutputStream().also { SlotImageInspector.exportComponent(kernelExport, it) }.toByteArray()
        assertArrayEquals(kernelBytes, exportedKernel)

        val ramdiskBytes = "070701vendor_modules".toByteArray()
        val vendorFile = buildVendorBoot(4, ramdiskBytes, "")
        val vendorExports = SlotImageInspector.discoverFileExportables(vendorFile, "vendor_kernel_boot", "vendor_kernel_boot_b")
        assertEquals(1, vendorExports.size)
        val ramdiskExport = vendorExports.single()
        assertEquals(ComponentKind.RAMDISK, ramdiskExport.kind)
        assertEquals("ramdisk-vendor_kernel_boot_b.cpio", ramdiskExport.suggestedFilename)
        val exportedRamdisk = ByteArrayOutputStream().also { SlotImageInspector.exportComponent(ramdiskExport, it) }.toByteArray()
        assertArrayEquals(ramdiskBytes, exportedRamdisk)

        val zipBytes = ByteArrayOutputStream().also {
            SlotImageInspector.exportComponentsZip(listOf(kernelExport, ramdiskExport), it)
        }.toByteArray()
        val entries = LinkedHashMap<String, ByteArray>()
        java.util.zip.ZipInputStream(zipBytes.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        assertArrayEquals(kernelBytes, entries["kernel-boot_a.gz"])
        assertArrayEquals(ramdiskBytes, entries["ramdisk-vendor_kernel_boot_b.cpio"])
    }

    private fun treeBlob() = ByteBuffer.allocate(72).apply {
            putInt(0xd00dfeed.toInt()).putInt(72).putInt(56).putInt(72).putInt(40)
            putInt(17).putInt(16).putInt(0).putInt(0).putInt(16)
            position(56)
            putInt(1).putInt(0).putInt(2).putInt(9)
        }.array()

    @Test fun manualTreeReplacesOnlyTheDiscoveredRegion() = runTest {
        val blob = treeBlob()
        val tree = File.createTempFile("tree", ".dtb").apply { deleteOnExit() }
        tree.writeBytes(blob + blob.copyOf(50))
        assertEquals(ImageKind.UNKNOWN, Images.manualImage(tree, "dtb.img").kind)
        tree.writeBytes(blob)
        assertEquals(ImageKind.DTB, Images.manualImage(tree, "dtb").kind)
        val vendor = buildVendorBoot(4, ByteArray(4097), "")
        val header = vendor.readBytes()
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(2100, blob.size * 2)
        val trailer = ByteArray(4096) { 0x41 }
        vendor.writeBytes(header + blob + blob + trailer)
        val part = SlotImageInspector.discoverFileExportables(vendor, "vendor_boot", "vendor_boot_b")
            .single { it.kind == ComponentKind.DTB }
        DeviceTree.replace(vendor, tree, part)
        val expected = header + blob + ByteArray(blob.size) + trailer
        assertArrayEquals(expected, vendor.readBytes())
        tree.writeBytes(blob + blob + blob)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { DeviceTree.replace(vendor, tree, part) }
        assertArrayEquals(expected, vendor.readBytes())
    }

    @Test fun manualTreeTablesAreDistinctFromOverlaysAndVendorTargetsStayExplicit() {
        val table = ByteBuffer.allocate(136).apply {
            putInt(0xd7b7ab1e.toInt()).putInt(136).putInt(32).putInt(32).putInt(1).putInt(32)
            position(32)
            putInt(72).putInt(64)
            position(64)
            put(treeBlob())
        }.array()
        val file = File.createTempFile("table", ".img").apply { writeBytes(table); deleteOnExit() }
        assertEquals(ImageKind.DTB, Images.manualImage(file, "dtb-vendor_boot_a.img").kind)
        assertEquals(ImageKind.DTBO, Images.manualImage(file, "dtbo.img").kind)
        ByteBuffer.wrap(table).putInt(36, 132)
        file.writeBytes(table)
        assertEquals(ImageKind.UNKNOWN, Images.manualImage(file, "dtb.img").kind)
        val info = Images.parseFile(buildVendorBoot(4, ByteArray(128), ""))
        assertEquals(listOf("vendor_kernel_boot"), Images.manualPartitions(info, "vendor_kernel_boot_b.img"))
        assertEquals(listOf("vendor_boot"), Images.manualPartitions(info, "vendor_boot.img"))
    }

    @Test fun exportsExactDtbAcrossBootGenerationsAndRejectsTruncation() = runTest {
        val blob = treeBlob()
        val trees = blob + blob
        suspend fun check(file: File, name: String) {
            val part = SlotImageInspector.discoverFileExportables(file, name, name + "_b")
                .single { it.kind == ComponentKind.DTB }
            assertEquals("dtb-" + name + "_b.img", part.suggestedFilename)
            val out = ByteArrayOutputStream()
            assertEquals(sha256(trees), SlotImageInspector.exportComponent(part, out))
            assertArrayEquals(trees, out.toByteArray())
        }
        val boot = buildBootV2(ByteArray(512), ByteArray(400), "", "")
        val header = boot.readBytes()
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(24, 1024).putInt(1632, 8).putInt(1648, trees.size)
        boot.writeBytes(header + ByteArray(8192) + trees)
        check(boot, "boot")
        boot.writeBytes(header + ByteArray(8192) + blob)
        assertEquals(0, SlotImageInspector.discoverFileExportables(boot, "boot", "boot")
            .count { it.kind == ComponentKind.DTB })
        for (version in 3..4) {
            val vendor = buildVendorBoot(version, ByteArray(4100), "")
            val bytes = vendor.readBytes()
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(2100, trees.size)
            vendor.writeBytes(bytes + trees + ByteArray(1024))
            check(vendor, "vendor_boot")
            check(vendor, "vendor_kernel_boot")
        }
        val appended = buildBootV2(ByteArray(65530) + trees, ByteArray(4), "", "")
        check(appended, "boot")
        appended.writeBytes(trees + ByteArray(8192))
        check(appended, "dtb")
    }

    @Test fun scannerFindsBannerSplitAcrossChunks() {
        val bytes = ("prefix\u0000$sampleBanner\u0000suffix").toByteArray()
        val scanner = KernelVersionScanner()
        var offset = 0
        while (offset < bytes.size) {
            val step = minOf(17, bytes.size - offset)
            scanner.feed(bytes, offset, step)
            offset += step
        }
        scanner.finish()
        assertEquals(sampleBanner, scanner.bestMatch())
    }
}
