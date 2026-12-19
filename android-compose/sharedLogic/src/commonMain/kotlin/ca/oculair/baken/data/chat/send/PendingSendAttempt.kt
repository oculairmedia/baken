package ca.oculair.baken.data.chat.send

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.timeline.CanonicalPendingLocalStore
import ca.oculair.baken.data.timeline.api.TimelineExternalTransportWriter
import ca.oculair.baken.data.timeline.api.TimelinePendingSendAttempt

internal fun QueuedChatSend.pendingAttempt(agent: String) = TimelinePendingSendAttempt(
    AgentId(agent), ConversationId(conversationId.value), MessageId(id.value), attempt,
)

internal suspend fun ConversationTurnState.markPendingOutcome(
    writer: TimelineExternalTransportWriter,
    agent: String,
    delivery: CanonicalPendingLocalStore.Delivery,
) {
    val attempt = inFlightSend?.pendingAttempt(agent) ?: TimelinePendingSendAttempt(
        AgentId(agent), ConversationId(ownerConversationId), MessageId(otid ?: return), 0,
    )
    writer.markPendingSend(attempt, delivery)
}
