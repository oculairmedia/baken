package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.surface.ChatSurfaceAppearance

/**
 * The shared timeline on its own (no composer, no page frame), drawn from
 * [state] exactly as the page draws it. For screenshot comparisons against the legacy Android
 * timeline and for previews; hosts render the whole page through ChatSurface instead.
 */
@Composable
fun ChatTimelineSnapshot(
    state: ChatUiState,
    actions: ChatActions,
    modifier: Modifier = Modifier,
    appearance: ChatSurfaceAppearance = ChatSurfaceAppearance(),
) {
    // Drawn in the host's idiom (LocalLettaHost), as the page is, so a Touch host draws what a phone does.
    ChatTimeline(
        state = state,
        pagedTimeline = null,
        actions = actions,
        capabilities = ChatSurfaceCapabilities.Default,
        host = ChatSurfaceHost(),
        appearance = appearance,
        modifier = modifier,
    )
}
