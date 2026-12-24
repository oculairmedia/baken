package ca.oculair.baken.feature.chat.coordination

import ca.oculair.baken.data.transport.appserver.stop.RunningReplyStop
import ca.oculair.baken.data.chat.send.ChatSendCoordinator
import ca.oculair.baken.data.chat.send.ChatSendQueueControls
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.send.ChatSendUiSink
import ca.oculair.baken.data.chat.send.ScopedRuntimeEvent
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.runtime.toRuntimeEventDrafts
import ca.oculair.baken.data.timeline.api.TimelineExternalTransportWriter
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.runtime.BackendDescriptor
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RuntimeEventDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import ca.oculair.baken.ui.chat.render.ChatUiState
import ca.oculair.baken.ui.chat.render.ConversationState

/**
 * Owns the admin-shim mobile WebSocket send path.
 *
 * letta-mobile-9ejia.5: the platform-neutral send orchestration (optimistic
 * bubble, otid reconciliation, pending-send queue, turn lifecycle on
 * [WsTimelineEvent]) now lives in the shared [ChatSendCoordinator] in
 * sharedLogic so desktop can reuse it. This class stays Android-side only to
 * (a) translate the shared [ChatSendUiSink] callbacks onto the Compose-coupled
 * [ChatUiState] and (b) supply the Android-only runtime-event recording seam
 * (the `toRuntimeEventDrafts` mapper + sink live in core:data). There is NO
 * behavior change versus the previous inline implementation.
 */
internal class WsChatSendCoordinator(
    scope: CoroutineScope,
    private val agentId: String,
    activeConfig: () -> LettaConfig?,
    wsChatBridge: WsChatBridge,
    timelineRepository: TimelineExternalTransportWriter,
    conversationRepository: IConversationRepository,
    private val uiState: MutableStateFlow<ChatUiState>,
    clearComposerAfterSend: () -> Unit,
    private val activeConversationId: () -> String?,
    setActiveConversationId: (String) -> Unit,
    startTimelineObserver: (String) -> Unit,
    clientVersionProvider: ChatClientVersionProvider,
    private val backendDescriptor: () -> BackendDescriptor? = { null },
    private val runtimeEventSink: suspend (List<RuntimeEventDraft>) -> Unit = {},
    prepareConversation: suspend (String) -> Unit = {},
    stopRunningReply: suspend (ca.oculair.baken.data.model.ConversationId) -> RunningReplyStop = { RunningReplyStop.Unknown },
) {
    var isTurnActive: () -> Boolean = { uiState.value.isStreaming }

    /** [conversationId]'s turn is live: streaming and typing on, any error cleared. */
    private fun markStreaming(conversationId: String) = uiState.update { current ->
        current.copy(conversationState = ConversationState.Ready(conversationId), isStreaming = true, isAgentTyping = true, error = null)
    }

    private val uiSink = object : ChatSendUiSink {
        override fun currentError(): String? = uiState.value.error
        override fun isStreaming(): Boolean = isTurnActive()
        override fun isAgentTyping(): Boolean = uiState.value.isAgentTyping

        override fun onSendDispatched(conversationId: String?) {
            uiState.update { current ->
                current.copy(
                    conversationState = conversationId
                        ?.let { ConversationState.Ready(it) }
                        ?: current.conversationState,
                    isStreaming = true,
                    isAgentTyping = true,
                    error = null,
                )
            }
        }

        override fun onSendQueued(conversationId: String) {
            markStreaming(conversationId)
        }

        override fun onSendFailed(message: String) {
            uiState.update { current ->
                current.copy(
                    error = message,
                    isStreaming = false,
                    isAgentTyping = false,
                )
            }
        }

        override fun onError(message: String?) {
            uiState.update { current -> current.copy(error = message) }
        }

        override fun onTurnStarted(conversationId: String) {
            markStreaming(conversationId)
        }

        override fun onMessageDelta(conversationId: String) {
            markStreaming(conversationId)
        }

        override fun onUsage(promptTokens: Int, completionTokens: Int, totalTokens: Int) {
            uiState.update { current ->
                current.copy(
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    totalTokens = totalTokens,
                )
            }
        }

        override fun onTurnFinished(error: String?) {
            uiState.update { current ->
                current.copy(
                    isStreaming = false,
                    isAgentTyping = false,
                    error = error,
                )
            }
        }

        override fun onTurnVisuallyComplete() {
            uiState.update { current ->
                current.copy(
                    isStreaming = false,
                    isAgentTyping = false,
                )
            }
        }

        override fun onTransientDisconnect(hasActiveSend: Boolean) {
            uiState.update { current ->
                current.copy(
                    error = null,
                    isStreaming = current.isStreaming || hasActiveSend,
                    isAgentTyping = current.isAgentTyping || hasActiveSend,
                )
            }
        }

        override fun onDisconnectFailure(error: String) {
            uiState.update { current ->
                current.copy(
                    error = error,
                    isStreaming = false,
                    isAgentTyping = false,
                )
            }
        }
    }

    private val delegate = ChatSendCoordinator(
        scope = scope,
        agentId = agentId,
        activeConfig = activeConfig,
        wsChatBridge = wsChatBridge,
        timelineRepository = timelineRepository,
        conversationRepository = conversationRepository,
        ui = uiSink,
        clearComposerAfterSend = clearComposerAfterSend,
        activeConversationId = activeConversationId,
        setActiveConversationId = setActiveConversationId,
        startTimelineObserver = startTimelineObserver,
        prepareConversation = prepareConversation,
        stopRunningReply = stopRunningReply,
        clientVersion = { clientVersionProvider.clientVersion },
        otidGenerator = { "cm-android-${UUID.randomUUID()}" },
        recordRuntimeEvents = ::recordRuntimeEvents,
    )

    fun send(
        text: String,
        attachments: List<MessageContentPart.Image> = emptyList(),
    ): Job = delegate.send(text, attachments)

    /** Sends that publish their identity and the runs they start (voice mode follows its replies by them). */
    val identifiedSend: ca.oculair.baken.data.chat.sentruns.IdentifiedChatSend get() = delegate.identifiedSend

    /** Stops the active turn; null when there is none. See [ca.oculair.baken.data.chat.send.ChatSendCoordinator.cancel]. */
    fun cancel() = delegate.cancel()

    /** [cancel], awaited; see [ca.oculair.baken.data.chat.send.ChatSendCoordinator.stopActiveTurn]. */
    suspend fun stopActiveTurn() = delegate.stopActiveTurn()

    /** letta-mobile-1n5py: the send queue; the UI reads the visible one from [ChatUiState.sendQueue]. */
    val sendQueue: ChatSendQueueControls get() = delegate.sendQueue

    init {
        mirrorVisibleSendQueue(scope)
    }

    /** Keeps [ChatUiState.sendQueue] on the visible conversation's queue as either one changes. */
    private fun mirrorVisibleSendQueue(scope: CoroutineScope) {
        val visibleConversation = uiState
            .map { (it.conversationState as? ConversationState.Ready)?.conversationId }
            .distinctUntilChanged()
        scope.launch {
            combine(delegate.sendQueue.state, visibleConversation) { queues, visible ->
                (visible ?: activeConversationId())?.let { queues[QueueConversationId(it)] } ?: ConversationSendQueue()
            }
                .distinctUntilChanged()
                .collect { queue -> uiState.update { it.copy(sendQueue = queue) } }
        }
    }

    /** letta-mobile-ztuog: this chat is on screen; other agents' chats detach once idle. */
    fun selectForEvents() = delegate.eventSubscription.select()

    internal suspend fun handleEvent(event: WsTimelineEvent) = delegate.handleEvent(event)

    private suspend fun recordRuntimeEvents(events: List<ScopedRuntimeEvent>) {
        val backend = backendDescriptor() ?: return
        val drafts = events.flatMap { scopedEvent ->
            val conversationId = (scopedEvent.conversationId ?: activeConversationId())
                ?.let(::ConversationId)
            scopedEvent.event.toRuntimeEventDrafts(
                backend = backend,
                fallbackAgentId = AgentId(agentId),
                fallbackConversationId = conversationId,
            )
        }
        if (drafts.isEmpty()) return
        runtimeEventSink(drafts)
    }
}
