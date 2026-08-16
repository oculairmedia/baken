package com.letta.mobile.data.messaging

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentMessageProvenanceProjectionTest {

    // ---- Inbound ----------------------------------------------------

    @Test
    fun `projectInbound builds provenance from a2a-encoded clientMessageId`() {
        assertEquals(
            AgentMessageProvenance(
                direction = AgentMessageDirection.INBOUND,
                fromAgentId = FROM_AGENT,
                toAgentId = TO_AGENT,
                msgId = MESSAGE_ID,
                deliveryState = AgentMessageDeliveryState.RECEIVER_CONFIRMED,
            ),
            projectInbound(TO_AGENT),
        )
    }

    @Test
    fun `projectInbound falls back to the decoded toAgentId when ownAgentId is unknown`() {
        assertEquals(TO_AGENT, projectInbound(ownAgentId = null)?.toAgentId)
    }

    @Test
    fun `projectInbound returns null for an ordinary human-sent message`() {
        // NO CONTENT HEURISTICS: a plain otid/UUID clientMessageId (the
        // normal shape for a human-typed message) must never be treated as
        // agent provenance, no matter what.
        assertNull(
            AgentMessageProvenanceProjection.projectInbound(
                clientMessageId = "3f9a9e2e-1b3e-4b3e-9c3e-1b3e4b3e9c3e",
                ownAgentId = TO_AGENT,
            ),
        )
    }

    @Test
    fun `projectInbound returns null when clientMessageId is null`() {
        assertNull(AgentMessageProvenanceProjection.projectInbound(null, TO_AGENT))
    }

    // ---- Outbound -----------------------------------------------------

    @Test
    fun `projectOutbound returns null for a tool call that is not agent_message_send`() {
        assertNull(projectOutbound(toolName = "some_other_tool"))
    }

    @Test
    fun `projectOutbound returns null when fromAgentId is unknown`() {
        assertNull(projectOutbound(fromAgentId = null))
    }

    @Test
    fun `projectOutbound returns null when the 'to' argument is missing`() {
        assertNull(projectOutbound(argumentsJson = """{"body":"hi"}"""))
    }

    @Test
    fun `projectOutbound is PENDING while the tool call has no result yet`() {
        assertOutbound(AgentMessageDeliveryState.PENDING)
    }

    @Test
    fun `projectOutbound is SENT when transport accepted but application delivery unconfirmed`() {
        assertOutbound(
            expectedState = AgentMessageDeliveryState.SENT,
            resultJson = successfulResult(accepted = true),
            expectedMsgId = MESSAGE_ID,
        )
    }

    @Test
    fun `projectOutbound is RECEIVER_CONFIRMED when delivered=true`() {
        assertOutbound(
            expectedState = AgentMessageDeliveryState.RECEIVER_CONFIRMED,
            resultJson = successfulResult(delivered = true),
            expectedMsgId = MESSAGE_ID,
        )
    }

    @Test
    fun `projectOutbound is FAILED with the tool's typed error text on isError`() {
        val error = "agent_message_send: target '$TO_AGENT' is unaddressable: no_address"
        val provenance = assertOutbound(
            expectedState = AgentMessageDeliveryState.FAILED,
            resultJson = error,
            isError = true,
        )
        assertEquals(error, provenance.failureReason)
    }

    private fun projectInbound(ownAgentId: String?): AgentMessageProvenance? {
        val clientMessageId = AgentMessageClientId.encode(MESSAGE_ID, FROM_AGENT, TO_AGENT)
        return AgentMessageProvenanceProjection.projectInbound(clientMessageId, ownAgentId)
    }

    private fun projectOutbound(
        toolName: String? = TOOL_NAME,
        argumentsJson: String? = VALID_ARGUMENTS,
        resultJson: String? = null,
        isError: Boolean = false,
        fromAgentId: String? = FROM_AGENT,
    ) = AgentMessageProvenanceProjection.projectOutbound(
        toolName = toolName,
        argumentsJson = argumentsJson,
        resultJson = resultJson,
        isError = isError,
        fromAgentId = fromAgentId,
    )

    private fun assertOutbound(
        expectedState: AgentMessageDeliveryState,
        resultJson: String? = null,
        expectedMsgId: String = "",
        isError: Boolean = false,
    ): AgentMessageProvenance {
        val provenance = requireNotNull(projectOutbound(resultJson = resultJson, isError = isError))
        assertEquals(AgentMessageDirection.OUTBOUND, provenance.direction)
        assertEquals(FROM_AGENT, provenance.fromAgentId)
        assertEquals(TO_AGENT, provenance.toAgentId)
        assertEquals(expectedMsgId, provenance.msgId)
        assertEquals(expectedState, provenance.deliveryState)
        return provenance
    }

    private fun successfulResult(accepted: Boolean = false, delivered: Boolean = false) =
        """{"ok":true,"accepted":$accepted,"delivered":$delivered,"msgId":"$MESSAGE_ID","to":"$TO_AGENT"}"""

    private companion object {
        const val TOOL_NAME = "agent_message_send"
        const val MESSAGE_ID = "msg-1"
        const val FROM_AGENT = "agent-a"
        const val TO_AGENT = "agent-b"
        const val VALID_ARGUMENTS = """{"to":"agent-b","body":"hi"}"""
    }
}
