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
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.FrameRateCategory
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal val LocalReducedMotion = staticCompositionLocalOf { false }
internal val LocalSystemRemovesAnimations = staticCompositionLocalOf { false }

@Composable
internal fun Modifier.motionFrameRate(active: Boolean): Modifier =
    if (active && !LocalSystemRemovesAnimations.current) preferredFrameRate(FrameRateCategory.High) else this

@Suppress("UNCHECKED_CAST") // The specs set no value-dependent visibility threshold.
internal class AppMotionScheme : MotionScheme {
    private val defaultSpatial = spring<Any>(stiffness = 360f)
    private val fastSpatial = spring<Any>(dampingRatio = 0.9f, stiffness = 640f)
    private val slowSpatial = spring<Any>(stiffness = 220f)
    private val defaultEffects = spring<Any>(stiffness = 620f)
    private val fastEffects = spring<Any>(stiffness = 1050f)
    private val slowEffects = spring<Any>(stiffness = Spring.StiffnessMediumLow)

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
private val navigationPanel = AppMotionScheme().defaultSpatialSpec<Float>()

internal fun navigationPanelSpec(animationsDisabled: Boolean): FiniteAnimationSpec<Float> =
    if (animationsDisabled) snap() else navigationPanel

/**
 * Reduced navigation moves one surface a short distance and leaves the other stationary.
 * Full motion uses a different pattern for each interaction:
 * - [forward]/[back]: shared axis X between a screen and the screen it opens, direction aware
 *   (mirrored in RTL), the incoming screen on top when opening and the outgoing one when closing.
 * - [predictiveBack]: the closing screen shrinks toward the back gesture, seekable by the gesture.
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
    ) else
        (slideInHorizontally(s.defaultSpatialSpec<IntOffset>()) { sign * it / 8 } + fadeIn(s.defaultEffectsSpec())) togetherWith
            (slideOutHorizontally(s.defaultSpatialSpec<IntOffset>()) { -sign * it / 16 } + fadeOut(s.fastEffectsSpec()))

    fun back(keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) reducedTransition(
        exit = slideOutHorizontally(reducedTravel) { sign * reducedTravelPx },
        returning = true,
    ) else
        ContentTransform(
            backEnter(keepIncomingStationary, -sign),
            slideOutHorizontally(s.defaultSpatialSpec<IntOffset>()) { sign * it / 8 } + fadeOut(s.fastEffectsSpec()),
            targetContentZIndex = -1f,
        )

    /** [edge] is the NavigationEvent swipe edge (0 left, 1 right). */
    fun predictiveBack(edge: Int, keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) reducedTransition(
        exit = slideOutHorizontally(reducedTravel) { if (edge == 1) -reducedTravelPx else reducedTravelPx },
        returning = true,
    ) else
        ContentTransform(
            backEnter(keepIncomingStationary, if (edge == 1) 1 else -1),
            scaleOut(s.defaultSpatialSpec(), targetScale = 0.96f) + fadeOut(s.defaultEffectsSpec()),
            targetContentZIndex = -1f,
        )

    private fun backEnter(stationary: Boolean, direction: Int): EnterTransition {
        val fade = fadeIn(s.defaultEffectsSpec())
        return if (stationary) fade else slideInHorizontally(s.defaultSpatialSpec<IntOffset>()) { direction * it / 16 } + fade
    }

    fun fadeThrough(): ContentTransform = if (reduced) {
        ContentTransform(reducedEnter, reducedExit, sizeTransform = null)
    } else ContentTransform(
        fadeIn(s.defaultEffectsSpec()) + scaleIn(s.defaultSpatialSpec(), initialScale = 0.98f),
        fadeOut(s.fastEffectsSpec()),
        sizeTransform = SizeTransform(clip = false),
    )

    /** A shallow rise from the dock and a downward return, including during predictive Back. */
    internal fun dock(returning: Boolean = false): ContentTransform = when {
        !reduced -> containerFade()
        returning -> reducedTransition(
            exit = slideOutVertically(reducedTravel) { reducedTravelPx },
            returning = true,
        )
        else -> reducedTransition(enter = slideInVertically(reducedTravel) { reducedTravelPx })
    }

    /** Fade over the card's shared surface, or in place when the shared transform is reduced. */
    fun containerFade(returning: Boolean = false): ContentTransform = if (reduced) {
        ContentTransform(cardEnter, cardExit, targetContentZIndex = if (returning) -1f else 0f, sizeTransform = null)
    } else fadeIn(s.defaultEffectsSpec()) togetherWith fadeOut(s.fastEffectsSpec())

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
        val expand = expandVertically(s.defaultSpatialSpec(), expandFrom = from)
        return if (reduced) expand else expand + fadeIn(s.defaultEffectsSpec())
    }

    fun exitCollapse(towards: Alignment.Vertical): ExitTransition {
        val collapse = shrinkVertically(s.defaultSpatialSpec(), shrinkTowards = towards)
        return if (reduced) collapse else collapse + fadeOut(s.fastEffectsSpec())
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
