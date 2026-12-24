package ca.oculair.baken.ui.chat.surface.composer

import androidx.compose.runtime.Immutable
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ChatSurfaceHost
import ca.oculair.baken.ui.chat.session.ChatSurfaceIntent
import ca.oculair.baken.ui.chat.session.ChatSurfaceMode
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
    val mode: ChatSurfaceMode,
    val onIntent: (ChatSurfaceIntent) -> Unit,
    val decisions: ComposerDecisions,
    val dynamicBar: Boolean = false,
) {
    val streaming: Boolean get() = uiState.isStreaming

    /** The working-directory row shows only for owners whose backend has one. */
    val showWorkingDirectory: Boolean
        get() = capabilities.workingDirectory && composer.workingDirectory != null

    val showModel: Boolean get() = capabilities.modelSwitch && composer.model != null

    /**
     * The context chip sits at the right of the keyboard-hint footer under the full page's card
     * where the platform shows that footer; otherwise it stays in the card's control row.
     */
    val contextInHintFooter: Boolean get() = platform.showKeyboardHints && mode != ChatSurfaceMode.Docked

    /**
     * "Open canvas" belongs to the full-screen page of a host that has a canvas: docked, the
     * canvas is already on screen; with no canvas there is nowhere to go.
     */
    val offersOpenCanvas: Boolean get() = mode == ChatSurfaceMode.FullScreen && host.openCanvas != null

    /** Sends (or, during a run with nothing to queue, stops). */
    fun runAction() {
        when (decisions.action) {
            ComposerAction.Stop -> decisions.offer?.press() ?: actions.stopRun()
            ComposerAction.Stopping -> Unit
            ComposerAction.Send -> if (decisions.sendEnabled) actions.send()
        }
    }
}
