package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.drafts.DraftKey
import androidx.compose.runtime.Immutable
import ca.oculair.baken.data.chat.projection.ChatDisplayMode
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.chat.projection.buildChatRenderModel
import ca.oculair.baken.data.chat.runtime.ChatComposerPolicy
import ca.oculair.baken.data.chat.runtime.ChatComposerSendDraft
import ca.oculair.baken.data.chat.runtime.ChatComposerState
import ca.oculair.baken.data.chat.runtime.ChatConnectionState
import ca.oculair.baken.data.chat.runtime.ChatConversationGroup
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.chat.runtime.ChatScreenStatus
import ca.oculair.baken.data.chat.runtime.ChatSessionReducer
import ca.oculair.baken.data.chat.runtime.ChatSessionState
import ca.oculair.baken.data.chat.runtime.SendId
import ca.oculair.baken.data.chat.runtime.SendPhase
import ca.oculair.baken.data.chat.runtime.SessionDrafts
import ca.oculair.baken.data.chat.runtime.chatScreenStatusOf
import ca.oculair.baken.data.chat.runtime.groupConversationsByAgentName
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.UiMessage
import ca.oculair.baken.data.model.toUiMediaAttachment
import ca.oculair.baken.data.shell.FocusAvailability
import ca.oculair.baken.data.shell.chatFocusAvailable
import ca.oculair.baken.desktop.DesktopBootstrapState
import ca.oculair.baken.ui.chat.session.ConversationModelFocus
import ca.oculair.baken.ui.chat.session.ConversationModelUpdate

typealias DesktopConversationSummary = ChatConversationSummary
typealias DesktopChatConnectionState = ChatConnectionState

@Immutable
data class DesktopChatSurfaceState(
    val conversations: List<DesktopConversationSummary>,
    val selectedConversationId: String?,
    val messagesByConversationId: Map<String, List<UiMessage>>,
    val composerText: String,
    val pendingImageAttachments: List<MessageContentPart.Image> = emptyList(),
    val isLoading: Boolean = false,
    val isRemoteBacked: Boolean = false,
    val connectionState: DesktopChatConnectionState = DesktopChatConnectionState.Demo,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    /** Composer-specific error, also mirrored in [errorMessage] for the legacy page. */
    val composerErrorMessage: String? = null,
    val backendLabel: String,
    val sessionGraphId: Long,
    val selectionGeneration: Long = 0L,
    /** Drafts awaiting delivery. */
    val inFlight: Map<SendId, SendPhase> = emptyMap(),
    val parked: SessionDrafts = emptyMap(),
    val draftKey: DraftKey = DraftKey(conversations.firstOrNull { it.id == selectedConversationId }?.agentId, selectedConversationId),
    val composerModelLabel: String = "Auto",
    val appContext: String = "",
) {
    val composer: ChatComposerState
        get() = ChatComposerState(
            text = composerText,
            appContext = appContext,
            pendingImageAttachments = pendingImageAttachments,
        )

    val runtimeState: ChatSessionState
        get() = ChatSessionState(
            conversations = conversations,
            selectedConversationId = selectedConversationId,
            messagesByConversationId = messagesByConversationId,
            composer = composer,
            connectionState = connectionState,
            isRemoteBacked = isRemoteBacked,
            isLoading = isLoading,
            statusMessage = statusMessage,
            errorMessage = errorMessage,
            draftKey = draftKey, parked = parked, inFlight = inFlight,
            selectionGeneration = selectionGeneration,
        )
    val selectedConversation: DesktopConversationSummary? get() = conversations.firstOrNull { it.id == selectedConversationId }

    val conversationGroups: List<ChatConversationGroup> get() = groupConversationsByAgentName(conversations)

    /** Whether this chat owns an unsettled attempt. */
    val isSending: Boolean get() = inFlight.keys.any { it.origin == draftKey }
    val selectedMessages: List<UiMessage> get() = selectedConversationId?.let { messagesByConversationId[it] }.orEmpty()

    val renderItems: List<ChatRenderItem> get() = buildDesktopChatRenderItems(selectedMessages)

    val canSend: Boolean
        get() = selectedConversation != null && ChatSessionReducer.canSend(runtimeState)

    val shouldShowStatePanel: Boolean
        get() = ChatSessionReducer.shouldShowStatePanel(runtimeState)

    /** Shared descriptor for the current chat screen condition. */
    val chatScreenStatus: ChatScreenStatus
        get() = chatScreenStatusOf(runtimeState)
}
/** Read the chat surface through the workspace target while controller effects catch up. */
internal fun DesktopChatSurfaceState.projectWorkspace(workspace: ca.oculair.baken.data.shell.ShellWorkspaceState,
    currentTarget: Boolean): DesktopChatSurfaceState {
    val target = workspace.currentFocus
    val same = currentTarget && selectedConversationId == target.conversationId?.value &&
        (selectedConversationId == null || selectedConversation?.agentId == target.agentId?.value || selectedConversation == null &&
            workspace.conversationAvailability == FocusAvailability.Unavailable)
    if (same) return if (workspace.chatFocusAvailable) this else copy(isRemoteBacked = false)
    val lookupError = currentTarget && target.conversationId != null && selectedConversation == null &&
        selectedConversationId == target.conversationId?.value && errorMessage != null
    return copy(selectedConversationId = target.conversationId?.value, messagesByConversationId = emptyMap(),
        composerText = "", appContext = "", pendingImageAttachments = emptyList(),
        isLoading = target.conversationId != null && !lookupError, isRemoteBacked = false,
        errorMessage = errorMessage.takeIf { lookupError }, composerErrorMessage = null)
}

fun initialLiveDesktopChatSurfaceState(bootstrapState: DesktopBootstrapState): DesktopChatSurfaceState =
    DesktopChatSurfaceState(
        conversations = emptyList(),
        selectedConversationId = null,
        messagesByConversationId = emptyMap(),
        composerText = "", appContext = "",
        pendingImageAttachments = emptyList(),
        isLoading = true,
        isRemoteBacked = true,
        connectionState = DesktopChatConnectionState.Loading,
        statusMessage = "Connecting to ${bootstrapState.config.serverUrl}",
        errorMessage = null,
        backendLabel = "${bootstrapState.config.serverUrl} - graph ${bootstrapState.sessionGraphId}",
        sessionGraphId = bootstrapState.sessionGraphId,
    )

fun DesktopChatSurfaceState.selectConversation(
    conversationId: String,
): DesktopChatSurfaceState {
    val next = ChatSessionReducer.selectConversation(
        state = runtimeState,
        conversationId = conversationId,
        remoteBacked = isRemoteBacked,
    )
    return withRuntimeState(next)
}

/** [conversation] as the only one, selected, its [messages] drawn from memory with no backend behind them. */
internal fun DesktopChatSurfaceState.withLocalTranscript(conversation: DesktopConversationSummary, messages: List<UiMessage>) =
    copy(conversations = listOf(conversation), selectedConversationId = conversation.id,
        messagesByConversationId = mapOf(conversation.id to messages), composerText = "",
        appContext = "", pendingImageAttachments = emptyList(),
        isLoading = false, isRemoteBacked = false, connectionState = DesktopChatConnectionState.Demo,
        statusMessage = null, errorMessage = null, composerErrorMessage = null)

fun DesktopChatSurfaceState.withComposerText(text: String): DesktopChatSurfaceState =
    withRuntimeState(ChatSessionReducer.updateComposerText(runtimeState, text))

fun DesktopChatSurfaceState.withImageAttachment(image: MessageContentPart.Image): DesktopChatSurfaceState =
    withRuntimeState(ChatSessionReducer.attachImage(runtimeState, image))

fun DesktopChatSurfaceState.withRuntimeState(runtimeState: ChatSessionState): DesktopChatSurfaceState =
    copy(
        conversations = runtimeState.conversations,
        selectedConversationId = runtimeState.selectedConversationId,
        messagesByConversationId = runtimeState.messagesByConversationId,
        composerText = runtimeState.composer.text,
        appContext = runtimeState.composer.appContext,
        pendingImageAttachments = runtimeState.composer.pendingImageAttachments,
        isLoading = runtimeState.isLoading,
        isRemoteBacked = runtimeState.isRemoteBacked,
        connectionState = runtimeState.connectionState,
        statusMessage = runtimeState.statusMessage,
        errorMessage = runtimeState.errorMessage,
        draftKey = runtimeState.draftKey, parked = runtimeState.parked, inFlight = runtimeState.inFlight,
        selectionGeneration = runtimeState.selectionGeneration,
    )

/** The model chip's conversation: the selected one, with the label the surface shows for it. */
internal fun modelFocusOf(state: DesktopChatSurfaceState): ConversationModelFocus = ConversationModelFocus(
    conversationId = state.selectedConversationId?.let(::ConversationId),
    agentId = state.selectedConversation?.agentId?.takeIf(String::isNotBlank)?.let(::AgentId),
    label = state.composerModelLabel,
)

/** Applies a model chip change: its label only while that conversation is still selected, its error always. */
internal fun DesktopChatSurfaceState.withModelUpdate(update: ConversationModelUpdate): DesktopChatSurfaceState {
    val label = update.label?.takeIf { selectedConversationId == update.conversationId.value } ?: composerModelLabel
    return copy(composerModelLabel = label, errorMessage = update.error ?: errorMessage)
}

/** Shows [message] as the composer's error (and, for the legacy page, the surface error). */
internal fun DesktopChatSurfaceState.withComposerError(message: String): DesktopChatSurfaceState =
    copy(composerErrorMessage = message, errorMessage = message)

/** Clears the composer's error, and the surface error when that was the same error. */
internal fun DesktopChatSurfaceState.withoutComposerError(): DesktopChatSurfaceState {
    val composerError = composerErrorMessage ?: return this
    return copy(composerErrorMessage = null, errorMessage = errorMessage.takeUnless { it == composerError })
}

fun DesktopChatSurfaceState.sendLocalMessage(): DesktopChatSurfaceState {
    val draft = ChatComposerPolicy.beginSend(composer) ?: return this
    return sendLocalMessage(draft)
}

/** Sends [draft] in the demo backend; [draft]'s nextState is the composer afterwards. */
fun DesktopChatSurfaceState.sendLocalMessage(draft: ChatComposerSendDraft): DesktopChatSurfaceState {
    val conversationId = selectedConversationId ?: return this
    val text = draft.text
    val attachments = draft.attachments

    val currentMessages = messagesByConversationId[conversationId].orEmpty()
    val localMessage = UiMessage(
        id = "desktop-local-${conversationId}-${currentMessages.size + 1}",
        role = "user",
        content = ca.oculair.baken.ui.chat.render.visibleAppPrompt(text),
        timestamp = "2026-06-07T16:${(currentMessages.size + 10).toString().padStart(2, '0')}:00Z",
        isPending = true,
        attachments = attachments.map { it.toUiMediaAttachment() },
    )

    return withRuntimeState(
        ChatSessionReducer.queueLocalMessage(
            state = runtimeState,
            draft = draft,
            message = localMessage,
            preview = text,
        ),
    )
}

private fun buildDesktopChatRenderItems(
    messages: List<UiMessage>,
): List<ChatRenderItem> =
    buildChatRenderModel(
        messages = messages,
        mode = ChatDisplayMode.Interactive,
    ).renderItems.asReversed()
