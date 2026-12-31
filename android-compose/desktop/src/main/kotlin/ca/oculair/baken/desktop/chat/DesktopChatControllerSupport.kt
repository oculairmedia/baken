package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.attachment.AttachmentLimits
import ca.oculair.baken.data.chat.runtime.ChatComposerError
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageContentPart
import ca.oculair.baken.data.subagents.SubagentView
import ca.oculair.baken.data.timeline.Timeline
import ca.oculair.baken.data.timeline.TimelineTransport
import ca.oculair.baken.ui.chat.session.SubagentTimelineRoute
import kotlinx.coroutines.flow.StateFlow

internal fun ChatComposerError.toDesktopMessage(limits: AttachmentLimits): String = when (this) {
    ChatComposerError.MaxAttachmentCountExceeded -> "Attach up to ${limits.maxAttachmentCount} images."
    ChatComposerError.MaxTotalBase64BytesExceeded -> "Attached images exceed the desktop payload limit."
    ChatComposerError.AttachmentLoadFailed -> "Could not attach image."
}

interface DesktopTimelineLoop {
    val state: StateFlow<Timeline>
    suspend fun hydrate(request: DesktopTimelineHydrateRequest = DesktopTimelineHydrateRequest())
    suspend fun send(request: DesktopTimelineSendRequest): String
    fun close()
    suspend fun closeAndAwait() = close()
}

data class DesktopTimelineHydrateRequest(
    val limit: TimelinePageLimit = TimelinePageLimit(50),
    val recordConversationCursor: Boolean = false,
)

data class DesktopTimelineSendRequest(
    val content: MessageBody,
    val attachments: List<MessageContentPart.Image> = emptyList(),
    val localMessageId: LocalMessageId? = null,
    /** Signals that the local timeline now owns the input. */
    val onAppended: () -> Unit = {},
)

@JvmInline
value class MessageBody(val value: String)

@JvmInline
value class MessageListOrder(val value: String)

@JvmInline
value class TimelinePageLimit(val value: Int)

@JvmInline
internal value class DesktopChatLogTag(val value: String)

internal val DESKTOP_CHAT_LOG_TAG = DesktopChatLogTag("DesktopChat")

internal fun String.isDefaultShimConversationId(): Boolean =
    startsWith(DEFAULT_SHIM_CONVERSATION_PREFIX.value)

@JvmInline
private value class ConversationIdPrefix(val value: String)

/**
 * What the canonical opener needs from the controller. The transport is resolved here, by the same
 * routing the in-memory loop uses, so the two can never disagree about which remote conversation a
 * scope names.
 */
data class DesktopCanonicalOpenRequest(
    val agentId: String,
    val conversationId: String,
    val transport: TimelineTransport,
    val scope: kotlinx.coroutines.CoroutineScope,
)

internal fun desktopTimelineTransportFor(
    gateway: DesktopChatGateway,
    conversation: DesktopConversationSummary,
): TimelineTransport = resolveDesktopTimelineRouting(gateway, conversation).transport

internal data class DesktopTimelineRouting(
    val transport: TimelineTransport,
    val loopConversationId: ConversationId,
)

internal fun resolveDesktopTimelineRouting(
    gateway: DesktopChatGateway,
    conversation: DesktopConversationSummary,
): DesktopTimelineRouting = resolveDesktopTimelineRouting(gateway, ConversationId(conversation.id), conversation.agentId?.let(::AgentId))

/**
 * Child history is conversation-scoped, including addressable local-agent default conversations.
 * An external coding agent's view has no conversation to read, so it has no route: its pane shows
 * the host's status instead.
 */
internal fun desktopSubagentTimelineRoute(gateway: DesktopChatGateway, view: SubagentView): SubagentTimelineRoute? =
    view.conversationId?.let { SubagentTimelineRoute(gateway, it) }

private fun resolveDesktopTimelineRouting(
    gateway: DesktopChatGateway,
    conversationId: ConversationId,
    agentId: AgentId?,
): DesktopTimelineRouting {
    val usesDefaultShim = conversationId.value.isDefaultShimConversationId() && agentId != null
    return if (usesDefaultShim) {
        defaultShimRouting(gateway, conversationId, agentId!!)
    } else {
        DesktopTimelineRouting(transport = gateway, loopConversationId = conversationId)
    }
}

private fun defaultShimRouting(
    gateway: DesktopChatGateway,
    conversationId: ConversationId,
    agentId: AgentId,
): DesktopTimelineRouting =
    DesktopTimelineRouting(
        transport = DefaultShimDesktopTimelineTransport(
            gateway = gateway,
            ids = DefaultShimTransportIds(
                agentId = agentId,
                externalConversationId = conversationId,
            ),
        ),
        loopConversationId = ConversationId(
            "desktop-default-shim-${agentId.value}-${conversationId.value}",
        ),
    )

private val DEFAULT_SHIM_CONVERSATION_PREFIX = ConversationIdPrefix("conv-default-")

/** Safety cap so the thinking indicator can't get stuck if no reply arrives. */
internal const val THINKING_TIMEOUT_MS = 180_000L

/** Observe the desktop row's shared Stop. */
internal fun DesktopChatController.observeStop(row: DesktopConversationSummary?) = stops.observeStop(
    row?.agentId?.takeIf(String::isNotBlank)?.let(::AgentId), row?.id?.let(::ConversationId),
)

/** Holds the waiting messages of [conversation], whichever chat is selected; the result settles the hold. */
internal suspend fun DesktopChatController.holdStopQueue(conversation: ConversationId): suspend (Boolean) -> Unit =
    canonicalCoordinator(conversation.value)?.sendQueue?.holdForStop(QueueConversationId(conversation.value)) ?: {}

/** A refused Stop is reported in its own chat only, not in whichever chat is open by then. */
internal fun DesktopChatController.showStopRefusal(conversation: ConversationId, message: String) {
    if (state.value.selectedConversationId == conversation.value) showComposerError(message)
}
