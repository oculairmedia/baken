package com.letta.mobile.data.push

import com.letta.mobile.data.channel.NotificationCandidatePhase
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.channel.NotificationDeliveryCandidate
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.serialization.LettaJson

/** Decodes only bounded decrypted v1 cards with the identities needed for delivery. */
fun decodePushCard(content: ByteArray, decrypted: Boolean): WebPushCard? {
    if (!decrypted || content.isEmpty() || content.size > MAX_CARD_BYTES) return null
    val card = runCatching {
        LettaJson.wire.decodeFromString<WebPushCard>(content.decodeToString(throwOnInvalidSequence = true))
    }.getOrNull() ?: return null
    if (card.v != 1 || card.agentId.isBlank() || card.conversationId.isBlank()) return null
    return when (card) {
        is WebPushCard.TurnReply -> card.takeIf { it.messageId.isNotBlank() }
        is WebPushCard.ApprovalNeeded -> card.takeIf { it.requestId.isNotBlank() }
    }
}

/** Uses the same message identity and final preview policy as live and heartbeat notifications. */
fun WebPushCard.TurnReply.replyNotification(): NotificationDeliveryCandidate =
    NotificationDeliveryCandidate(
        conversationId = conversationId,
        agentId = agentId,
        agentName = agentName ?: "Agent",
        conversationSummary = conversationSummary,
        messageId = messageId,
        runId = runId,
        source = NotificationCandidateSource.WebPush,
        phase = NotificationCandidatePhase.Settled,
        previewText = preview,
        isFinal = true,
    )

private const val MAX_CARD_BYTES = 2_048

/** Receiver boundary for a distributor-verified registration instance. */
fun interface PushIngress {
    fun handle(content: ByteArray, decrypted: Boolean, instance: String)
}

/** Checks the stored association before a received notification can be displayed. */
fun interface PushRegistrationAuthorizer {
    fun accepts(instance: String): Boolean
}
