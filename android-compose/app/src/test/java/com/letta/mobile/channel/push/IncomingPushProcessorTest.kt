package com.letta.mobile.channel.push

import com.letta.mobile.channel.AndroidApprovalAttention
import com.letta.mobile.channel.IncomingPushProcessor
import com.letta.mobile.channel.NotificationDeliveryCoordinator
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.channel.NotificationDeliveryDecision
import com.letta.mobile.data.notify.AttentionEvent
import com.letta.mobile.data.push.PushRegistrationAuthorizer
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.serialization.LettaJson
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import kotlinx.serialization.encodeToString

class IncomingPushProcessorTest {
    private val transport = mockk<PushRegistrationAuthorizer>()
    private val replies = mockk<NotificationDeliveryCoordinator>(relaxed = true)
    private val approvals = mockk<AndroidApprovalAttention>(relaxed = true)
    private val processor = IncomingPushProcessor(transport, replies, approvals)

    @Test
    fun dropsPlaintextAndUnregisteredInstances() {
        every { transport.accepts("stale") } returns false
        val reply = encode(WebPushCard.TurnReply(
            agentId = "agent", conversationId = "conversation", messageId = "message", preview = "Reply",
        ))
        processor.handle(reply, decrypted = false, instance = "stale")
        processor.handle(reply, decrypted = true, instance = "stale")
        verify(exactly = 0) { replies.submit(any()) }
        verify(exactly = 0) { approvals.submit(any(), any()) }
        verify(exactly = 1) { transport.accepts("stale") }
    }

    @Test
    fun forwardsOnlyAuthorizedCardsThroughTheExistingDeliveryOwners() {
        every { transport.accepts("current") } returns true
        every { replies.submit(any()) } returns NotificationDeliveryDecision.Published("message")
        val reply = WebPushCard.TurnReply(
            agentId = "agent", conversationId = "conversation", messageId = "message", preview = "Reply",
        )
        val approval = WebPushCard.ApprovalNeeded(
            agentId = "agent", conversationId = "conversation", requestId = "request", toolName = "tool",
        )
        processor.handle(encode(reply), decrypted = true, instance = "current")
        processor.handle(encode(approval), decrypted = true, instance = "current")
        verify(exactly = 1) {
            replies.submit(match { it.source == NotificationCandidateSource.WebPush && it.notificationIdentity == "message" })
        }
        verify(exactly = 1) {
            approvals.submit(AttentionEvent.ApprovalNeeded("agent", "conversation", "request", "tool"), null)
        }
    }

    private fun encode(card: WebPushCard) = LettaJson.wire.encodeToString(card).encodeToByteArray()
}
