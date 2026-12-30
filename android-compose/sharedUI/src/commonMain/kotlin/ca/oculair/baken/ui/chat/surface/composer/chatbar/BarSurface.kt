package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.runtime.Immutable

internal enum class BarPlacement { Flush, Floating, Card, Minimised }

internal enum class BarLeading { None, Back, Canvas }

@Immutable
internal data class BarSurface(
    val placement: BarPlacement,
    val leading: BarLeading = BarLeading.None,
    val permissionMode: Boolean = true,
    val workingDirectory: Boolean = true,
    val sendOnly: Boolean = false,
    val canvas: Boolean = false,
    val placeholder: String? = null,
    val maxLines: Int = 4,
    val fieldHeight: androidx.compose.ui.unit.Dp? = null,
) {
    val companionAbove get() = !backToChat && !sendOnly
    val resizeHandles get() = placement == BarPlacement.Minimised
    val backToChat get() = leading == BarLeading.Back
}

internal val LocalBarTravel = androidx.compose.runtime.compositionLocalOf<(() -> Float)?> { null }

/** How much of a panel is drawn behind a docked bar, 0 to 1; what is missing the bar fills itself. */
internal val LocalPanelBehindBar = androidx.compose.runtime.compositionLocalOf<() -> Float> { { 1f } }
