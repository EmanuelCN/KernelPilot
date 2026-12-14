package io.github.kernelpilot.flash

import java.io.InputStream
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
            val stride = when (header.getInt(4)) {
                1 -> 20
                2 -> 24
                3 -> 40
                else -> return false
            }
            return header.getInt(8).toLong() in 1..((size - 12) / stride)
        }
        return bytes.size >= HEADER && length(bytes, 0, size) != null
    }

    fun find(input: InputStream, size: Long, standalone: Boolean): Region? {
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
                    return if (first == 0L) Region(0, end) else null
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
