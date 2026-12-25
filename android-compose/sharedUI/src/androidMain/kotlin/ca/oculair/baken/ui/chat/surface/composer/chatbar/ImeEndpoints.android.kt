package ca.oculair.baken.ui.chat.surface.composer.chatbar

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal actual fun platformImeEndpoints(): ImeEndpoints? =
    ImeEndpoints(WindowInsets.imeAnimationSource, WindowInsets.imeAnimationTarget)
