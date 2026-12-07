package com.letta.mobile.data.push.wire

import com.letta.mobile.data.serialization.LettaJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebPushWireTest {
    @Test
    fun cardVersionAndDiscriminatorAreExplicitOnTheWire() {
        val card = WebPushCard.ApprovalNeeded(agentId = "assistant", conversationId = "conversation", requestId = "request")
        val json = LettaJson.adminRpc.encodeToString(WebPushCard.serializer(), card)
        assertTrue(json.contains("\"type\":\"approval_needed\""))
        assertTrue(json.contains("\"v\":1"))
        assertEquals(card, LettaJson.adminRpc.decodeFromString(WebPushCard.serializer(), json))
        assertFalse(card.toString().contains("conversation"))
    }

    @Test
    fun previewCountsUtf8BytesAndKeepsSurrogatePairsTogether() {
        assertEquals("A👋…", WebPushCardBudget.fitPreview("A👋Z€xyz", 8))
        assertEquals("…", WebPushCardBudget.fitPreview("👋", 3))
        assertEquals("", WebPushCardBudget.fitPreview("👋", 1))
        assertEquals("A👋", WebPushCardBudget.fitPreview("A👋", 5))
    }
}
