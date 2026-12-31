package ca.oculair.baken.ui.chat.surface.ambient

import androidx.compose.runtime.staticCompositionLocalOf

/** The shell owns navigation; a standalone timeline may not have a provider settings page. */
internal val LocalOpenProviderLogin = staticCompositionLocalOf<(() -> Unit)?> { null }
