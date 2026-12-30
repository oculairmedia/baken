package ca.oculair.baken.desktop.chat

import androidx.compose.runtime.Composable
import ca.oculair.baken.ui.theme.LocalDecorationActive
import ca.oculair.baken.ui.theme.LocalReducedMotion

/** The glow moves only while it is seen, its window is in use and motion is not reduced. */
@Composable
internal fun glowMotionAllowed(visible: Boolean): Boolean =
    visible && LocalDecorationActive.current && !LocalReducedMotion.current
