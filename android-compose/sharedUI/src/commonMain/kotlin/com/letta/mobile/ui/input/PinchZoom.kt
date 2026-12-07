package com.letta.mobile.ui.input

import androidx.compose.ui.input.pointer.PointerInputChange

/** A native pinch can be ignored without consuming the pointer when it has no usable scale. */
internal fun PointerInputChange.zoomFactorOrNull(): Float? =
    scaleFactor.takeIf { it.isFinite() && it > 0f }?.takeUnless { it == 1f }
