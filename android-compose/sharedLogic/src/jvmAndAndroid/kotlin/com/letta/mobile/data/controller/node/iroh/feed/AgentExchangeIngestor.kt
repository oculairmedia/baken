package com.letta.mobile.data.controller.node.iroh.feed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Correlates parent SendAgentMessage calls with their safe runtime receipts. */
internal class AgentExchangeIngestor(private val ledger: AgentExchangeLedger) {
    private val lock = Any()
    private val pending = LinkedHashMap<PendingKey, PendingCall>()

    fun observe(key: JournalKey, turn: String, payload: JsonObject): AgentExchangeSnapshot? = synchronized(lock) {
        when (payload.text("message_type")) {
            "tool_call_message" -> observeCall(key, turn, payload)
            "tool_return_message" -> observeReceipt(key, turn, payload)
            else -> null
        }
    }

    private fun observeCall(key: JournalKey, turn: String, payload: JsonObject): AgentExchangeSnapshot? {
        val call = payload["tool_call"] as? JsonObject
        val message = call?.takeIf { it.text("name") == "SendAgentMessage" }
            ?.text("arguments")
            ?.let(::parseObject)
            ?.text("message")
        val toolCallId = call?.text("tool_call_id")
        if (toolCallId != null && message != null) {
            pending[PendingKey(key, turn, toolCallId)] = PendingCall(message)
        }
        return null
    }

    private fun observeReceipt(key: JournalKey, turn: String, payload: JsonObject): AgentExchangeSnapshot? {
        val toolCallId = payload.text("tool_call_id")
        val pendingKey = toolCallId?.let { PendingKey(key, turn, it) }
        val call = pendingKey?.let(pending::get)
        val receipt = payload.text("tool_return")?.let(::parseObject)
        val observation = if (toolCallId != null && pendingKey != null && call != null && receipt != null) {
            receipt.toObservation(key, turn, toolCallId, call.message)
        } else {
            null
        }
        return observation?.let { ledger.observe(it).also { pending.remove(pendingKey) } }
    }

    private fun JsonObject.toObservation(
        key: JournalKey,
        turn: String,
        toolCallId: String,
        message: String,
    ): AgentExchangeObservation? {
        val clientMessageId = text("client_message_id")
        val recipient = text("agent_id")
        val destination = text("conversation_id")
        val senderAgent = text("sender_agent_id")
        val senderConversation = text("sender_conversation_id")
        val evidence = text("evidence")?.takeIf { it in SAFE_EVIDENCE }
        if (clientMessageId == null || recipient == null || destination == null || evidence == null) return null
        if (!hasExpectedSender(key, senderAgent, senderConversation)) return null
        val sender = AgentExchangeAddress(key.agentId.value, key.conversationId.value)
        val existing = ledger.snapshots().singleOrNull { snapshot ->
            snapshot.origin.chatTaskId == turn &&
                snapshot.origin.sender == sender &&
                snapshot.recipient.agentId == recipient &&
                snapshot.destination.conversationId == destination
        }
        return if (existing == null) {
            AgentExchangeObservation.Submit(
                id = "receipt:$turn:$toolCallId:$clientMessageId",
                exchangeId = "exchange:$turn:$recipient:$destination",
                roundId = "round:$turn:$toolCallId",
                origin = AgentExchangeOrigin(turn, sender),
                recipient = AgentExchangeAddress(recipient),
                destination = AgentExchangeDestination(destination, true),
                message = message,
                event = AgentExchangeEvent(1, "sent", evidence = evidence),
                clientMessageId = clientMessageId,
            )
        } else {
            AgentExchangeObservation.FollowUp(
                id = "receipt:$turn:$toolCallId:$clientMessageId",
                exchangeId = existing.exchangeId,
                roundId = "round:$turn:$toolCallId",
                destination = existing.destination,
                message = message,
                event = AgentExchangeEvent(1, "sent", evidence = evidence),
                clientMessageId = clientMessageId,
            )
        }
    }

    private fun JsonObject.hasExpectedSender(
        key: JournalKey,
        senderAgent: String?,
        senderConversation: String?,
    ): Boolean = text("status") == "spawned" &&
        senderAgent == key.agentId.value &&
        senderConversation == key.conversationId.value

    private fun parseObject(value: String): JsonObject? = runCatching {
        Json.parseToJsonElement(value) as? JsonObject
    }.getOrNull()

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private data class PendingKey(val key: JournalKey, val turn: String, val toolCallId: String)

    private companion object {
        val SAFE_EVIDENCE = setOf("local_child_started", "local_busy_receipt")
    }
    private data class PendingCall(val message: String)
}
