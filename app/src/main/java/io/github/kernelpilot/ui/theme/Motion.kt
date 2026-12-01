package io.github.kernelpilot.ui.theme

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.preferredFrameRate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection

internal val LocalReducedMotion = staticCompositionLocalOf { false }
internal val LocalSystemRemovesAnimations = staticCompositionLocalOf { false }
private val reducedPanelSpec = tween<Float>(durationMillis = 160)

@Composable
internal fun Modifier.motionFrameRate(active: Boolean): Modifier =
    if (active && !LocalReducedMotion.current) preferredFrameRate(FrameRateCategory.High) else this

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

@Suppress("UNCHECKED_CAST") // Neither spec has a value-dependent threshold.
internal class ReducedAppMotionScheme : MotionScheme {
    private val spatial = snap<Any>()
    private val effects = tween<Any>(durationMillis = 100)

    override fun <T> defaultSpatialSpec() = spatial as SnapSpec<T>
    override fun <T> fastSpatialSpec() = defaultSpatialSpec<T>()
    override fun <T> slowSpatialSpec() = defaultSpatialSpec<T>()
    override fun <T> defaultEffectsSpec() = effects as TweenSpec<T>
    override fun <T> fastEffectsSpec() = defaultEffectsSpec<T>()
    override fun <T> slowEffectsSpec() = defaultEffectsSpec<T>()
}

/**
 * The app's transitions in one place. Reduced motion uses short fades for screen changes. Compose
 * also scales every animation by the system animator duration setting, so "Remove animations"
 * makes all of these instant. Each interaction gets the Material pattern that fits it:
 * - [forward]/[back]: shared axis X between a screen and the screen it opens, direction aware
 *   (mirrored in RTL), the incoming screen on top when opening and the outgoing one when closing.
 * - [predictiveBack]: the closing screen shrinks toward the back gesture, seekable by the gesture.
 * - [fadeThrough]: content replaced in place with no spatial relation (top-level destinations,
 *   loading to content, state changes).
 */
@Immutable
class Motion(private val s: MotionScheme, private val rtl: Boolean, private val reduced: Boolean) {
    private val sign get() = if (rtl) -1 else 1

    internal fun navigationPanelSpec(animationsDisabled: Boolean): FiniteAnimationSpec<Float> = when {
        animationsDisabled -> snap()
        reduced -> reducedPanelSpec
        else -> s.defaultSpatialSpec()
    }

    fun forward(): ContentTransform = if (reduced) containerFade() else
        (slideInHorizontally(s.defaultSpatialSpec<IntOffset>()) { sign * it / 8 } + fadeIn(s.defaultEffectsSpec())) togetherWith
            (slideOutHorizontally(s.defaultSpatialSpec<IntOffset>()) { -sign * it / 16 } + fadeOut(s.fastEffectsSpec()))

    fun back(keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) containerFade(returning = true) else
        ContentTransform(
            backEnter(keepIncomingStationary, -sign),
            slideOutHorizontally(s.defaultSpatialSpec<IntOffset>()) { sign * it / 8 } + fadeOut(s.fastEffectsSpec()),
            targetContentZIndex = -1f,
        )

    /** [edge] is the NavigationEvent swipe edge (0 left, 1 right). */
    fun predictiveBack(edge: Int, keepIncomingStationary: Boolean = false): ContentTransform = if (reduced) containerFade(returning = true) else
        ContentTransform(
            backEnter(keepIncomingStationary, if (edge == 1) 1 else -1),
            scaleOut(s.defaultSpatialSpec(), targetScale = 0.96f) + fadeOut(s.defaultEffectsSpec()),
            targetContentZIndex = -1f,
        )

    private fun backEnter(stationary: Boolean, direction: Int): EnterTransition {
        val fade = fadeIn(s.defaultEffectsSpec())
        return if (stationary) fade else slideInHorizontally(s.defaultSpatialSpec<IntOffset>()) { direction * it / 16 } + fade
    }

    fun fadeThrough(): ContentTransform = if (reduced) containerFade() else ContentTransform(
        fadeIn(s.defaultEffectsSpec()) + scaleIn(s.defaultSpatialSpec(), initialScale = 0.98f),
        fadeOut(s.fastEffectsSpec()),
        sizeTransform = SizeTransform(clip = false),
    )

    /** For a screen whose container grows from the element that opened it: only the rest fades. */
    fun containerFade(returning: Boolean = false): ContentTransform {
        val enter = fadeIn(s.defaultEffectsSpec())
        val exit = fadeOut(s.fastEffectsSpec())
        return if (reduced) ContentTransform(enter, exit, targetContentZIndex = if (returning) -1f else 0f, sizeTransform = null)
        else enter togetherWith exit
    }

    fun enterExpand(from: Alignment.Vertical): EnterTransition = if (reduced) fadeIn(s.fastEffectsSpec()) else
        fadeIn(s.defaultEffectsSpec()) + androidx.compose.animation.expandVertically(s.defaultSpatialSpec(), expandFrom = from)

    fun exitCollapse(towards: Alignment.Vertical): ExitTransition = if (reduced) fadeOut(s.fastEffectsSpec()) else
        fadeOut(s.fastEffectsSpec()) + androidx.compose.animation.shrinkVertically(s.defaultSpatialSpec(), shrinkTowards = towards)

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
        return remember(s, rtl, reduced) { Motion(s, rtl, reduced) }
    }
