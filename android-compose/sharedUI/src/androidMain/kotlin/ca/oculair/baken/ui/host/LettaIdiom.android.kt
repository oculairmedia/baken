package ca.oculair.baken.ui.host

import androidx.compose.runtime.Composable

/** A phone or tablet is driven by touch. */
@Composable
internal actual fun rememberPrimaryPointer(): LettaInput = LettaInput.Touch
