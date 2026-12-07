package com.letta.mobile.data.push

import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.channel.NotificationCandidatePhase
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.channel.NotificationDeliveryCandidate
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.serialization.LettaJson

/** Decodes only bounded decrypted v1 cards with the identities needed for delivery. */
fun decodePushCard(content: ByteArray, decrypted: Boolean): WebPushCard? {
    if (!decrypted) return null
    if (content.size !in 1..MAX_CARD_BYTES) return null
    return runCatching {
        LettaJson.wire.decodeFromString<WebPushCard>(content.decodeToString(throwOnInvalidSequence = true))
    }.getOrNull()?.takeIf { it.v == 1 && it.hasDeliveryIdentity() }
}

private fun WebPushCard.hasDeliveryIdentity(): Boolean {
    if (agentId.isBlank() || conversationId.isBlank()) return false
    return when (this) {
        is WebPushCard.TurnReply -> messageId.isNotBlank()
        is WebPushCard.ApprovalNeeded -> requestId.isNotBlank()
    }
}

/** Uses the same message identity and final preview policy as live and heartbeat notifications. */
fun WebPushCard.TurnReply.replyNotification(hostId: NodePeerIdentity): NotificationDeliveryCandidate =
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
        hostId = hostId.value,
    )

private const val MAX_CARD_BYTES = 2_048

/** Receiver boundary for a distributor-verified registration instance. */
fun interface PushIngress {
    fun handle(content: ByteArray, decrypted: Boolean, instance: String)
}

/** Resolves the trusted host from the locally confirmed instance before displaying a notification. */
fun interface PushRegistrationAuthorizer {
    fun authorizedHost(instance: String): String?
}
