package io.github.kernelpilot

import io.github.kernelpilot.monitor.DisplayFrameHistory
import io.github.kernelpilot.monitor.PresentationHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayFrameHistoryTest {
    private val history = DisplayFrameHistory()
    private val now = 10_000_000_000L

    @Test fun countsOnlyAppAndTaskPresentsAndDeduplicatesDisplayPresents() {
        val lines = timeline(
            frame("0.00", 10, "Wallpaper"),
            frame("500.00", 11, launcher, overlay),
            frame("508.33", 12, "Task=1#33"),
            frame("516.67", 13, "Task=1#33"),
            frame("516.67", 14, app),
            frame("525.00", 15, app),
            frame("560.00", 16, overlay, "VRI-#199", "VRI-StatusBar#76"),
        )
        assertEquals(120f, history.fps(lines, now)!!, 0.2f)
    }

    @Test fun alignsRebasedOverlappingDumpsAndPreservesGenuineDroppedFrames() {
        val first = timeline(frame("100.00", 1, launcher), frame("110.00", 2, launcher), frame("120.00", 3, launcher))
        val second = timeline(frame("1.03", 2, launcher + " [*] "), frame("11.02", 3, launcher + " [*] "),
            frame("31.02", 4, app), frame("41.02", 5, app))
        assertEquals(100f, history.fps(first, now)!!, 0.1f)
        // Five unique actual presents over 50 ms, including a missed interval across the transition.
        assertEquals(80f, history.fps(second, now + 183_000_000L)!!, 0.2f)
        assertEquals(80f, history.fps(second, now + 253_000_000L)!!, 0.2f)
    }

    @Test fun agesOutContentWhileOnlyTheOverlayUpdates() {
        val frames = listOf(frame("10.00", 1, launcher), frame("18.33", 2, launcher), frame("26.67", 3, launcher))
        val lines = timeline(*frames.toTypedArray())
        assertEquals(120f, history.fps(lines, now)!!, 0.2f)
        assertEquals(0f, history.fps(lines, now + 800_000_000L)!!, 0f)
        assertEquals(0f, history.fps(timeline(*(frames + listOf(frame("827.00", 4, overlay))).toTypedArray()),
            now + 900_000_000L)!!, 0f)
    }

    @Test fun skipsDropsAndInvalidPresents() {
        val lines = timeline(
            frame("-1.00", 1, app),
            frame("9223372036854.78", 2, app),
            frame("25.00", 3, overlay) + listOf("    Layer - TX - " + app, "    Present State : Dropped"),
        )
        assertEquals(0f, history.fps(lines, now)!!, 0f)
        assertEquals(0f, history.fps(timeline(), now)!!, 0f)
        assertNull(history.fps(listOf("Unknown option"), now))
    }

    @Test fun legacyLayerSwitchStartsFromItsOwnTimestampHistory() {
        val surface = PresentationHistory()
        assertEquals(100f, surface.fps("old", listOf(now - 20_000_000L, now - 10_000_000L, now), now)!!, .01f)
        val next = now + 100_000_000L
        assertNull(surface.fps("new", listOf(next), next))
        assertEquals(50f, surface.fps("new", listOf(next, next + 20_000_000L), next + 300_000_000L)!!, .01f)
        assertEquals(0f, surface.fps("new", listOf(next), next + 900_000_000L)!!, .01f)
    }

    @Test fun overlappingAndOverwritten185HzHistoriesKeepTheActualRate() {
        val period = 1000.0 / 185
        fun dump(first: Int) = timeline(*Array(64) { index ->
            val relative = "%.2f".format(java.util.Locale.US, index * period)
            frame(relative, first + index, app)
        })
        assertEquals(185f, history.fps(dump(0), now)!!, 0.1f)
        assertEquals(185f, history.fps(dump(46), now + 250_000_000L)!!, 0.1f)
        assertEquals(185f, history.fps(dump(140), now + 760_000_000L)!!, 0.1f)
    }

    private fun timeline(vararg frames: List<String>): List<String> =
        listOf("Number of display frames : " + frames.size) + frames.flatMap { it }

    private fun frame(presentMs: String, token: Int, vararg layers: String): List<String> = buildList {
        add("Display Frame 0")
        add("Actual   \t|\t0.00\t|\t0.00\t|" + presentMs)
        layers.forEach {
            add("    Layer - TX - " + it)
            add("    Token: " + token)
            add("    Present State : Presented")
        }
    }

    private companion object {
        const val overlay = "VRI-KernelPilot PerfMon#123"
        const val launcher = "VRI-com.android.launcher3/.Launcher#42"
        const val app = "VRI-com.example/.MainActivity#72"
    }
}
