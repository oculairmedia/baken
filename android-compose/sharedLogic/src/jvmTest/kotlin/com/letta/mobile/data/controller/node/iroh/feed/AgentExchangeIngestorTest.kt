package com.letta.mobile.data.controller.node.iroh.feed

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentExchangeIngestorTest {
    private val key = JournalKey(AgentId("agent-origin"), ConversationId("conv-origin"))

    @Test
    fun ingestsExactOutgoingMessageAndIgnoresDuplicateReceipt() {
        val ledger = AgentExchangeLedger()
        val ingestor = AgentExchangeIngestor(ledger)
        ingestor.observe(key, "task-a", call("tool-a", "exact public message"))

        val first = ingestor.observe(key, "task-a", receipt("tool-a", "client-a", "conv-a"))
        assertEquals("task-a", first?.origin?.chatTaskId)
        assertEquals("exact public message", first?.rounds?.single()?.outgoing?.message)
        assertEquals("conv-a", first?.destination?.conversationId)
        assertNull(ingestor.observe(key, "task-a", receipt("tool-a", "client-a", "conv-a")))
        assertEquals(1, ledger.snapshots().size)
    }

    @Test
    fun concurrentReceiptsStayIsolatedByParentTaskAndDestination() {
        val ledger = AgentExchangeLedger()
        val ingestor = AgentExchangeIngestor(ledger)
        ingestor.observe(key, "task-a", call("shared-call", "A"))
        ingestor.observe(key, "task-b", call("shared-call", "B"))

        ingestor.observe(key, "task-b", receipt("shared-call", "client-b", "conv-b"))
        ingestor.observe(key, "task-a", receipt("shared-call", "client-a", "conv-a"))

        val snapshots = ledger.snapshots().associateBy { it.origin.chatTaskId }
        assertEquals("A", snapshots.getValue("task-a").rounds.single().outgoing.message)
        assertEquals("conv-a", snapshots.getValue("task-a").destination.conversationId)
        assertEquals("B", snapshots.getValue("task-b").rounds.single().outgoing.message)
        assertEquals("conv-b", snapshots.getValue("task-b").destination.conversationId)
    }

    @Test
    fun sameParentAndRecipientAddsFollowUpRound() {
        val ledger = AgentExchangeLedger()
        val ingestor = AgentExchangeIngestor(ledger)
        ingestor.observe(key, "task-a", call("tool-a", "first"))
        ingestor.observe(key, "task-a", receipt("tool-a", "client-a", "conv-a"))
        ingestor.observe(key, "task-a", call("tool-b", "second"))

        val updated = ingestor.observe(key, "task-a", receipt("tool-b", "client-b", "conv-a"))

        assertEquals(1, ledger.snapshots().size)
        assertEquals(listOf("first", "second"), updated?.rounds?.map { it.outgoing.message })
    }

    @Test
    fun queuedReceiptDoesNotCreateSentRound() {
        val ledger = AgentExchangeLedger()
        val ingestor = AgentExchangeIngestor(ledger)
        ingestor.observe(key, "task-a", call("tool-a", "message"))

        assertNull(
            ingestor.observe(
                key,
                "task-a",
                receipt("tool-a", "client-a", "conv-a", status = "queued", evidence = "local_busy_receipt"),
            ),
        )
        assertEquals(emptyList(), ledger.snapshots())
    }

    @Test
    fun rejectsReceiptWithoutAuthorizedCorrelationFields() {
        val ledger = AgentExchangeLedger()
        val ingestor = AgentExchangeIngestor(ledger)
        ingestor.observe(key, "task-a", call("tool-a", "message"))

        assertNull(ingestor.observe(key, "task-a", receipt("tool-a", "", "conv-a")))
        assertNull(ingestor.observe(key, "task-a", receipt("tool-a", "client-a", "")))
        assertNull(ingestor.observe(key, "task-a", receipt("tool-a", "client-a", "conv-a", senderAgent = "other")))
        assertEquals(emptyList(), ledger.snapshots())
    }

    private fun call(toolCallId: String, message: String) = buildJsonObject {
        put("message_type", "tool_call_message")
        put("tool_call", buildJsonObject {
            put("tool_call_id", toolCallId)
            put("name", "SendAgentMessage")
            put(
                "arguments",
                "{\"message\":${jsonString(message)},\"agent_id\":\"agent-recipient\",\"conversation_id\":\"conv-requested\"}",
            )
        })
    }

    private fun receipt(
        toolCallId: String,
        clientMessageId: String,
        destination: String,
        senderAgent: String = "agent-origin",
        status: String = "spawned",
        evidence: String = "local_child_started",
    ) = buildJsonObject {
        put("message_type", "tool_return_message")
        put("tool_call_id", toolCallId)
        put(
            "tool_return",
            receiptJson(status, clientMessageId, destination, senderAgent, evidence),
        )
    }

    private fun receiptJson(
        status: String,
        clientMessageId: String,
        destination: String,
        senderAgent: String,
        evidence: String,
    ): String = buildString {
        append("{\"status\":${jsonString(status)}")
        append(",\"client_message_id\":${jsonString(clientMessageId)}")
        append(",\"agent_id\":\"agent-recipient\"")
        append(",\"conversation_id\":${jsonString(destination)}")
        append(",\"sender_agent_id\":${jsonString(senderAgent)}")
        append(",\"sender_conversation_id\":\"conv-origin\"")
        append(",\"evidence\":${jsonString(evidence)}}")
    }

    private fun jsonString(value: String): String = Json.encodeToString(value)
}
