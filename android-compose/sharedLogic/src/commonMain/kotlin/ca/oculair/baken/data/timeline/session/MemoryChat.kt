package ca.oculair.baken.data.timeline.session

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.timeline.timelineNow
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.model.MessageCreate
import ca.oculair.baken.data.model.MessageCreateRequest
import ca.oculair.baken.data.model.buildContentParts
import ca.oculair.baken.data.model.toJsonArray
import ca.oculair.baken.data.timeline.CanonicalExternalTransportWriter
import ca.oculair.baken.data.timeline.CanonicalTimelineCoordinator
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.data.timeline.IndexedCanonicalTimelineMaintenance
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineSyncEvent
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.data.timeline.signals.TimelineTurnSignal
import ca.oculair.baken.data.timeline.snapshot.TimelineScope
import ca.oculair.baken.data.transport.appserver.AppServerTimelineTransport
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineSend
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** Which messages this client sent, kept across a reload. */
fun interface SentReceipts {
    /** The time [key] was sent at, or null for another client's message. A [stamp] records it first. */
    fun receipt(key: String, stamp: String?): String?
}

/**
 * Opens a presentation on the connection's ledger. Cancelling [scope] releases this view, not the ledger. [receipts]
 * tells this client's own waiting messages from those of others.
 */
fun memoryChat(
    coordinator: CanonicalTimelineCoordinator,
    target: TimelineScope,
    scope: CoroutineScope,
    presentation: MutableStateFlow<CanonicalTimelinePresentation?>,
    receipts: SentReceipts = SentReceipts { _, _ -> null },
): TimelineChatSession = MemoryChat(coordinator, target, scope, presentation, receipts)

private class MemoryChat(
    coordinator: CanonicalTimelineCoordinator,
    target: TimelineScope,
    scope: CoroutineScope,
    presentation: MutableStateFlow<CanonicalTimelinePresentation?>,
    receipts: SentReceipts,
) : TimelineChatSession {
    override val acceptsFollowUps = true
    override val replyStreaming = MutableStateFlow(false)
    override val timeline = MutableStateFlow(Timeline(target.conversationId))
    override val events = MutableSharedFlow<TimelineSyncEvent>()

    private val session = scope.async {
        val owner = coordinator.acquire(target)
        val maintenance = IndexedCanonicalTimelineMaintenance(coordinator, scope, { _, _, _ -> }) {
            Telemetry.error("MemoryChat", "repair.failed", it)
        }
        val writer = CanonicalExternalTransportWriter(coordinator, { _, _ -> target }, maintenance)
        val observed = MutableStateFlow(false)
        val receiver = CanonicalTurnReceiver(coordinator, owner, writer, observed)
        scope.launch {
            combine(observed, owner.localInput) { remote, local -> remote || local != null }
                .collect { replyStreaming.value = it }
        }
        val transport = owner.session.transport
        val conversation = ConversationId(target.conversationId)
        val sender = CanonicalTimelineSend { key, send ->
            receipts.receipt(target.storageKey + key, timelineNow().toString())
            kotlinx.coroutines.withContext(coordinator.inputLifetime) {
                receiver.deliver(transport, target, key, send)
                writer.markExternalTransportLocalSent(target.agentId, target.conversationId, key)
            }
        }
        val chat = CanonicalTimelineChatSession(coordinator, owner, writer, sender, scope)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { chat.events.collect { events.emit(it) } }
        scope.launch { chat.timeline.collect { timeline.value = it } }
        if (transport is AppServerTimelineTransport) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                transport.turnSignals(conversation).collect { receiver.accept(it) }
            } finally {
                receiver.close()
            }
        }
        presentation.value = CanonicalTimelinePresentation.open(coordinator, owner, scope).also { view ->
            if (transport is AppServerTimelineTransport) scope.launch {
                transport.replayed.collect { snapshots ->
                    view.replayedQueue.value = snapshots[target.conversationId].orEmpty().mapNotNull { item ->
                        item.replayedPrompt(receipts.receipt(target.storageKey + item.clientMessageId, null))
                    }
                }
            }
            view.retryInPlace = chat::retryInPlace
            view.hostQueue = (transport as? AppServerTimelineTransport)?.hostRows(owner, view, scope, failure = { message ->
                events.emit(TimelineSyncEvent.StreamError("queue", message))
            }) { id ->
                view.removedByHost(ca.oculair.baken.data.model.MessageId(id.value))
            }
        }
        chat
    }

    override suspend fun hydrate() = session.await().hydrate()
    override suspend fun send(text: String, attachments: List<MessageContentPart.Image>) = session.await().send(text, attachments)
    override suspend fun sendTracked(send: TimelineSend, receipt: CompletableDeferred<Unit>, handedOver: () -> Unit) =
        session.await().sendTracked(send, receipt, handedOver)
}

private suspend fun CanonicalTurnReceiver.deliver(
    transport: TimelineTransport,
    target: TimelineScope,
    key: String,
    send: TimelineSend,
) {
    val ownsTurn = beginInput(key)
    var clean = false
    try {
        runCatchingCancellable {
            val messages = transport.submit(target, send.request(key), ownsTurn) ?: return
            messages.collect { accept(TimelineTurnSignal.Delta(it, key)) }
            clean = true
        }.getOrElse { failure ->
            throw IllegalStateException("Your message was not sent. Try again.", failure)
        }
    } finally {
        if (ownsTurn) endInput(key, clean)
    }
}

/** Follow-ups are acknowledged by the host; the existing turn already owns the reply stream. */
private suspend fun TimelineTransport.submit(
    target: TimelineScope,
    request: MessageCreateRequest,
    ownsTurn: Boolean,
): Flow<LettaMessage>? {
    val conversation = ConversationId(target.conversationId)
    val agent = target.agentId
    if (this !is AppServerTimelineTransport || agent == null) return sendConversationMessage(conversation, request)
    if (ownsTurn) return sendAs(conversation, AgentId(agent), request)
    followUp(conversation, AgentId(agent), request)
    return null
}

private fun TimelineSend.request(key: String): MessageCreateRequest {
    val content = if (attachments.isEmpty()) JsonPrimitive(text) else buildContentParts(text, attachments).toJsonArray()
    val message = MessageCreate(role = "user", content = content, otid = key)
    return MessageCreateRequest(
        messages = listOf(Json.encodeToJsonElement(MessageCreate.serializer(), message)),
        streaming = true,
        includePings = true,
        includeReturnMessageTypes = listOf("assistant_message", "reasoning_message", "tool_call_message", "tool_return_message"),
    )
}
