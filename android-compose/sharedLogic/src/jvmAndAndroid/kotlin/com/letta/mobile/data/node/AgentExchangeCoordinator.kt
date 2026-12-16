package com.letta.mobile.data.node

import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeAddress
import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeEvent
import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeIngestor
import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeLedger
import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeObservation
import com.letta.mobile.data.controller.node.iroh.feed.AgentExchangeSnapshot
import com.letta.mobile.data.controller.node.iroh.feed.FeedJournalStore
import com.letta.mobile.data.controller.node.iroh.feed.JournalKey
import com.letta.mobile.data.controller.node.iroh.feed.reply.SettledJournalReply
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Projects safe SendAgentMessage evidence and correlated public replies into the origin feed. */
internal class AgentExchangeCoordinator(
    private val journal: FeedJournalStore,
    stateDirectory: Path,
    scope: CoroutineScope,
) {
    private val ledger = AgentExchangeLedger(stateDirectory.resolve("agent-exchanges.jsonl"))
    private val ingestor = AgentExchangeIngestor(ledger)
    private val json = Json { encodeDefaults = true }
    private val streamListener = journal.listeners.addStreamListener(::onStreamDelta)
    private val replyListener = journal.listeners.addSettledReplyListener(::onSettledReply)

    init {
        scope.coroutineContext.job.invokeOnCompletion {
            streamListener.close()
            replyListener.close()
        }
    }

    private fun onStreamDelta(key: JournalKey, turn: String, payload: JsonObject) {
        val snapshot = ingestor.observe(key, turn, payload) ?: return
        journal.appendExchange(key, turn, json.encodeToJsonElement(AgentExchangeSnapshot.serializer(), snapshot).jsonObject)
    }

    private fun onSettledReply(key: JournalKey, reply: SettledJournalReply) {
        val clientMessageId = reply.clientMessageId ?: return
        val destination = AgentExchangeAddress(key.agentId.value, key.conversationId.value)
        val open = ledger.openRound(clientMessageId, destination) ?: return
        val snapshot = ledger.observe(
            AgentExchangeObservation.Reply(
                id = "reply:${open.exchangeId}:${open.roundId}:${reply.messageId.value}",
                exchangeId = open.exchangeId,
                roundId = open.roundId,
                sender = destination,
                messageValue = reply.fullText,
                event = AgentExchangeEvent(open.nextSequence, "replied", evidence = "feed_journal_public_final"),
                clientMessageId = clientMessageId,
            ),
        ) ?: return
        val origin = snapshot.origin
        val originKey = JournalKey(
            AgentId(origin.sender.agentId),
            ConversationId(checkNotNull(origin.sender.conversationId)),
        )
        journal.appendExchange(
            originKey,
            origin.chatTaskId,
            json.encodeToJsonElement(AgentExchangeSnapshot.serializer(), snapshot).jsonObject,
        )
    }
}
