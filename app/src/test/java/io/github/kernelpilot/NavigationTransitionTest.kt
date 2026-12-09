package io.github.kernelpilot

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import io.github.kernelpilot.ui.nav.About
import io.github.kernelpilot.ui.nav.BatteryApps
import io.github.kernelpilot.ui.nav.BatteryMonitor
import io.github.kernelpilot.ui.nav.Dashboard
import io.github.kernelpilot.ui.nav.LiveMonitor
import io.github.kernelpilot.ui.nav.ToolbarRole
import io.github.kernelpilot.ui.nav.ToolbarRoute
import io.github.kernelpilot.ui.nav.returnsThroughToolbar
import io.github.kernelpilot.ui.nav.toolbarReturnOutline
import io.github.kernelpilot.ui.nav.toolbarRole
import io.github.kernelpilot.ui.theme.Motion
import io.github.kernelpilot.ui.theme.ReducedAppMotionScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTransitionTest {
    private val battery = ToolbarRoute(BatteryMonitor)
    private val dock = Rect(42f, 2180f, 1038f, 2316f)

    @Test fun reducedNavigationKeepsBriefFadesAndBackLayerOrdering() {
        val scheme = ReducedAppMotionScheme()
        val motion = Motion(scheme, rtl = false, reduced = true)
        assertEquals(100, scheme.defaultEffectsSpec<Float>().durationMillis)
        for (transform in listOf(motion.forward(), motion.back(), motion.predictiveBack(edge = 0), motion.fadeThrough())) {
            assertNotEquals(EnterTransition.None, transform.targetContentEnter)
            assertNotEquals(ExitTransition.None, transform.initialContentExit)
            assertNull(transform.sizeTransform)
        }
        assertEquals(0f, motion.forward().targetContentZIndex, 0f)
        assertEquals(-1f, motion.back().targetContentZIndex, 0f)
        assertEquals(-1f, motion.predictiveBack(edge = 0).targetContentZIndex, 0f)
    }

    @Test fun reducedNavigationPanelRevealsBeforeReachingTheOpenAnchor() {
        val motion = Motion(ReducedAppMotionScheme(), rtl = false, reduced = true)
        val spec = motion.navigationPanelSpec(animationsDisabled = false).vectorize(Float.VectorConverter)
        val closed = AnimationVector1D(0f)
        val open = AnimationVector1D(1f)
        val duration = spec.getDurationNanos(closed, open, closed)
        assertEquals(160_000_000L, duration)
        val halfway = spec.getValueFromNanos(duration / 2, closed, open, closed).value
        assertTrue(halfway > 0f && halfway < 1f)
        assertTrue(motion.navigationPanelSpec(animationsDisabled = true) is SnapSpec)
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
        // A pop during the forward handoff still targets the dock.
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = battery, backStack = listOf(Dashboard)))
        // Replaced by another toolbar destination: it does not fold into the dock.
        val live = ToolbarRoute(LiveMonitor)
        assertEquals(ToolbarRole.Held, toolbarRole(battery, entering = false, handoff = live, backStack = listOf(Dashboard, live)))
        assertEquals(ToolbarRole.Settled, toolbarRole(About, entering = true, handoff = null, backStack = listOf(Dashboard, About)))
    }

    @Test fun canceledPredictiveBackKeepsItsDockTransformUntilTheEntrySettles() {
        assertTrue(returnsThroughToolbar(ToolbarRole.Closing, EnterExitState.Visible, inMotion = true))
        assertTrue(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.Visible, inMotion = true))
        assertFalse(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.Visible, inMotion = false))
        assertFalse(returnsThroughToolbar(ToolbarRole.Settled, EnterExitState.PreEnter, inMotion = true))
        assertFalse(returnsThroughToolbar(ToolbarRole.Held, EnterExitState.Visible, inMotion = true))
    }

    @Test fun returnSurfaceInterpolatesFromTheViewportToTheDock() {
        val viewport = Size(1080f, 2400f)
        assertEquals(RoundRect(Rect(0f, 0f, 1080f, 2400f), CornerRadius.Zero), toolbarReturnOutline(dock, viewport, 0f))
        val half = toolbarReturnOutline(dock, viewport, 0.5f)
        assertEquals(21f, half.left, 0f)
        assertEquals(1090f, half.top, 0f)
        assertEquals(1059f, half.right, 0f)
        assertEquals(2358f, half.bottom, 0f)
        assertEquals(RoundRect(dock, CornerRadius(68f)), toolbarReturnOutline(dock, viewport, 1f))
    }
}
