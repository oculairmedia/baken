package com.letta.mobile.data.node

import com.letta.mobile.data.chat.exchanges.AgentExchangeWireCodec
import com.letta.mobile.data.controller.node.iroh.feed.FeedJournalStore
import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class AgentExchangeCoordinatorTest {
    @Test
    fun parentReceiptPublishesExchangeAndDestinationReplyUpdatesOrigin() {
        val root = Files.createTempDirectory("agent-exchange-coordinator")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val journal = FeedJournalStore(root.resolve("feed"))
            AgentExchangeCoordinator(journal, root.resolve("feed"), scope)
            val origin = JournalKey(AgentId("agent-origin"), ConversationId("conv-origin"))
            val destination = JournalKey(AgentId("agent-recipient"), ConversationId("conv-destination"))
            val turn = "task-origin"

            journal.openTurn(origin.agentId, origin.conversationId, turn).apply {
                append(toolCall("call-1", "hello").toString())
                append(toolReturn("call-1", "client-1").toString())
            }

            assertEquals("sent", exchangePayload(journal, origin).getValue("state").toString().trim('"'))

            val reply = "public reply ".repeat(200)
            journal.openServerStartedTurn(destination.agentId, destination.conversationId, "destination-turn", "client-1").apply {
                append(assistant(reply).toString())
                close(terminalObserved = true)
            }

            val exchange = exchangePayload(journal, origin)
            assertEquals(1, exchange.getValue("version").toString().toInt())
            val decoded = assertNotNull(AgentExchangeWireCodec.decodeOrNull(exchange.toString()))
            assertEquals(reply, decoded.rounds.single().reply?.message)
        } finally {
            scope.cancel()
            root.toFile().deleteRecursively()
        }
    }

    private fun exchangePayload(journal: FeedJournalStore, key: JournalKey) =
        journal.page(key, from = null, limit = 100).entries.last { it.kind == ConversationFeedWire.KIND_AGENT_EXCHANGE_V1 }.payload!!

    private fun toolCall(id: String, message: String) = buildJsonObject {
        put("message_type", "tool_call_message")
        put("tool_call", buildJsonObject {
            put("name", "SendAgentMessage")
            put("tool_call_id", id)
            put("arguments", "{\"message\":\"$message\",\"agent_id\":\"agent-recipient\"}")
        })
    }

    private fun toolReturn(id: String, clientMessageId: String) = buildJsonObject {
        put("message_type", "tool_return_message")
        put("tool_call_id", id)
        put(
            "tool_return",
            "{\"status\":\"spawned\",\"client_message_id\":\"$clientMessageId\",\"agent_id\":\"agent-recipient\"," +
                "\"conversation_id\":\"conv-destination\",\"sender_agent_id\":\"agent-origin\"," +
                "\"sender_conversation_id\":\"conv-origin\",\"evidence\":\"local_child_started\"}",
        )
    }

    private fun assistant(text: String) = buildJsonObject {
        put("message_type", "assistant_message")
        put("id", "message-reply")
        put("content", text)
    }
}
