package io.github.kernelpilot

import androidx.compose.animation.EnterExitState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import io.github.kernelpilot.ui.nav.About
import io.github.kernelpilot.ui.nav.BatteryApps
import io.github.kernelpilot.ui.nav.BatteryMonitor
import io.github.kernelpilot.ui.nav.Dashboard
import io.github.kernelpilot.ui.nav.LiveMonitor
import io.github.kernelpilot.ui.nav.ToolbarHandoff
import io.github.kernelpilot.ui.nav.ToolbarRole
import io.github.kernelpilot.ui.nav.ToolbarRoute
import io.github.kernelpilot.ui.nav.opensFromToolbar
import io.github.kernelpilot.ui.nav.returnsThroughToolbar
import io.github.kernelpilot.ui.nav.toolbarRevealOutline
import io.github.kernelpilot.ui.nav.toolbarRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTransitionTest {
    private val battery = ToolbarRoute(BatteryMonitor)
    private val dock = Rect(42f, 2180f, 1038f, 2316f)
    private val center = Rect(190f, 2185f, 890f, 2311f)
    private fun handoff(key: ToolbarRoute) =
        ToolbarHandoff(key, dock, source = Dashboard, center = center)

    @Test fun toolbarTransformBelongsOnlyToTheNavigationThatOpenedTheEntry() {
        assertTrue(opensFromToolbar(battery, handoff(battery)))
        // Returning to it later (after a child, or with any other navigation in between) is not that navigation.
        assertFalse(opensFromToolbar(battery, null))
        assertFalse(opensFromToolbar(battery, handoff(ToolbarRoute(LiveMonitor))))
        // Children and card-opened screens never carry a toolbar origin.
        assertFalse(opensFromToolbar(null, handoff(battery)))
    }

    @Test fun childScreensKeepTheirOwnTransitionsWhateverOpenedTheParent() {
        val stack = listOf(Dashboard, battery, BatteryApps)
        // The parent is covered by its child, not folded into the toolbar.
        assertEquals(ToolbarRole.Held, toolbarRole(battery, entering = false, handoff = null, backStack = stack))
        // Popping the child brings the parent back at full size, whichever way it was opened.
        assertEquals(ToolbarRole.Settled, toolbarRole(battery, entering = true, handoff = null, backStack = listOf(Dashboard, battery)))
    }

    @Test fun onlyThePoppedToolbarEntryFoldsBackIntoTheToolbar() {
        assertEquals(ToolbarRole.Opening, toolbarRole(battery, entering = true, handoff = battery, backStack = listOf(Dashboard, battery)))
        // Popped, or previewed by a back gesture while still on top of the stack.
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = null, backStack = listOf(Dashboard)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = null, backStack = listOf(Dashboard, battery)))
        // A gesture right after its own toolbar opening, before any other navigation.
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = battery, backStack = listOf(Dashboard, battery)))
        // Its pop is decided by the stack even while its transition still reports the old target.
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = true, handoff = null, backStack = listOf(Dashboard)))
        // A pop during the forward handoff retains the matched source while reversing.
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = battery, backStack = listOf(Dashboard)))
        // Replaced by another toolbar destination: it stays put while the new one grows over it.
        val live = ToolbarRoute(LiveMonitor)
        assertEquals(ToolbarRole.Held, toolbarRole(battery, entering = false, handoff = live, backStack = listOf(Dashboard, live)))
        assertEquals(ToolbarRole.Settled, toolbarRole(About, entering = true, handoff = null, backStack = listOf(Dashboard, About)))
    }

    @Test fun canceledPredictiveBackKeepsItsApertureUntilTheEntrySettles() {
        assertTrue(returnsThroughToolbar(ToolbarRole.Closing, EnterExitState.Visible, inMotion = true))
        assertTrue(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.Visible, inMotion = true))
        assertFalse(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.Visible, inMotion = false))
        assertFalse(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.PreEnter, inMotion = true))
        assertFalse(returnsThroughToolbar(ToolbarRole.Held, EnterExitState.Visible, inMotion = true))
    }

    @Test fun toolbarApertureStartsAtTheAnchorAndExpandsAtTheSameRateOnAllEdges() {
        val viewport = Size(1080f, 2400f)
        val start = toolbarRevealOutline(dock, viewport, 0f)
        assertEquals(RoundRect(dock, CornerRadius(68f)), start)

        val half = toolbarRevealOutline(dock, viewport, 0.5f)
        val end = toolbarRevealOutline(dock, viewport, 1f)
        val spread = dock.top - half.top
        assertEquals(spread, dock.left - half.left, 1e-3f)
        assertEquals(spread, half.right - dock.right, 1e-3f)
        assertEquals(spread, half.bottom - dock.bottom, 1e-3f)
        assertEquals(spread, half.top - end.top, 1e-3f)
        assertEquals(start.topLeftCornerRadius.x + spread, half.topLeftCornerRadius.x, 1e-3f)
        val dx = dock.left + 68f
        val dy = dock.top + 68f
        assertTrue(end.topLeftCornerRadius.x + 1e-3f >= kotlin.math.hypot(dx, dy))
    }

    @Test fun onlyExpandedToolbarSelectionsHaveSharedBounds() {
        assertTrue(handoff(battery).isShared)
        assertFalse(ToolbarHandoff(battery, dock, source = Dashboard).isShared)
    }
}
