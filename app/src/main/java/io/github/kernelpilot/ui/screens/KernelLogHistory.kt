package io.github.kernelpilot.ui.screens

import io.github.kernelpilot.core.parse.Parse.KmsgRecord
import io.github.kernelpilot.monitor.KernelLogStream
import java.util.RandomAccess

internal fun isKernelLogError(record: KmsgRecord): Boolean = record.priority <= 3

internal fun kernelLogErrors(records: List<KmsgRecord>): List<KmsgRecord> =
    records.filter(::isKernelLogError)

// Keep snapshots immutable for the lazy list, background search and pending exports.
// Removing a prefix from a SnapshotStateList shifts the remaining rows once per removal.
private const val PAGE_SIZE = 256

private class LogRows(
    private val pages: List<List<KmsgRecord>> = emptyList(),
    private val offset: Int = 0,
    override val size: Int = 0,
) : AbstractList<KmsgRecord>(), RandomAccess {
    override fun get(index: Int): KmsgRecord {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        val position = offset + index
        return pages[position / PAGE_SIZE][position % PAGE_SIZE]
    }

    fun update(expired: Int, added: List<KmsgRecord>): LogRows {
        if (expired == 0 && added.isEmpty()) return this
        if (expired == size) return LogRows(added.chunked(PAGE_SIZE), size = added.size)

        // Share full pages. Only the unfinished tail needs to be copied on append.
        val start = offset + expired
        val next = ArrayList(pages.subList(start / PAGE_SIZE, pages.size))
        val room = PAGE_SIZE - next.last().size
        val fill = minOf(room, added.size)
        if (fill > 0) next[next.lastIndex] = next.last() + added.subList(0, fill)
        if (fill < added.size) next.addAll(added.subList(fill, added.size).chunked(PAGE_SIZE))
        return LogRows(next, start % PAGE_SIZE, size - expired + added.size)
    }
}

internal class KernelLogHistory private constructor(
    private val all: LogRows,
    private val errors: LogRows,
    private val bytes: Int,
) {
    constructor() : this(LogRows(), LogRows(), 0)

    fun rows(errorsOnly: Boolean): List<KmsgRecord> = if (errorsOnly) errors else all

    fun append(batch: KernelLogStream.Batch): KernelLogHistory {
        if (batch.records.isEmpty()) return this
        // The stream already caps each batch at HISTORY_BYTES.
        var total = bytes + batch.bytes
        var expired = 0
        var expiredErrors = 0
        while (total > KernelLogStream.HISTORY_BYTES && expired < all.size) {
            val row = all[expired++]
            total -= KernelLogStream.recordSize(row)
            if (isKernelLogError(row)) expiredErrors++
        }
        return KernelLogHistory(
            all.update(expired, batch.records),
            errors.update(expiredErrors, kernelLogErrors(batch.records)),
            total,
        )
    }
}
