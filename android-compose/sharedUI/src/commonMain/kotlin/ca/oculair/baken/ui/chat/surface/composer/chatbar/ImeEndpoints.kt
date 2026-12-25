package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

internal class ImeEndpoints(val source: WindowInsets, val target: WindowInsets)

internal val LocalImeEndpoints = staticCompositionLocalOf<ImeEndpoints?> { null }

@Composable
internal expect fun platformImeEndpoints(): ImeEndpoints?
