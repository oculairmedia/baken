package com.letta.mobile.data.messaging

import com.letta.mobile.data.chat.projection.timelineEventToUiMessage
import com.letta.mobile.data.model.AssistantMessage
import com.letta.mobile.data.model.UserMessage
import com.letta.mobile.data.timeline.toTimelineEvent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class AgentMessageEnvelopeProjectionTest {
    private val text = """
        {"envelope":"a2a","from_agent_id":"claimed-sender","to_agent_id":"owner","lane":"inbox",
        "msg_id":"wire","content":"Please review"}
    """.trimIndent()

    @Test
    fun jsonMessageTextCannotAssertSenderIdentity() {
        val event = requireNotNull(UserMessage("input", JsonPrimitive(text), date = "2026-11-02T12:00:00Z").toTimelineEvent(0.0, "owner"))
        assertNull(requireNotNull(timelineEventToUiMessage(event, "owner")).agentMessageProvenance)
    }

    @Test
    fun inboundIdentityComesFromClientIdNotTheMessageText() {
        val event = requireNotNull(UserMessage(
            "input", JsonPrimitive(text), date = "2026-11-02T12:00:00Z", otid = "a2a:v1:wire:sender:owner",
        ).toTimelineEvent(0.0, "owner"))
        val provenance = requireNotNull(timelineEventToUiMessage(event, "owner")?.agentMessageProvenance)
        assertEquals("sender", provenance.fromAgentId)
        assertEquals("wire", provenance.msgId)
        assertFalse(provenance.forwardedFromInbox)
    }

    @Test
    fun assistantTextCannotClaimAnInboxForward() {
        val forward = text.replace("\"lane\":\"inbox\"", "\"forwarded_from_lane\":\"inbox\"")
        val event = requireNotNull(AssistantMessage("forward", JsonPrimitive(forward)).toTimelineEvent(0.0, "owner"))
        assertNull(requireNotNull(timelineEventToUiMessage(event, "owner")).agentMessageProvenance)
    }

    @Test
    fun storedTextPartsKeepTypedClientIdProvenance() {
        val stored = JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", "Please review") }))
        val event = requireNotNull(UserMessage(
            "input", stored, date = "2026-11-02T12:00:00Z", otid = "a2a:v1:wire:sender:owner",
        ).toTimelineEvent(0.0, "owner"))
        val projected = requireNotNull(timelineEventToUiMessage(event, "owner"))
        assertEquals("Please review", projected.content)
        assertEquals("sender", projected.agentMessageProvenance?.fromAgentId)
    }
}
