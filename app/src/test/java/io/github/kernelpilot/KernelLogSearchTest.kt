package io.github.kernelpilot

import io.github.kernelpilot.core.parse.Parse
import io.github.kernelpilot.monitor.KernelLogStream
import io.github.kernelpilot.ui.screens.findKernelLogMatches
import io.github.kernelpilot.ui.screens.kernelLogErrors
import io.github.kernelpilot.ui.screens.kernelLogFilename
import io.github.kernelpilot.ui.screens.logListIndex
import io.github.kernelpilot.ui.screens.logMatchRanges
import java.util.Calendar
import java.util.GregorianCalendar
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class KernelLogSearchTest {
    private fun row(seq: Long, message: String) = Parse.KmsgRecord(seq, 0, 6, message)

    @Test fun logcatResumesWithoutLosingSameMillisecondRecords() {
        val cursor = KernelLogStream.LogcatCursor(emptyList())
        val prefix = "12-14 08:15:39.123  1234  2345 "
        val error = prefix + "E Tag     : error"
        val rows = listOf(error, error, prefix + "W App     : warning").mapNotNull(cursor::parse)
        assertEquals(3, rows.size)
        assertEquals(rows.take(2), kernelLogErrors(rows))
        val resumed = KernelLogStream.LogcatCursor(rows)
        val next = (rows.map { it.message } + error + "--------- beginning of main").mapNotNull(resumed::parse)
        assertEquals(4L, next.single().seq)
        assertEquals(error, next.single().message)
    }

    @Test fun exportFilenameUsesDayWeekdayAnd24HourTime() {
        val timestamp = GregorianCalendar(2026, Calendar.OCTOBER, 20, 20, 1).time
        assertEquals("LOGCAT-ERRORS-20-Tue-20:01.txt", kernelLogFilename(timestamp, errorsOnly = true, logcat = true))
        assertEquals("DMESG-20-Tue-20:01.txt", kernelLogFilename(timestamp))
        assertEquals("DMESG-ERRORS-20-Tue-20:01.txt", kernelLogFilename(timestamp, errorsOnly = true))
    }

    @Test fun errorExportKeepsOnlyRedHighlightedPriorities() {
        val records = listOf(
            Parse.KmsgRecord(1, 0, 0, "emerg"),
            Parse.KmsgRecord(2, 0, 2, "crit"),
            Parse.KmsgRecord(3, 0, 3, "err"),
            Parse.KmsgRecord(4, 0, 4, "warn"),
            Parse.KmsgRecord(5, 0, 6, "info"),
        )
        assertEquals(listOf(1L, 2L, 3L), kernelLogErrors(records).map { it.seq })
    }

    @Test fun matchPointsIntoUnfilteredReversedHistory() = runTest {
        val records = listOf(row(1, "before"), row(3, "GPU Ready"), row(4, "after"), row(7, "gpu idle"))
        val matches = findKernelLogMatches(records, "gPu")
        assertEquals(listOf(3L, 7L), matches.sequences)
        assertEquals(2, logListIndex(records, 3))
        assertEquals(listOf("gpu idle", "after", "GPU Ready", "before"), records.asReversed().map { it.message })
    }

    @Test fun incrementalMatchesKeepTheirSequenceWhenHistoryChanges() = runTest {
        val first = listOf(row(1, "gpu ready"), row(3, "other"), row(4, "GPU idle"))
        val previous = findKernelLogMatches(first, "gpu")
        val revised = listOf(row(3, "other"), row(4, "GPU idle"), row(5, "gpu busy"))
        val updated = findKernelLogMatches(revised, "gpu", previous)
        assertEquals(listOf(4L, 5L), updated.sequences)
        assertEquals(1, logListIndex(revised, 4))
        assertEquals(-1, logListIndex(revised, 1))
    }

    @Test fun highlightsEveryLiteralOccurrence() {
        assertEquals(listOf(0..2, 4..6), logMatchRanges("Gpu GPU", "gpu"))
        assertEquals(listOf(1..1), logMatchRanges("a.b", "."))
        assertEquals(emptyList<IntRange>(), logMatchRanges("GPU", " "))
    }
}
