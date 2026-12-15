package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Parse.KmsgRecord
import io.github.kernelpilot.monitor.KernelLogStream
import io.github.kernelpilot.ui.screens.KernelLogHistory
import io.github.kernelpilot.ui.screens.findKernelLogMatches
import io.github.kernelpilot.ui.screens.logListIndex
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class KernelLogHistoryTest {
    private fun batch(rows: List<KmsgRecord>) =
        KernelLogStream.Batch(rows, rows.sumOf(KernelLogStream::recordSize), initial = false)

    @Test fun filteredSearchAndSaveUseTheSameSnapshot() = runTest {
        val records = listOf(
            KmsgRecord(1, -1, 3, "GPU error"), KmsgRecord(2, -1, 4, "GPU warning"),
            KmsgRecord(3, -1, 2, "GPU fatal"), KmsgRecord(4, -1, 6, "GPU info"),
        )
        var history = KernelLogHistory().append(batch(records))
        val saved = history.rows(errorsOnly = true)
        assertEquals(listOf(1L, 3L), findKernelLogMatches(saved, "gpu").sequences)
        assertEquals(1, logListIndex(saved, 1))
        assertEquals(-1, logListIndex(saved, 2))
        history = history.append(batch(listOf(KmsgRecord(5, -1, 7, "debug"))))
        assertSame(saved, history.rows(true))
        history = history.append(batch(listOf(KmsgRecord(6, -1, 3, "error"))))
        assertEquals(listOf(1L, 3L), saved.map { it.seq })
        assertEquals(listOf(1L, 3L, 6L), history.rows(true).map { it.seq })
        assertEquals((1L..6L).toList(), history.rows(false).map { it.seq })
    }

    @Test fun evictsByBytesAcrossPagesWithoutChangingEarlierSnapshots() {
        // Each record accounts for 32 KiB. The history fits exactly 1024 of them.
        val message = "x".repeat(16 * 1024 - 32)
        val rows = List(4096) { KmsgRecord(it.toLong(), 0, it % 8, message) }
        var history = KernelLogHistory()
        var end = 0
        for (count in listOf(1000, 24, 1, 255, 257, 533, 1002, 1024)) {
            val previous = history.rows(false)
            val before = end
            end += count
            history = history.append(batch(rows.subList(before, end)))
            val expected = rows.subList((end - 1024).coerceAtLeast(0), end)
            assertEquals(expected, history.rows(false))
            assertEquals(expected.filter { it.priority <= 3 }, history.rows(true))
            assertEquals(rows.subList((before - 1024).coerceAtLeast(0), before), previous)
        }
    }
}
