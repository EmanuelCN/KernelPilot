package io.github.kernelpilot.flash

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Locate an FDT sequence without buffering an entire boot image or including partition padding. */
internal object DeviceTree {
    data class Region(val offset: Long, val size: Long)

    private const val FDT = 0xd00dfeedL
    private const val TABLE = 0xd7b7ab1eL
    private const val HEADER = 40

    private fun length(bytes: ByteArray, start: Int, available: Long): Long? {
        val b = ByteBuffer.wrap(bytes)
        fun word(at: Int) = b.getInt(start + at).toLong() and 0xffffffffL
        val size = word(4)
        if (size !in 32..available) return null
        return when (word(0)) {
            FDT -> size.takeIf {
                size >= HEADER && word(20) in 16..17 && word(24) <= word(20) &&
                    word(8) in 36 until size && word(12) in 36..size && word(16) in 36 until size &&
                    word(12) + word(32) <= size && (word(20) == 16L || word(8) + word(36) <= size)
            }
            TABLE -> size.takeIf {
                word(8) in 32..size && word(12) in 32..size && word(16) > 0 &&
                    word(20) >= word(8) && word(16) <= (size - word(20)) / word(12)
            }
            else -> null
        }
    }

    fun validHeader(bytes: ByteArray, size: Long): Boolean {
        if (bytes.size < 32) return false
        if (bytes.decodeToString(0, 4) == "QCDT") {
            val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val stride = qcdtStride(header.getInt(4)) ?: return false
            return header.getInt(8).toLong() in 1..((size - 12) / stride)
        }
        return bytes.size >= HEADER && length(bytes, 0, size) != null
    }

    private fun qcdtStride(version: Int) = when (version) {
        1 -> 20
        2 -> 24
        3 -> 40
        else -> null
    }

    // Keep the section allocation intact. Bootconfig, ramdisk tables and other trailing
    // data must stay at the same offsets, even for a shorter concatenated tree.
    internal fun replace(image: File, tree: File, component: ExportableComponent) {
        require(component.kind == ComponentKind.DTB && component.offset > 0 &&
            component.size <= image.length() - component.offset && tree.length() in 1..component.size)
        require(validImage(tree)) { "Invalid device tree" }
        RandomAccessFile(image, "rw").use { out ->
            out.seek(component.offset)
            val magic = out.readInt()
            out.seek(component.offset)
            DataInputStream(tree.inputStream().buffered()).use { input ->
                require(input.readInt() == magic) { "Device tree formats differ" }
                out.writeInt(magic)
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
                buffer.fill(0)
                val end = component.offset + component.size
                while (out.filePointer < end) out.write(buffer, 0, minOf(buffer.size.toLong(), end - out.filePointer).toInt())
            }
            out.fd.sync()
        }
    }

    fun validImage(file: File): Boolean {
        val size = file.length()
        val header = ByteArray(HEADER)
        if (size < HEADER) return false
        RandomAccessFile(file, "r").use { input ->
            input.readFully(header)
            if (!validHeader(header, size)) return false
            val qcdt = header.decodeToString(0, 4) == "QCDT"
            val words = ByteBuffer.wrap(header)
            if (qcdt || words.getInt(0) == TABLE.toInt()) {
                if (qcdt) words.order(ByteOrder.LITTLE_ENDIAN)
                fun word(at: Int) = words.getInt(at).toLong() and 0xffffffffL
                val count = word(if (qcdt) 8 else 16)
                val stride = if (qcdt) qcdtStride(words.getInt(4))!!.toLong() else word(12)
                val start = if (qcdt) 12L else word(20)
                val limit = if (qcdt) size else word(4)
                val entry = ByteArray(8)
                for (i in 0 until count) {
                    input.seek(start + i * stride + if (qcdt) stride - 8 else 0)
                    input.readFully(entry)
                    val pair = ByteBuffer.wrap(entry).order(words.order())
                    val offset = pair.getInt(if (qcdt) 0 else 4).toLong() and 0xffffffffL
                    val entrySize = pair.getInt(if (qcdt) 4 else 0).toLong() and 0xffffffffL
                    if (offset < start + count * stride || entrySize !in HEADER..(limit - offset)) return false
                    input.seek(offset)
                    input.readFully(header)
                    if (length(header, 0, entrySize) == null || ByteBuffer.wrap(header).int != FDT.toInt()) return false
                }
                return true
            }
        }
        return file.inputStream().use { find(it, size, standalone = true, strict = true) != null }
    }

    fun find(input: InputStream, size: Long, standalone: Boolean, strict: Boolean = false): Region? {
        val buffer = ByteArray(65536 + HEADER - 1)
        var carry = 0
        var position = 0L
        var first = -1L
        var end = 0L
        while (position + carry < size) {
            val count = input.read(buffer, carry, minOf(size - position - carry, 65536L).toInt())
            if (count <= 0) return null
            val used = carry + count
            val limit = if (position + used == size) used else (used - HEADER + 1).coerceAtLeast(0)
            var i = 0
            while (i < limit) {
                val at = position + i
                if (at < end) {
                    i += minOf(end - at, (limit - i).toLong()).toInt()
                    continue
                }
                val byte = buffer[i].toInt() and 255
                if (byte == 0 && first >= 0) {
                    i++
                    continue
                }
                val length = if ((byte == 0xd0 || byte == 0xd7) && used - i >= HEADER)
                    length(buffer, i, size - at) else null
                if (length != null) {
                    if (first < 0) first = at
                    end = at + length
                } else if (standalone) {
                    return if (!strict && first == 0L) Region(0, end) else null
                } else {
                    // Ignore embedded FDTs in the kernel body. Only accept a complete suffix.
                    first = -1L
                }
                i++
            }
            carry = used - limit
            buffer.copyInto(buffer, 0, limit, used)
            position += limit
        }
        return if (first >= 0) Region(first, end - first) else null
    }
}
