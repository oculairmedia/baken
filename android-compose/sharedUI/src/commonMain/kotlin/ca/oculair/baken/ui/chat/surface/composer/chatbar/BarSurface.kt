package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.Immutable

internal enum class BarPlacement { Flush, Floating, Card, Minimised }

@Immutable
internal data class BarSurface(
    val placement: BarPlacement,
    val showCanvas: Boolean = false,
    val permissionMode: Boolean = true,
    val maxLines: Int = 4,
) {
    val resizeHandles get() = placement == BarPlacement.Minimised
    val backToChat get() = placement == BarPlacement.Card || resizeHandles
}
