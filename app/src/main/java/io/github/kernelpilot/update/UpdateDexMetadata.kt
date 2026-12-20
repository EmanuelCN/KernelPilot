package io.github.kernelpilot.update

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Older installers need the matching ART profile in a .dm alongside the APK. */
internal object UpdateDexMetadata {
    private const val MAX_PROFILE = 2 * 1024 * 1024
    private const val MAX_INFLATED = 8 * 1024 * 1024

    fun forApk(apk: File, sdk: Int, packageName: String, versionCode: Long): ByteArray? {
        val path = when (sdk) {
            in 28..30 -> "assets/dexopt/baseline.prof"
            in 31..34 -> "assets/art-profile/baseline.prof"
            else -> return null
        }
        try {
            val profile = ZipFile(apk).use { zip ->
                val entry = zip.getEntry(path) ?: return null
                if (entry.size !in 1L..MAX_PROFILE.toLong()) return null
                val bytes = ByteArray(entry.size.toInt())
                DataInputStream(zip.getInputStream(entry)).use {
                    it.readFully(bytes)
                    require(it.read() == -1)
                }
                require(CRC32().apply { update(bytes) }.value == entry.crc)
                val version = if (sdk <= 30) "010" else "015"
                require(bytes.decodeToString(0, 8) == "pro\u0000$version\u0000")
                val header = bytes.buffer(8, bytes.size - 8)
                if (sdk <= 30) header.checkP(zip) else header.checkS(zip)
                bytes
            }
            val manifest = buildJsonObject {
                put("packageName", packageName)
                put("versionCode", versionCode)
            }
            val result = ByteArrayOutputStream()
            ZipOutputStream(result).use {
                it.putNextEntry(ZipEntry("primary.prof"))
                it.write(profile)
                it.putNextEntry(ZipEntry("manifest.json"))
                it.write(manifest.toString().encodeToByteArray())
            }
            return result.toByteArray()
        } catch (_: Exception) {
            // Missing or malformed optional metadata must never block the APK update.
            return null
        }
    }

    // P–R store the DEX headers together at the start of one deflated payload.
    private fun ByteBuffer.checkP(zip: ZipFile) {
        val count = get().toInt() and 0xff
        val rawSize = int
        val size = int
        require(count > 0 && size == remaining())
        val data = inflate(position(), size, rawSize)
        var payload = 0L
        repeat(count) {
            val keyLength = data.u16()
            val classes = data.u16()
            val hotMethodsSize = data.int
            val checksum = data.int
            val methods = data.int
            require(hotMethodsSize >= 0 && methods >= 0)
            data.checkDex(zip, keyLength, checksum)
            // Two bitmap flags per method, rounded up to whole bytes.
            payload += hotMethodsSize + classes * 2L + (methods + 3L) / 4
        }
        require(payload == data.remaining().toLong())
    }

    // S–U put the DEX records in the first, uncompressed section.
    private fun ByteBuffer.checkS(zip: ZipFile) {
        val sections = int
        require(sections in 1..remaining() / 16)
        var next = position() + sections * 16
        var budget = MAX_INFLATED
        repeat(sections) { index ->
            val type = int
            val offset = int
            val size = int
            val rawSize = int
            require(offset == next && size in 0..limit() - offset)
            next += size
            if (index == 0) {
                require(type == 0 && rawSize == 0)
                val dex = array().buffer(offset, size)
                val count = dex.u16()
                require(count > 0)
                repeat(count) {
                    val checksum = dex.int
                    dex.int // Type ID count
                    dex.int // Method ID count
                    dex.checkDex(zip, dex.u16(), checksum)
                }
                require(!dex.hasRemaining())
            } else if (rawSize != 0) {
                require(rawSize in 1..budget)
                inflate(offset, size, rawSize)
                budget -= rawSize
            }
        }
        require(next == limit())
    }

    private fun ByteBuffer.checkDex(zip: ZipFile, keyLength: Int, checksum: Int) {
        val key = ByteArray(keyLength)
        get(key)
        require(zip.getEntry(key.decodeToString())?.crc == (checksum.toLong() and 0xffffffffL))
    }

    private fun ByteBuffer.inflate(offset: Int, size: Int, rawSize: Int): ByteBuffer {
        require(rawSize in 1..MAX_INFLATED)
        val inflater = Inflater()
        try {
            inflater.setInput(array(), offset, size)
            val bytes = ByteArray(rawSize)
            require(inflater.inflate(bytes) == rawSize && inflater.finished() && inflater.remaining == 0)
            return bytes.buffer(0, rawSize)
        } finally {
            inflater.end()
        }
    }

    private fun ByteBuffer.u16() = short.toInt() and 0xffff

    private fun ByteArray.buffer(offset: Int, size: Int) =
        ByteBuffer.wrap(this, offset, size).order(ByteOrder.LITTLE_ENDIAN)
}
