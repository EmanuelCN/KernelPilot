package io.github.kernelpilot.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal val LocalReducedMotion = compositionLocalOf { false }
internal val LocalSystemRemovesAnimations = staticCompositionLocalOf { false }
internal val LocalPredictiveBack = compositionLocalOf { true }

@Composable
internal fun Modifier.motionFrameRate(active: Boolean): Modifier =
    if (active && !LocalSystemRemovesAnimations.current) preferredFrameRate(FrameRateCategory.High) else this

@Suppress("UNCHECKED_CAST") // The specs set no value-dependent visibility threshold.
internal class AppMotionScheme : MotionScheme {
    private val defaultSpatial = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 340f)
    private val fastSpatial = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 520f)
    private val slowSpatial = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 220f)
    private val defaultEffects = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
    private val fastEffects = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 620f)
    private val slowEffects = spring<Any>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 280f)

    override fun <T> defaultSpatialSpec() = defaultSpatial as SpringSpec<T>
    override fun <T> fastSpatialSpec() = fastSpatial as SpringSpec<T>
    override fun <T> slowSpatialSpec() = slowSpatial as SpringSpec<T>
    override fun <T> defaultEffectsSpec() = defaultEffects as SpringSpec<T>
    override fun <T> fastEffectsSpec() = fastEffects as SpringSpec<T>
    override fun <T> slowEffectsSpec() = slowEffects as SpringSpec<T>
}

// Let the old content mostly clear before showing the new content over the app surface.
private val reducedEnter = fadeIn(tween(durationMillis = 120, delayMillis = 60, easing = LinearOutSlowInEasing))
private val reducedExit = fadeOut(tween(durationMillis = 85, easing = FastOutLinearInEasing))

// Keep travel and opacity on one seekable timeline. A held Back gesture can resume at
// any point in it, including where both screens are changing opacity.
internal val navigationEasing = CubicBezierEasing(0.33f, 0f, 0.55f, 1f)
private val cardEnter = fadeIn(tween(durationMillis = 180, delayMillis = 90, easing = LinearOutSlowInEasing))
private val cardExit = fadeOut(tween(durationMillis = 125, easing = navigationEasing))
private val reducedTravel = tween<IntOffset>(260, easing = navigationEasing)
private val movingEnter = fadeIn(tween(225, delayMillis = 35, easing = navigationEasing))
private val movingExit = fadeOut(tween(195, easing = navigationEasing))

// Calm, smooth full-motion timelines: gentle start, long silky settle, proportional seeking,
// and matched enter/exit pacing across all system animation scales.
internal val fullMotionEasing = CubicBezierEasing(0.22f, 0f, 0.08f, 1f)
internal val fullFadeEasing = CubicBezierEasing(0.25f, 0f, 0.2f, 1f)
internal val containerBoundsSpec = tween<Rect>(durationMillis = 340, easing = fullMotionEasing)
// Two-phase container transform: outgoing content clears into the solid card surface before
// incoming content appears, keeping 100% opacity with zero text-on-text ghosting.
internal val containerEnterFade = fadeIn(tween(durationMillis = 180, delayMillis = 95, easing = fullFadeEasing))
internal val containerExitFade = fadeOut(tween(durationMillis = 100, easing = FastOutLinearInEasing))
internal val cardContentExitSpec = tween<Float>(durationMillis = 100, easing = FastOutLinearInEasing)
internal val cardContentEnterSpec = tween<Float>(durationMillis = 165, delayMillis = 95, easing = fullFadeEasing)
internal val dockMorphSpec = tween<Float>(durationMillis = 340, easing = fullMotionEasing)

private val fullSlideSpec = tween<IntOffset>(durationMillis = 310, easing = fullMotionEasing)
private val fullReturnSlideSpec = tween<IntOffset>(durationMillis = 300, easing = fullMotionEasing)
private val fullPhaseExit = fadeOut(tween(durationMillis = 100, easing = FastOutLinearInEasing))
private val fullPhaseEnter = fadeIn(tween(durationMillis = 200, delayMillis = 90, easing = fullFadeEasing))
private val fullReturnEnter = fadeIn(tween(durationMillis = 195, delayMillis = 90, easing = fullFadeEasing))
private val fullExpandSpec = tween<IntSize>(durationMillis = 280, easing = fullMotionEasing)

// Critically damped pixel-threshold spring so the floating menu stays responsive to drag flings
// while settling cleanly on the same ~320-400 ms rhythm as destination transitions.
private val navigationPanel = spring<Float>(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 460f,
    visibilityThreshold = 0.5f,
)

internal fun navigationPanelSpec(animationsDisabled: Boolean): FiniteAnimationSpec<Float> =
    if (animationsDisabled) snap() else navigationPanel

/**
 * Reduced navigation moves one surface a short distance and leaves the other stationary.
 * Full motion uses a different pattern for each interaction:
 * - [forward]/[back]: shared axis X between a screen and the screen it opens, direction aware
 *   (mirrored in RTL), the incoming screen on top when opening and the outgoing one when closing.
 * - [predictiveBack]: the closing screen shrinks gently toward the back gesture, seekable by the gesture.
 * - [dock]: symmetric gentle rise from / tuck toward the floating bar, seekable by predictive Back.
 * - [containerFade]: keeps surrounding Dashboard cards calm while the shared card container morphs opaquely.
 * - [fadeThrough]: content replaced in place with no spatial relation (top-level destinations,
 *   loading to content, state changes).
 */
@Immutable
class Motion(
    private val s: MotionScheme,
    private val rtl: Boolean,
    private val reduced: Boolean,
    private val reducedTravelPx: Int,
) {
    private val sign get() = if (rtl) -1 else 1

    fun forward(): ContentTransform = if (reduced) reducedTransition(
        enter = slideInHorizontally(reducedTravel) { sign * reducedTravelPx },
    ) else ContentTransform(
        slideInHorizontally(fullSlideSpec) { sign * it / 16 } + fullPhaseEnter,
        slideOutHorizontally(fullSlideSpec) { -sign * it / 24 } + fullPhaseExit,
        sizeTransform = null,
    )

    fun back(keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) reducedTransition(
        exit = slideOutHorizontally(reducedTravel) { sign * reducedTravelPx },
        returning = true,
    ) else
        ContentTransform(
            backEnter(keepIncomingStationary, -sign),
            slideOutHorizontally(fullReturnSlideSpec) { sign * it / 16 } + fullPhaseExit,
            targetContentZIndex = -1f,
            sizeTransform = null,
        )

    /** [edge] is the NavigationEvent swipe edge (0 left, 1 right). */
    fun predictiveBack(edge: Int, keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) reducedTransition(
        exit = slideOutHorizontally(reducedTravel) { if (edge == 1) -reducedTravelPx else reducedTravelPx },
        returning = true,
    ) else
        ContentTransform(
            backEnter(keepIncomingStationary, if (edge == 1) 1 else -1),
            scaleOut(tween(300, easing = fullMotionEasing), targetScale = 0.95f) +
                slideOutHorizontally(fullReturnSlideSpec) { (if (edge == 1) -1 else 1) * it / 18 } +
                fadeOut(tween(115, easing = FastOutLinearInEasing)),
            targetContentZIndex = -1f,
            sizeTransform = null,
        )

    private fun backEnter(stationary: Boolean, direction: Int): EnterTransition {
        return if (stationary) fullReturnEnter else slideInHorizontally(fullReturnSlideSpec) { direction * it / 24 } + fullReturnEnter
    }

    fun fadeThrough(): ContentTransform = if (reduced) {
        ContentTransform(reducedEnter, reducedExit, sizeTransform = null)
    } else ContentTransform(
        fullPhaseEnter + scaleIn(tween(260, delayMillis = 50, easing = fullMotionEasing), initialScale = 0.985f),
        fullPhaseExit,
        sizeTransform = SizeTransform(clip = false),
    )

    /**
     * Dock-anchored timing for floating-bar navigation. In full motion the morph modifier in
     * AppShell expands the surface from / tucks it into the bottom bar on this same 340 ms
     * seekable timeline while gently dimming the underlying screen.
     */
    internal fun dock(returning: Boolean = false): ContentTransform = when {
        !reduced && returning -> ContentTransform(
            fadeIn(tween(durationMillis = 340, easing = fullMotionEasing), initialAlpha = 0.88f),
            fadeOut(tween(durationMillis = 340, easing = fullMotionEasing), targetAlpha = 1f),
            targetContentZIndex = -1f,
            sizeTransform = null,
        )
        !reduced -> ContentTransform(
            fadeIn(tween(durationMillis = 340, easing = fullMotionEasing), initialAlpha = 1f),
            fadeOut(tween(durationMillis = 340, easing = fullMotionEasing), targetAlpha = 0.88f),
            sizeTransform = null,
        )
        returning -> reducedTransition(
            exit = slideOutVertically(reducedTravel) { reducedTravelPx },
            returning = true,
        )
        else -> reducedTransition(enter = slideInVertically(reducedTravel) { reducedTravelPx })
    }

    /** Fade over the card's shared surface, or in place when the shared transform is reduced. */
    fun containerFade(returning: Boolean = false): ContentTransform = when {
        reduced -> ContentTransform(cardEnter, cardExit, targetContentZIndex = if (returning) -1f else 0f, sizeTransform = null)
        returning -> ContentTransform(
            fadeIn(tween(260, easing = fullFadeEasing), initialAlpha = 0.86f),
            fadeOut(tween(240, easing = fullFadeEasing)),
            targetContentZIndex = -1f,
            sizeTransform = null,
        )
        else -> ContentTransform(
            fadeIn(tween(220, delayMillis = 30, easing = fullFadeEasing)),
            fadeOut(tween(240, delayMillis = 80, easing = fullFadeEasing), targetAlpha = 0.86f),
            sizeTransform = null,
        )
    }

    private fun reducedTransition(
        enter: EnterTransition = EnterTransition.None,
        exit: ExitTransition = ExitTransition.None,
        returning: Boolean = false,
    ) = ContentTransform(
        enter + movingEnter,
        exit + movingExit,
        targetContentZIndex = if (returning) -1f else 0f,
        sizeTransform = null,
    )

    fun enterExpand(from: Alignment.Vertical): EnterTransition {
        return if (reduced) expandVertically(s.defaultSpatialSpec(), expandFrom = from)
        else expandVertically(fullExpandSpec, expandFrom = from) +
            fadeIn(tween(220, delayMillis = 30, easing = fullFadeEasing))
    }

    fun exitCollapse(towards: Alignment.Vertical): ExitTransition {
        return if (reduced) shrinkVertically(s.defaultSpatialSpec(), shrinkTowards = towards)
        else shrinkVertically(fullExpandSpec, shrinkTowards = towards) +
            fadeOut(tween(180, easing = fullFadeEasing))
    }

    companion object {
        /** Navigation entry metadata for Dashboard and screens opened by its container transforms. */
        const val KIND = "kp.motion"
        const val CONTAINER = "container"
        const val DASHBOARD = "dashboard"
        const val TOOLBAR = "toolbar"
    }
}

val motion: Motion
    @Composable get() {
        val s = MaterialTheme.motionScheme
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val reduced = LocalReducedMotion.current
        val density = LocalDensity.current
        val move = reduced && !LocalSystemRemovesAnimations.current
        val travel = if (move) with(density) { 8.dp.roundToPx() } else 0
        return remember(s, rtl, reduced, travel) { Motion(s, rtl, reduced, travel) }
    }
