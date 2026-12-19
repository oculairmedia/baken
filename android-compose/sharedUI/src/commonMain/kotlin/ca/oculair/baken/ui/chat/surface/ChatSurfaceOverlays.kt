package ca.oculair.baken.ui.chat.surface

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import ca.oculair.baken.data.chat.recompile.RecompileStatus
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.surface.timeline.A2uiSnackbarEffect
import ca.oculair.baken.ui.chat.surface.timeline.ErrorSnackbarEffect
import ca.oculair.baken.ui.host.Overlay
import ca.oculair.baken.ui.host.OverlayHost
import ca.oculair.baken.ui.host.OverlayPresentation

/**
 *  (hard cut S13): the page's transient messages, queued on the
 * window's [OverlayHost] in every mode. Chat errors and A2UI action results reach the user whether
 * the timeline is on screen or the chat is docked under the canvas; each is queued once and then
 * acknowledged to the owner. The page's [ca.oculair.baken.ui.host.OverlaySnackbarSlot] draws the
 * snackbar above its composer.
 */
@Composable
internal fun ChatSurfaceOverlays(uiState: State<ChatUiState>, port: ChatSessionPort, overlays: OverlayHost) {
    val actions = port.actions
    // Read here, not by the page: only these two effects follow the chat state.
    val snackbar by remember(uiState) { derivedStateOf { uiState.value.a2uiActionSnackbar } }
    val error by remember(uiState) { derivedStateOf { uiState.value.error } }
    A2uiSnackbarEffect(snackbar, overlays, actions)
    ErrorSnackbarEffect(error, overlays, actions)
    val recompile by port.recompileStatus.collectForChatSurface()
    RecompileSnackbarEffect(recompile, overlays, actions)
}

/**
 *  (G92): `/recompile`'s states. "Recompiling" stays up while the command is
 * queued; the answer replaces it (an error stays longer), and once queued it is acknowledged.
 */
@Composable
internal fun RecompileSnackbarEffect(status: RecompileStatus, overlays: OverlayHost, actions: ChatActions) {
    val currentActions by rememberUpdatedState(actions)
    LaunchedEffect(status, overlays) {
        val message = status.message() ?: return@LaunchedEffect
        val queued = status == RecompileStatus.Queued
        val presentation = when {
            queued -> OverlayPresentation(durationMillis = null)
            status.isError -> OverlayPresentation.Long
            else -> OverlayPresentation.Short.copy(dismissible = true)
        }
        overlays.show(Overlay.Snackbar(message, key = RECOMPILE_KEY, presentation = presentation))
        if (!queued) currentActions.dismissRecompileStatus()
    }
}

private const val RECOMPILE_KEY = "chat-recompile"
