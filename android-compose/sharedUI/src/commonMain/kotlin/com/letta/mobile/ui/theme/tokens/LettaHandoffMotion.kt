package com.letta.mobile.ui.theme.tokens

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearOutSlowInEasing

/**
 * How something moves from one place to another without travelling across the screen: it leaves
 * the old place with a short fade and a slight shrink, then arrives at the new one with a quick
 * fade-in and a tiny scale-up. No overshoot, no bounce. The fade of the exit is over before the
 * shrink has gone far, so the eye reads a disappearance rather than a movement. A leaf token, so
 * any shared component can use it without importing ui.theme.
 */
internal object LettaHandoffMotion {
    /** The exit at the old place: short, and never a hard cut. */
    const val EXIT_MILLIS: Int = 90

    /** The entrance at the new place: quick, at its final position. */
    const val ENTER_MILLIS: Int = 120

    /** Share of the exit over which the fade completes; the shrink runs the whole exit. */
    const val EXIT_FADE_SHARE: Float = 0.6f

    /** The size the exit recedes to, as a fraction of the full size. */
    const val EXIT_SCALE: Float = 0.92f

    /** The size the entrance starts from, as a fraction of the full size. */
    const val ENTER_SCALE: Float = 0.96f

    /** Quick off the mark, soft at the end: both the exit and the entrance. */
    val easing: Easing = LinearOutSlowInEasing
}
