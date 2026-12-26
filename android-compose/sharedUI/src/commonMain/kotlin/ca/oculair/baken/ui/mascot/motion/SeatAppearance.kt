package ca.oculair.baken.ui.mascot.motion

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp

/** A layer-only scale need not dispatch onGloballyPositioned on Android. Read the same
 * window anchor and switch fraction in placement, graphics, hit testing and gaze instead. */
internal class SeatAppearance(private val animate: Boolean, private val shown: () -> Float) {
    var resting by mutableStateOf(Rect.Zero)

    fun opacity(): Float = shown()

    fun scale(value: Float): Float = if (animate || value == 0f) value else 1f

    val bounds: Rect
        get() {
            val center = resting.center
            return lerp(Rect(center, center), resting, scale(opacity()))
        }
}

internal val LocalSeatAppearance = compositionLocalOf<SeatAppearance?> { null }
