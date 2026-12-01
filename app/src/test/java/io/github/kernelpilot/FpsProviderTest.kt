package io.github.kernelpilot

import io.github.kernelpilot.core.shell.Lane
import io.github.kernelpilot.core.shell.Privileged
import io.github.kernelpilot.core.shell.RootState
import io.github.kernelpilot.core.shell.ShellLane
import io.github.kernelpilot.core.shell.ShellResult
import io.github.kernelpilot.monitor.FpsSource
import io.github.kernelpilot.monitor.presentationDelay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.coroutineContext

class FpsProviderTest {
    @Test fun rapidForegroundSwitchDoesNotReusePreviousAppRate() = runTest {
        val shell = FrameShell()
        val fps = FpsSource(shell) { shell.now }
        assertEquals(100f, fps.sample()!!, .01f)
        shell.now += 200_000_000L
        shell.focus = "other.game/.Play"
        shell.onePresent = true
        assertNull(fps.sample())
        assertEquals(listOf("demo.game/.Play", "other.game/.Play"), shell.listed)
    }

    @Test fun timelineRecoversAfterRepeatedTransientFailures() = runTest {
        val shell = FrameShell()
        val fps = FpsSource(shell) { shell.now }
        repeat(4) {
            assertEquals(100f, fps.sample()!!, .01f)
            shell.now += 1_000_000_000L
        }
        assertEquals(3, shell.timelineQueries)
        shell.timeline = true
        shell.now += 4_000_000_000L
        assertEquals(50f, fps.sample()!!, .01f)
        assertEquals(4, shell.timelineQueries)
    }

    @Test fun highRefreshBudgetAccountsForVrRAndQueryLatency() {
        val requested = 1000L
        val period185 = 5_405_405L
        val retained = period185 * 63
        assertEquals(190L, presentationDelay(requested, 48, 8_333_333, retained, period185, 65))
        assertEquals(25L, presentationDelay(requested, 48, period185, retained, period185, 400))
        assertTrue(presentationDelay(requested, 48, period185, retained, period185, 65) + 65 < retained / 1_000_000)
    }

    private class FrameShell : Privileged {
        override val state = MutableStateFlow(RootState.GRANTED)
        override suspend fun ensure() = true
        var now = 10_000_000_000L
        var focus = "demo.game/.Play"
        var onePresent = false
        var timeline = false
        var timelineQueries = 0
        val listed = ArrayList<String>()

        override suspend fun run(script: String, timeoutMs: Long): ShellResult {
            assertEquals(Lane.FPS, coroutineContext[ShellLane]?.lane)
            val lines = when {
                "--frametimeline" in script -> {
                    timelineQueries++
                    if (timeline) listOf("Number of display frames : 2",
                        "Display Frame 0", "Actual | 0.0", "    Layer - TX - VRI-$focus", "    Token: 1",
                        "    Present State : Presented", "Display Frame 1", "Actual | 20.0",
                        "    Layer - TX - VRI-$focus", "    Token: 2", "    Present State : Presented")
                    else emptyList()
                }
                "dumpsys window" in script -> listOf("mCurrentFocus=Window{abc u0 $focus}")
                "--list" in script -> listOf("VRI-$focus#10").also { listed += focus }
                "--latency" in script -> buildList {
                    add("KP_LAYER_0")
                    add("8333333")
                    if (!onePresent) add("0 " + (now - 10_000_000L) + " 0")
                    add("0 $now 0")
                }
                else -> emptyList()
            }
            return ShellResult(0, lines, emptyList())
        }

        override suspend fun runLong(script: String, timeoutMs: Long, onLine: ((String) -> Unit)?): ShellResult =
            error("Routine FPS used a dedicated shell")
    }
}
