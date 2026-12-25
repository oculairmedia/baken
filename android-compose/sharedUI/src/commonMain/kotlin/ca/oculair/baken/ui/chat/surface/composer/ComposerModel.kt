package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Immutable
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.surface.composer.chatbar.BarSurface
import ca.oculair.baken.ui.chat.surface.ChatSurfacePlatform

/**
 * Everything one composer frame reads, bundled so the parts take one
 * parameter instead of nine. Rebuilt per composition of [ChatComposerPanel].
 */
@Immutable
internal data class ComposerModel(
    val composer: ChatComposerUiState,
    val uiState: ChatUiState,
    val actions: ChatActions,
    val capabilities: ChatSurfaceCapabilities,
    val host: ChatSurfaceHost,
    val platform: ChatSurfacePlatform,
    val surface: BarSurface,
    val onIntent: (ChatSurfaceIntent) -> Unit,
    val decisions: ComposerDecisions,
) {
    val streaming: Boolean get() = uiState.isStreaming

    /** The working-directory row shows only for owners whose backend has one. */
    val offersOpenCanvas: Boolean get() = surface.canvas

    fun runAction() {
        when (decisions.action) {
            ComposerAction.Stop -> decisions.offer?.press() ?: actions.stopRun()
            ComposerAction.Stopping -> Unit
            ComposerAction.Send -> if (decisions.sendEnabled) actions.send()
        }
    }
}
