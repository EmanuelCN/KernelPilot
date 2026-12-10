package io.github.kernelpilot

import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.material3.MotionScheme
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
import io.github.kernelpilot.ui.nav.toolbarRole
import io.github.kernelpilot.ui.nav.toolbarSurfaceOutline
import io.github.kernelpilot.ui.theme.AppMotionScheme
import io.github.kernelpilot.ui.theme.Motion
import io.github.kernelpilot.ui.theme.appAnimationScale
import io.github.kernelpilot.ui.theme.containerBoundsSpec
import io.github.kernelpilot.ui.theme.dockMorphSpec
import io.github.kernelpilot.ui.theme.navigationPanelSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTransitionTest {
    private val battery = ToolbarRoute(BatteryMonitor)
    private val dock = Rect(42f, 2180f, 1038f, 2316f)

    @Test fun reducedNavigationKeepsCardMotionInPlaceAndUsesTheDockOnReturn() {
        val motion = Motion(MotionScheme.standard(), rtl = false, reduced = true, reducedTravelPx = 20)
        val card = motion.containerFade()
        val cardReturn = motion.containerFade(returning = true)
        assertNotEquals(motion.fadeThrough().targetContentEnter, card.targetContentEnter)
        assertNotEquals(motion.fadeThrough().initialContentExit, card.initialContentExit)
        assertEquals(card.targetContentEnter, cardReturn.targetContentEnter)
        assertEquals(card.initialContentExit, cardReturn.initialContentExit)
        assertNotEquals(card.targetContentEnter, motion.dock().targetContentEnter)
        assertNotEquals(cardReturn.initialContentExit, motion.dock(returning = true).initialContentExit)
        for (transform in listOf(motion.forward(), motion.fadeThrough(), motion.dock())) {
            assertNotEquals(EnterTransition.None, transform.targetContentEnter)
            assertNotEquals(ExitTransition.None, transform.initialContentExit)
            assertEquals(0f, transform.targetContentZIndex, 0f)
            assertNull(transform.sizeTransform)
        }
        for (transform in listOf(motion.back(), motion.predictiveBack(edge = 0), cardReturn, motion.dock(returning = true))) {
            assertNotEquals(EnterTransition.None, transform.targetContentEnter)
            assertNotEquals(ExitTransition.None, transform.initialContentExit)
            assertEquals(-1f, transform.targetContentZIndex, 0f)
            assertNull(transform.sizeTransform)
        }
    }

    @Test fun fullMotionKeepsLayerOrderingAndMatchedDockAndCardTimings() {
        val scheme = AppMotionScheme()
        val motion = Motion(scheme, rtl = false, reduced = false, reducedTravelPx = 0)
        val card = motion.containerFade()
        val cardReturn = motion.containerFade(returning = true)
        val dockOpen = motion.dock()
        val dockReturn = motion.dock(returning = true)

        assertNotEquals(card.targetContentEnter, dockOpen.targetContentEnter)
        assertNotEquals(cardReturn.initialContentExit, dockReturn.initialContentExit)
        assertNotEquals(motion.fadeThrough().targetContentEnter, dockOpen.targetContentEnter)

        for (transform in listOf(motion.forward(), card, dockOpen)) {
            assertNotEquals(EnterTransition.None, transform.targetContentEnter)
            assertNotEquals(ExitTransition.None, transform.initialContentExit)
            assertEquals(0f, transform.targetContentZIndex, 0f)
            assertNull(transform.sizeTransform)
        }
        for (transform in listOf(motion.back(), motion.predictiveBack(edge = 0), cardReturn, dockReturn)) {
            assertNotEquals(EnterTransition.None, transform.targetContentEnter)
            assertNotEquals(ExitTransition.None, transform.initialContentExit)
            assertEquals(-1f, transform.targetContentZIndex, 0f)
            assertNull(transform.sizeTransform)
        }
        assertEquals(340, containerBoundsSpec.durationMillis)
        assertEquals(340, dockMorphSpec.durationMillis)
    }

    @Test fun fullMotionSchemeUsesCriticallyDampedSpringsWithoutBounce() {
        val scheme = AppMotionScheme()
        for (spec in listOf(
            scheme.defaultSpatialSpec<Float>(),
            scheme.fastSpatialSpec<Float>(),
            scheme.slowSpatialSpec<Float>(),
            scheme.defaultEffectsSpec<Float>(),
            scheme.fastEffectsSpec<Float>(),
            scheme.slowEffectsSpec<Float>(),
        )) {
            assertEquals(Spring.DampingRatioNoBouncy, spec.dampingRatio, 0f)
        }
    }

    @Test fun navigationPanelSpringSettlesPromptlyAndSnapsWhenDisabled() {
        val spring = navigationPanelSpec(animationsDisabled = false)
        val spec = spring.vectorize(Float.VectorConverter)
        val closed = AnimationVector1D(0f)
        val open = AnimationVector1D(-1000f)
        val firstFrame = spec.getValueFromNanos(16_666_667L, closed, open, closed).value
        assertTrue(firstFrame > open.value && firstFrame < closed.value)
        val durationMs = spec.getDurationNanos(closed, open, closed) / 1_000_000L
        assertTrue("Expected panel spring to settle cleanly in 250..500 ms, was $durationMs ms", durationMs in 250L..500L)
        assertTrue(navigationPanelSpec(animationsDisabled = true) is SnapSpec)
    }

    @Test fun fractionalAnimatorScalesKeepDistinctDurationsWithTimeForIntermediateFrames() {
        val scales = (1..10).map { appAnimationScale(it / 10f) }
        assertTrue(scales.first() > 0.1f)
        assertTrue(scales.zipWithNext().all { (shorter, longer) -> shorter < longer })
        assertEquals(1f, scales.last(), 0f)
        assertEquals(0f, appAnimationScale(0f), 0f)
        assertEquals(0.5f, appAnimationScale(0.5f), 0f)
        assertEquals(0.75f, appAnimationScale(0.75f), 0f)
        assertEquals(2f, appAnimationScale(2f), 0f)
        // Even at 0.1x, a 340 ms transition keeps ~102 ms (> 12 frames at 120 Hz, ~6 frames at 60 Hz).
        assertTrue(340f * appAnimationScale(0.1f) >= 95f)
    }

    @Test fun childScreensKeepTheirOwnTransitionsWhateverOpenedTheParent() {
        val stack = listOf(Dashboard, battery, BatteryApps)
        assertEquals(ToolbarRole.Held, toolbarRole(battery, entering = false, handoff = null, backStack = stack))
        assertEquals(ToolbarRole.Settled, toolbarRole(battery, entering = true, handoff = null, backStack = listOf(Dashboard, battery)))
    }

    @Test fun onlyTheActiveToolbarEntryMorphsFromOrIntoTheDock() {
        assertEquals(ToolbarRole.Opening, toolbarRole(battery, entering = true, handoff = battery, backStack = listOf(Dashboard, battery)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = null, backStack = listOf(Dashboard)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = null, backStack = listOf(Dashboard, battery)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = battery, backStack = listOf(Dashboard, battery)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = true, handoff = null, backStack = listOf(Dashboard)))
        assertEquals(ToolbarRole.Closing, toolbarRole(battery, entering = false, handoff = battery, backStack = listOf(Dashboard)))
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

    @Test fun dockSurfaceInterpolatesBetweenViewportAndPillWithoutPeekingBelowDock() {
        val viewport = Size(1080f, 2400f)
        assertEquals(RoundRect(Rect(0f, 0f, 1080f, 2400f), CornerRadius.Zero), toolbarSurfaceOutline(dock, viewport, 0f))
        val half = toolbarSurfaceOutline(dock, viewport, 0.5f)
        assertEquals(21f, half.left, 0f)
        assertEquals(1090f, half.top, 0f)
        assertEquals(1059f, half.right, 0f)
        assertEquals(dock.bottom, half.bottom, 0f)
        assertTrue(half.topLeftCornerRadius.x > 0f && half.topLeftCornerRadius.x < 68f)
        assertEquals(RoundRect(dock, CornerRadius(68f)), toolbarSurfaceOutline(dock, viewport, 1f))
    }
}
