package com.letta.mobile.data.chat.exchanges

import androidx.compose.runtime.Immutable
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Frozen `agent-exchange-v1` wire record. Unknown fields are ignored by [AgentExchangeWireCodec]. */
@Serializable
@Immutable
data class AgentExchangeWire(
    val version: Int,
    @SerialName("exchange_id") val exchangeId: String,
    val origin: AgentExchangeOriginWire,
    val recipient: AgentExchangeRecipientWire,
    val destination: AgentExchangeDestinationWire,
    val state: AgentExchangeStateWire,
    val rounds: List<AgentExchangeRoundWire>,
)

@Serializable
@Immutable
data class AgentExchangeOriginWire(
    @SerialName("chat_task_id") val chatTaskId: String,
    val sender: AgentExchangeAddressWire,
)

@Serializable
@Immutable
data class AgentExchangeRecipientWire(
    @SerialName("agent_id") val agentId: String,
)

@Serializable
@Immutable
data class AgentExchangeDestinationWire(
    @SerialName("conversation_id") val conversationId: String,
    val authorized: Boolean,
)

@Serializable
@Immutable
data class AgentExchangeRoundWire(
    @SerialName("round_id") val roundId: String,
    val outgoing: AgentExchangeOutgoingWire,
    val state: AgentExchangeStateWire,
    val events: List<AgentExchangeEventWire> = emptyList(),
    val reply: AgentExchangeReplyWire? = null,
)

@Serializable
@Immutable
data class AgentExchangeOutgoingWire(val message: String)

@Serializable
@Immutable
data class AgentExchangeAddressWire(
    @SerialName("agent_id") val agentId: String,
    @SerialName("conversation_id") val conversationId: String,
)

@Serializable
@Immutable
enum class AgentExchangeStateWire {
    @SerialName("queued") Queued,
    @SerialName("sent") Sent,
    @SerialName("received") Received,
    @SerialName("working") Working,
    @SerialName("replied") Replied,
    @SerialName("failed") Failed,
}

@Serializable
@Immutable
data class AgentExchangeEventWire(
    val sequence: Long,
    val state: AgentExchangeStateWire,
    val at: String? = null,
    val evidence: String,
)

@Serializable
@Immutable
data class AgentExchangeReplyWire(
    val message: String,
    val sender: AgentExchangeAddressWire,
)

/** Shared, wire-free projection used by each client timeline before Compose paints it. */
@Immutable
data class AgentExchangeTimelineProjection(
    val exchangeId: String,
    val originTaskId: String,
    val sender: AgentId,
    val recipient: AgentId,
    val state: AgentExchangeState,
    val rounds: List<AgentExchangeRound>,
    /** Null unless the frozen record explicitly grants the target. */
    val authorizedConversation: ConversationId?,
)

@Immutable
data class AgentExchangeRound(
    val roundId: String,
    val outgoingMessage: String,
    val reply: AgentExchangePublicReply? = null,
)

@Immutable
data class AgentExchangePublicReply(
    val sender: AgentId,
    val recipient: AgentId,
    val message: String,
    val state: AgentExchangeState = AgentExchangeState.Replied,
)

@Immutable
enum class AgentExchangeState {
    Queued,
    Sent,
    Received,
    Working,
    Replied,
    Failed,
}

/**
 * Pure, fail-closed mapping from the frozen v1 record. A malformed record becomes invisible rather
 * than being guessed into a visible exchange. Follow-ups preserve every public outgoing message.
 */
fun AgentExchangeWire.toTimelineProjectionOrNull(): AgentExchangeTimelineProjection? {
    if (version != AGENT_EXCHANGE_WIRE_VERSION || exchangeId.isBlank() || origin.chatTaskId.isBlank()) return null
    if (origin.sender.agentId.isBlank() || recipient.agentId.isBlank()) return null
    if (
        destination.conversationId.isBlank() ||
        rounds.isEmpty() ||
        rounds.any { !it.isValidFor(recipient.agentId, destination.conversationId) }
    ) return null

    val sender = AgentId(origin.sender.agentId)
    val recipient = AgentId(recipient.agentId)
    return AgentExchangeTimelineProjection(
        exchangeId = exchangeId,
        originTaskId = origin.chatTaskId,
        sender = sender,
        recipient = recipient,
        state = state.toPresentationState(),
        rounds = rounds.map { round -> round.toPresentationRound(sender) },
        authorizedConversation = destination.conversationId.takeIf { destination.authorized }?.let(::ConversationId),
    )
}

private fun AgentExchangeRoundWire.isValidFor(recipientId: String, destinationId: String): Boolean =
    roundId.isNotBlank() && outgoing.message.isNotBlank() && events.areOrderedAndUnique() &&
        (reply == null || (state == AgentExchangeStateWire.Replied && reply.message.isNotBlank() &&
            reply.sender.agentId == recipientId && reply.sender.conversationId == destinationId))

private fun AgentExchangeRoundWire.toPresentationRound(originSender: AgentId): AgentExchangeRound =
    AgentExchangeRound(
        roundId = roundId,
        outgoingMessage = outgoing.message,
        reply = reply?.let {
            AgentExchangePublicReply(
                sender = AgentId(it.sender.agentId),
                recipient = originSender,
                message = it.message,
            )
        },
    )

private fun List<AgentExchangeEventWire>.areOrderedAndUnique(): Boolean = zipWithNext().all { (previous, next) ->
    next.sequence > previous.sequence
}

private fun AgentExchangeStateWire.toPresentationState(): AgentExchangeState = when (this) {
    AgentExchangeStateWire.Queued -> AgentExchangeState.Queued
    AgentExchangeStateWire.Sent -> AgentExchangeState.Sent
    AgentExchangeStateWire.Received -> AgentExchangeState.Received
    AgentExchangeStateWire.Working -> AgentExchangeState.Working
    AgentExchangeStateWire.Replied -> AgentExchangeState.Replied
    AgentExchangeStateWire.Failed -> AgentExchangeState.Failed
}

const val AGENT_EXCHANGE_WIRE_VERSION = 1
