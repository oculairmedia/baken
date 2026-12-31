package ca.oculair.baken.web.chat

import ca.oculair.baken.data.chat.approval.ChatApprovalAnswerer
import ca.oculair.baken.data.chat.conversations.TimelineConversationChat
import ca.oculair.baken.data.chat.conversations.withConversations
import ca.oculair.baken.data.chat.recompile.RecompileStatus
import ca.oculair.baken.data.context.ContextWindowUsageState
import ca.oculair.baken.data.repository.iroh.IrohAdminRpcChatGateway
import ca.oculair.baken.data.timeline.TimelineSyncLoop
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.data.chat.routing.SlashCommandSessionPort
import ca.oculair.baken.data.chat.routing.SlashCommandBinding
import ca.oculair.baken.ui.chat.session.ChatActions
import ca.oculair.baken.ui.chat.session.ChatApprovalStateSource
import ca.oculair.baken.ui.chat.session.ChatComposerHostInputs
import ca.oculair.baken.ui.chat.session.ChatComposerUiState
import ca.oculair.baken.ui.chat.session.ChatSessionPort
import ca.oculair.baken.ui.chat.session.ChatSurfaceCapabilities
import ca.oculair.baken.ui.chat.session.ConversationModels
import ca.oculair.baken.ui.chat.session.TimelineChatRunControls
import ca.oculair.baken.ui.chat.session.TimelineChatSessionOptions
import ca.oculair.baken.ui.chat.session.TimelineChatSessionPort
import ca.oculair.baken.ui.chat.session.TimelineChatTarget
import ca.oculair.baken.ui.chat.session.TimelineChipSources
import ca.oculair.baken.ui.chat.session.backgroundProcessHost
import ca.oculair.baken.ui.chat.session.withChips
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** What the live App Server session hands the web's chat page for one conversation. */
class WebChatBinding(
    val target: TimelineChatTarget,
    /** The conversation's timeline source: the App Server socket (WebSocket or Iroh). */
    val transport: TimelineTransport,
    val controls: TimelineChatRunControls,
    /** letta-mobile-ckmub.17.2: the composer's model and permission-mode chips; null shows neither. */
    val chips: TimelineChipSources? = null,
    /**
     * letta-mobile-ckmub.17.25: an Iroh host's parked approvals and queued answers (its shared chat
     * gateway); null keeps the port's own in-flight tracking only.
     */
    val hostApprovals: IrohAdminRpcChatGateway? = null,
    /** The shared conversation owner (fork, edit, rerun, `/recompile`) and the shell's `/` palette; null: neither. */
    val conversations: TimelineConversationChat? = null,
    val beginHistory: () -> (() -> Unit) = { {} },
    val slashCommands: SlashCommandBinding,
) {
    /** Acquire before chip construction, but only for a port that has a page lifetime. */
    internal fun <T> open(scope: CoroutineScope, construct: (() -> Unit) -> T): T {
        val owner = scope.coroutineContext.job
        val release = beginHistory()
        val cleanup = owner.invokeOnCompletion { release() }
        val settle = { cleanup.dispose(); release() }
        return runCatching { construct(settle) }.onFailure { settle() }.getOrThrow()
    }
}

/**
 * The browser's chat host: binds its timeline, chips and shared command submission to one
 * conversation and page scope. Closing the host stops its in-memory timeline loop.
 */
class WebChatSessionPort private constructor(
    binding: WebChatBinding,
    scope: CoroutineScope,
    private val settled: () -> Unit,
) : ChatSessionPort {
    private val loop = TimelineSyncLoop(
        messageApi = binding.transport,
        conversationId = binding.target.conversationId,
        scope = scope,
        logTag = LOG_TAG,
        agentId = binding.target.agentId,
    )
    private val hostInputs = MutableStateFlow(ChatComposerHostInputs())
    private val options = TimelineChatSessionOptions(
        controls = binding.controls,
        approvals = hostApprovalState(binding, scope),
        composerHost = hostInputs,
        backgroundProcesses = binding.hostApprovals?.let { backgroundProcessHost(scope, it, binding.target) },
    ).withChips(scope, binding.target, binding.chips).withConversations(binding.conversations)
    private val port = SlashCommandSessionPort(TimelineChatSessionPort(
        session = OpeningHistory(loop, settled),
        target = binding.target,
        scope = scope,
        options = options,
    ), scope, binding.slashCommands)

    /** The conversation's shared model source for its chip and context meter; null without chips. */
    val models: ConversationModels? = options.models as? ConversationModels

    /** The composer's context meter, the shell's reading for this conversation. */
    fun updateContextUsage(usage: ContextWindowUsageState) {
        hostInputs.update { it.copy(contextUsage = usage) }
    }

    /** The conversation this port serves; the canvas docked under the page is that conversation's board. */
    val target: TimelineChatTarget = binding.target

    override val uiState: StateFlow<ChatUiState> get() = port.uiState
    override val composer: StateFlow<ChatComposerUiState> get() = port.composer
    override val actions: ChatActions get() = port.actions
    override val capabilities: StateFlow<ChatSurfaceCapabilities> get() = port.capabilities
    override val recompileStatus: StateFlow<RecompileStatus> get() = port.recompileStatus

    /** Stops the conversation's timeline (its stream subscriber and send pipeline). */
    fun close() = try { loop.close() } finally { settled() }

    companion object {
        /** Opens the page with history ahead of any secondary reads started by its chips. */
        operator fun invoke(binding: WebChatBinding, scope: CoroutineScope): WebChatSessionPort =
            binding.open(scope) { WebChatSessionPort(binding, scope, it) }

        private const val LOG_TAG = "WebChat"

        /** The host's outbox and parked requests, mirrored for as long as [scope] (the chat) lives. */
        private fun hostApprovalState(binding: WebChatBinding, scope: CoroutineScope): ChatApprovalStateSource? {
            val host = binding.hostApprovals ?: return null
            return ChatApprovalAnswerer(scope).apply { bind(host.queuedApprovalRequestIds, host.pendingApprovalDetails) }
        }
    }
}
