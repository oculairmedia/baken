package ca.oculair.baken.channel

import ca.oculair.baken.data.model.HostId
import ca.oculair.baken.data.push.PushRegistrationAuthorizer
import ca.oculair.baken.data.notify.AttentionEvent
import ca.oculair.baken.data.push.PushIngress
import ca.oculair.baken.data.push.decodePushCard
import ca.oculair.baken.data.push.replyNotification
import ca.oculair.baken.data.push.wire.WebPushCard
import ca.oculair.baken.util.Telemetry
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
            is WebPushCard.TurnReply -> replies.submit(card.replyNotification(HostId(hostId)))
            is WebPushCard.ApprovalNeeded -> approvals.submit(
                AttentionEvent.ApprovalNeeded(card.agentId, card.conversationId, card.requestId, card.toolName, hostId = hostId),
                card.agentName,
            )
        }
    }
}
