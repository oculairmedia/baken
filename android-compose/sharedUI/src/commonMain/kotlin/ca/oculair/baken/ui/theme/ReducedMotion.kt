package ca.oculair.baken.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion

/**
 * The ambient reduced-motion preference; defined beside the leaf tokens, see
 * [ca.oculair.baken.ui.theme.tokens.LocalLettaReducedMotion]. The same local under its theme name,
 * so call sites that read it through ui.theme need no change.
 */
val LocalReducedMotion: ProvidableCompositionLocal<Boolean> = LocalLettaReducedMotion

/** The ambient reduced-motion flag. Same name the Android designsystem used to own. */
@Composable
fun rememberReducedMotionEnabled(): Boolean = LocalReducedMotion.current

/** Hosts with native window focus supply visibility and activation of the owning window, not keyboard focus. */
val LocalDecorationActive: ProvidableCompositionLocal<Boolean> = androidx.compose.runtime.compositionLocalOf { true }

/** Whether decoration may move here: it is [shown], its window is in use and motion is not reduced. */
@Composable
fun decorationMoves(shown: Boolean = true): Boolean = shown && LocalDecorationActive.current && !LocalReducedMotion.current
