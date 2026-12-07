package com.letta.mobile.channel

import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.push.PushRegistrationAuthorizer
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.push.PushIngress
import com.letta.mobile.data.push.decodePushCard
import com.letta.mobile.data.push.replyNotification
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.util.Telemetry
import javax.inject.Inject
import javax.inject.Singleton

/** Local receiver policy. Neither invalid input nor cold receipt can initiate a connection. */
@Singleton
class IncomingPushProcessor @Inject constructor(
    private val transport: PushRegistrationAuthorizer,
    private val replies: NotificationDeliveryCoordinator,
    private val approvals: AndroidApprovalAttention,
) : PushIngress {
    override fun handle(content: ByteArray, decrypted: Boolean, instance: String) {
        val card = decodePushCard(content, decrypted)
        val hostId = card?.let { runCatching { transport.authorizedHost(instance) }.getOrNull() }
        if (card == null || hostId == null) {
            Telemetry.event("WebPush", "incomingRejected")
            return
        }
        when (card) {
            is WebPushCard.TurnReply -> replies.submit(card.replyNotification(NodePeerIdentity(hostId)))
            is WebPushCard.ApprovalNeeded -> approvals.submit(
                AttentionEvent.ApprovalNeeded(card.agentId, card.conversationId, card.requestId, card.toolName, hostId = hostId),
                card.agentName,
            )
        }
    }
}
