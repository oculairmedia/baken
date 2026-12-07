package com.letta.mobile.data.push

import com.letta.mobile.data.node.carrier.NodePeerIdentity
import com.letta.mobile.data.channel.NotificationCandidateSource
import com.letta.mobile.data.push.wire.WebPushCard
import com.letta.mobile.data.serialization.LettaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.serialization.encodeToString

class PushCardDeliveryTest {
    @Test
    fun rejectsPlaintextUnsupportedAndMalformedCards() {
        assertNull(decodePushCard(encode(Reply), decrypted = false))
        assertNull(decodePushCard(encode(Reply.copy(v = 7)), decrypted = true))
        assertNull(decodePushCard(encode(Reply.copy(messageId = "")), decrypted = true))
        assertNull(decodePushCard("{".encodeToByteArray(), decrypted = true))
        assertNull(decodePushCard(byteArrayOf(-1), decrypted = true))
    }

    @Test
    fun replyKeepsTheCanonicalMessageIdentityForOtherDeliverySources() {
        val card = assertIs<WebPushCard.TurnReply>(decodePushCard(encode(Reply), decrypted = true))
        val candidate = card.replyNotification(hostId = NodePeerIdentity("verified-host"))
        assertEquals("verified-host", candidate.hostId)
        assertEquals("message-1", candidate.notificationIdentity)
        assertEquals("conversation", candidate.conversationId)
        assertEquals(NotificationCandidateSource.WebPush, candidate.source)
        assertEquals(true, candidate.isFinal)
    }

    private fun encode(card: WebPushCard) = LettaJson.wire.encodeToString(card).encodeToByteArray()

    private companion object {
        val Reply = WebPushCard.TurnReply(
            agentId = "agent",
            conversationId = "conversation",
            messageId = "message-1",
            runId = "run-1",
            preview = "Reply",
        )
    }
}
