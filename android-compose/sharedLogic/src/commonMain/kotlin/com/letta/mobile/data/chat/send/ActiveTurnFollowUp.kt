package com.letta.mobile.data.chat.send

import com.letta.mobile.data.chat.sentruns.SentMessageId
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.timeline.CanonicalPendingLocalStore.Delivery
import com.letta.mobile.data.timeline.api.PendingSendReservation
import com.letta.mobile.data.timeline.api.TimelineExternalTransportWriter
import com.letta.mobile.data.transport.WsChatBridge
import com.letta.mobile.data.transport.api.ActiveTurnSteeringOutcome
import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CancellationException

internal val QueuedChatSend.messageId: SentMessageId get() = SentMessageId(id.value)

/** Capture the original input, which must still own the transport's lease when it accepts a follow-up. */
internal fun ConversationTurnRegistry.steeringOwner(
    conversation: ConversationId,
    queue: ChatSendQueue,
    bridge: WsChatBridge,
): QueuedChatSend? {
    val waiting = queue.queueFor(QueueConversationId(conversation.value))
    if (!waiting.isEmpty || waiting.paused || conversation.value.isBlank()) return null
    val state = peekState(conversation) ?: return null
    return state.inFlightSend?.takeIf { !state.reachedTerminal && bridge.hasActiveChatTurn(conversation.value) }
}

/** The outbox's row and byte budgets apply before any input can reach the host. */
internal suspend fun TimelineExternalTransportWriter.admitFollowUp(
    send: QueuedChatSend,
    agent: String,
    reservation: PendingSendReservation,
    foreground: ConversationChatUi,
): Boolean = runCatching {
    acceptPendingSend(send.pendingAttempt(agent), send.text, send.attachments, reservation)
}.getOrElse { failure ->
    if (failure !is Exception || failure is CancellationException) throw failure
    Telemetry.error("AdminChatVM", "ws.followUp.pendingRejected", failure)
    foreground.error(ConversationId(send.conversationId.value), "Couldn’t save this follow-up. It was not sent.")
    false
}

/** Only a null result proves ordinary submission is safe. A lost response may follow a successful delivery. */
internal suspend fun WsChatBridge.submitFollowUp(
    agent: AgentId,
    send: QueuedChatSend,
    owner: QueuedSendId,
): ActiveTurnSteeringOutcome? = runCatching {
    steerActiveTurn(
        agent, ConversationId(send.conversationId.value), send.text, send.id.value, ownerMessageId = SentMessageId(owner.value),
    )
}.getOrElse { failure ->
    if (failure !is Exception || failure is CancellationException) throw failure
    ActiveTurnSteeringOutcome.Unknown("connection interrupted")
}

/** Refresh the reserved entry by attempt. Appending it again could resurrect an already ingested echo. */
internal suspend fun TimelineExternalTransportWriter.completeFollowUp(
    send: QueuedChatSend,
    agent: String,
    reservation: PendingSendReservation,
    outcome: ActiveTurnSteeringOutcome?,
) {
    runCatching {
        when (outcome) {
            ActiveTurnSteeringOutcome.Accepted -> {
                if (!reservation.durable) {
                    appendExternalTransportLocal(agent, send.conversationId.value, send.text, send.id.value, send.attachments)
                }
                markPendingSend(send.pendingAttempt(agent), Delivery.Sent)
            }
            is ActiveTurnSteeringOutcome.Unknown -> reservation.uncertain()
            ActiveTurnSteeringOutcome.Rejected, null -> reservation.release()
        }
        if (reservation.durable && outcome != ActiveTurnSteeringOutcome.Accepted) {
            markPendingSend(send.pendingAttempt(agent), Delivery.Sending)
        }
    }.onFailure { failure ->
        if (failure !is Exception || failure is CancellationException) throw failure
        // A persisted dispatch is still recoverable by echo. A projection failure never permits a second send.
        Telemetry.error("AdminChatVM", "ws.followUp.outboxUpdateFailed", failure)
    }
}

internal fun ConversationChatUi.followUpNotice(conversation: ConversationId, outcome: ActiveTurnSteeringOutcome?) {
    when (outcome) {
        ActiveTurnSteeringOutcome.Rejected -> error(conversation, "Follow-up was rejected")
        is ActiveTurnSteeringOutcome.Unknown -> error(conversation, "Could not confirm follow-up delivery: ${outcome.reason}")
        else -> Unit
    }
}
