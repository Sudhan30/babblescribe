package dev.sudharsana.babbleflow.ui.theme

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring

/**
 * The Material 3 Expressive spring tokens. material3 1.4.0 keeps `MotionScheme.expressive()` and its opt-in annotation internal,
 * so this object holds the same published numbers until the library exposes them: spatial springs move things (shape, position,
 * size) and may overshoot a little; effects springs fade and tint and never overshoot. Replace the body with
 * `MaterialTheme.motionScheme` when a material3 release makes it public.
 *
 * Pass `reduced = true` (Remove animations is on) to get [snap] instead: no spring runs at all.
 */
internal object BabbleMotion {
    fun <T> spatial(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 0.8f, stiffness = 380f)
    fun <T> fastSpatial(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 0.6f, stiffness = 800f)
    fun <T> slowSpatial(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 0.8f, stiffness = 200f)
    fun <T> effects(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 1600f)
    fun <T> fastEffects(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 3800f)
    fun <T> slowEffects(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 1f, stiffness = 800f)

    /** Notes rows added, removed or moved (`animateItem`). Standard motion, no overshoot. Null under reduce motion: `animateItem` then runs no animation at all. */
    fun <T> listItem(reduced: Boolean = false): FiniteAnimationSpec<T>? = if (reduced) null else spring(dampingRatio = 1f, stiffness = 380f)

    /** The record button's shape and size change between idle, recording, locked and working. A little overshoot, like the other spatial springs. */
    fun <T> button(reduced: Boolean = false): FiniteAnimationSpec<T> = if (reduced) snap() else spring(dampingRatio = 0.7f, stiffness = 600f)
}
