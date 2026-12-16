package com.letta.mobile.data.feed.client

import com.letta.mobile.data.feed.wire.ConversationFeedWire
import com.letta.mobile.data.feed.wire.FeedDelta
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FeedAgentExchangeBindingTest {
    @Test
    fun filtersMismatchedOriginScope() {
        val projector = projector()
        projector.apply(entry(exchange("other", "conv-origin", "reply")))
        assertTrue(projector.exchanges().isEmpty())
    }

    @Test
    fun snapshotResetRemovesPriorExchanges() {
        val projector = projector()
        projector.apply(entry(exchange("agent-origin", "conv-origin", "first"), seq = 1))
        projector.reset()
        projector.apply(entry(exchange("agent-origin", "conv-origin", "second", id = "ax-2"), seq = 2))
        assertEquals(listOf("ax-2"), projector.exchanges().map { it.exchangeId })
    }

    @Test
    fun duplicateCompletedExchangeIsIdempotent() {
        val projector = projector()
        val completed = entry(exchange("agent-origin", "conv-origin", "reply"))
        projector.apply(completed)
        projector.apply(completed)
        assertEquals(1, projector.exchanges().size)
        assertEquals("reply", projector.exchanges().single().rounds.single().reply?.message)
    }

    @Test
    fun completedRoundSurvivesStalePendingAndConflictingReplyBeforeFollowUp() {
        val projector = projector()
        projector.apply(entry(exchange("agent-origin", "conv-origin", "original"), seq = 1))
        projector.apply(entry(exchangeWithRounds(firstReply = null), seq = 2))
        projector.apply(entry(exchangeWithRounds(firstReply = "conflict", secondReply = "follow-up"), seq = 3))

        val rounds = projector.exchanges().single().rounds
        assertEquals(listOf("round-1", "round-2"), rounds.map { it.roundId })
        assertEquals("original", rounds[0].reply?.message)
        assertEquals("follow-up", rounds[1].reply?.message)
    }

    private fun projector() = FeedRowProjector(AgentId("agent-origin"), ConversationId("conv-origin"))

    private fun entry(payload: JsonObject, seq: Long = 1) = FeedDelta(
        epoch = 1,
        seq = seq,
        kind = ConversationFeedWire.KIND_AGENT_EXCHANGE_V1,
        turn = "turn-origin",
        payload = payload,
    )

    private fun exchange(agent: String, conversation: String, reply: String, id: String = "ax-1"): JsonObject =
        Json.parseToJsonElement(
            """
            {"version":1,"exchange_id":"$id","origin":{"chat_task_id":"task",
            "sender":{"agent_id":"$agent","conversation_id":"$conversation"}},
            "recipient":{"agent_id":"recipient"},"destination":{"conversation_id":"conv-recipient",
            "authorized":true},"state":"replied","rounds":[{"round_id":"round-1",
            "outgoing":{"message":"work"},"state":"replied","events":[{"sequence":1,
            "state":"sent","evidence":"local_child_started"},{"sequence":2,"state":"replied",
            "evidence":"feed_journal_public_final"}],"reply":{"message":"$reply",
            "sender":{"agent_id":"recipient","conversation_id":"conv-recipient"}}}]}
            """.trimIndent(),
        ) as JsonObject

    private fun exchangeWithRounds(firstReply: String?, secondReply: String? = null): JsonObject {
        fun round(id: String, outgoing: String, reply: String?): String {
            val state = if (reply == null) "working" else "replied"
            val events = if (reply == null) {
                """[{"sequence":1,"state":"sent","evidence":"local_child_started"}]"""
            } else {
                """
                [{"sequence":1,"state":"sent","evidence":"local_child_started"},
                {"sequence":2,"state":"replied","evidence":"feed_journal_public_final"}]
                """.trimIndent()
            }
            val replyField = reply?.let {
                ""","reply":{"message":"$it","sender":{"agent_id":"recipient","conversation_id":"conv-recipient"}}"""
            }.orEmpty()
            return """
                {"round_id":"$id","outgoing":{"message":"$outgoing"},"state":"$state",
                "events":$events$replyField}
            """.trimIndent()
        }
        val rounds = listOfNotNull(
            round("round-1", "work", firstReply),
            secondReply?.let { round("round-2", "more work", it) },
        ).joinToString(",")
        return Json.parseToJsonElement(
            """
            {"version":1,"exchange_id":"ax-1","origin":{"chat_task_id":"task",
            "sender":{"agent_id":"agent-origin","conversation_id":"conv-origin"}},
            "recipient":{"agent_id":"recipient"},"destination":{"conversation_id":"conv-recipient",
            "authorized":true},"state":"${if (secondReply == null) "working" else "replied"}",
            "rounds":[$rounds]}
            """.trimIndent(),
        ) as JsonObject
    }
}
