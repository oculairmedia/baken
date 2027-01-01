package ca.oculair.baken.ui.chat.session

import ca.oculair.baken.data.media.OriginalImage
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.data.chat.recompile.RecompileStatus
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.runtime.RuntimeLiveStatus
import ca.oculair.baken.ui.chat.render.ChatUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one seam between a conversation owner and the shared chat page.
 *
 * [TimelineChatSessionPort] binds the shared timeline and composer to this contract.
 * Hosts supply the conversation and platform bindings; shared page presentations
 * consume the same state and actions.
 *
 * The docked (canvas), full-screen and floating presentations all bind to the SAME port
 * instance, which is what makes the draft, the queued follow-ups and the run shared across
 * modes rather than copied between them.
 */
interface ChatSessionPort {
    /** The full-size picture behind the preview [ref] of a row in [conversation]; null when it cannot be read. */
    suspend fun originalImage(conversation: String, ref: OriginalImage): UiMediaAttachment? = null

    /** The conversation timeline and run state. */
    val uiState: StateFlow<ChatUiState>

    /** The composer draft and its chrome. Separate so keystrokes don't recompose the timeline. */
    val composer: StateFlow<ChatComposerUiState>

    /** User-intent handlers for this conversation, including composer, timeline and run controls. */
    val actions: ChatActions

    /**
     * What this owner supports. A flow, because it can change while the page is open (desktop:
     * the gateway's approval support, the canonical paged route).
     */
    val capabilities: StateFlow<ChatSurfaceCapabilities>
        get() = DefaultCapabilities

    /**
     * The visible conversation's live status (loop phase, retry, server
     * notices, server-side commands). Separate from [uiState] so its ticks never recompose the
     * timeline. An owner that cannot observe it leaves the default, and the status line stays hidden.
     */
    val liveStatus: StateFlow<RuntimeLiveStatus>
        get() = DefaultLiveStatus

    /**
     *  (G92): where the last `/recompile` stands; the page shows it as a
     * snackbar (queued until the answer, then the answer). An owner without `/recompile` leaves it idle.
     */
    val recompileStatus: StateFlow<RecompileStatus>
        get() = DefaultRecompileStatus

    /**
     * The Stop control for the reply on screen. Null for an owner whose stop still goes through
     * [ChatActions.stopRun]; with a value, the page uses only this and never [ChatActions.stopRun].
     */
    val stop: StateFlow<ChatStop>?
        get() = null
}

private val DefaultRecompileStatus: StateFlow<RecompileStatus> =
    MutableStateFlow<RecompileStatus>(RecompileStatus.Idle).asStateFlow()

private val DefaultCapabilities: StateFlow<ChatSurfaceCapabilities> =
    MutableStateFlow(ChatSurfaceCapabilities.Default).asStateFlow()

private val DefaultLiveStatus: StateFlow<RuntimeLiveStatus> =
    MutableStateFlow(RuntimeLiveStatus.Idle).asStateFlow()
