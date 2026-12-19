package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.ui.unit.DpRect

/** Whether [other] lies entirely within this rectangle, edges included. */
internal fun DpRect.contains(other: DpRect): Boolean =
    other.left >= left && other.right <= right && other.top >= top && other.bottom <= bottom
