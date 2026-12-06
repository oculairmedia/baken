package com.letta.mobile.ui.canvas

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerInputChange

/**
 * Screen regions that own Ctrl/Cmd + wheel or pinch. The chat font scale host defers to
 * the surface inside a registered region so that a board can zoom itself independently.
 *
 * Regions are reported as providers of their current bounds in the host's coordinate space, so
 * a board that moves or resizes stays accurate without re-registering.
 */
class WheelZoomRegions {
    private val regions = mutableListOf<() -> Rect?>()

    /** Registers [bounds]; call the returned function to remove it again. */
    fun register(bounds: () -> Rect?): () -> Unit {
        regions += bounds
        return { regions -= bounds }
    }

    fun contains(position: Offset): Boolean = regions.any { it()?.contains(position) == true }
}

/** The host's registry, or null where no host turns Ctrl + wheel into UI zoom. */
val LocalWheelZoomRegions = compositionLocalOf<WheelZoomRegions?> { null }

/** A native pinch can be ignored without consuming the pointer when it has no usable scale. */
internal fun PointerInputChange.zoomFactorOrNull(): Float? =
    scaleFactor.takeIf { it.isFinite() && it > 0f && it != 1f }
