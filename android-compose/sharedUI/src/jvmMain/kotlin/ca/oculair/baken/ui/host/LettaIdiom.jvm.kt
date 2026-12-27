package ca.oculair.baken.ui.host

import androidx.compose.runtime.Composable

/** A desktop window is driven by a mouse or trackpad; a narrow window still draws Touch through [lettaIdiom]. */
@Composable
internal actual fun rememberPrimaryPointer(): LettaInput = LettaInput.Pointer
