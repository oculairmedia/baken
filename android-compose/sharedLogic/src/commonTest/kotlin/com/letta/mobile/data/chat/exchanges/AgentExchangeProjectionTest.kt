package com.letta.mobile.data.chat.exchanges

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AgentExchangeProjectionTest {
    @Test
    fun normativeReplayMapsSeparateTasksAndPreservesCompletedRoundFollowup() {
        val exchanges = fixtureExchanges().mapNotNull { it.toTimelineProjectionOrNull() }
        assertEquals(2, exchanges.size)
        val taskA = exchanges.single { it.originTaskId == "task-a" }
        val taskB = exchanges.single { it.originTaskId == "task-b" }
        assertEquals("conv-recipient-a", taskA.authorizedConversation?.value)
        assertEquals("conv-recipient-b", taskB.authorizedConversation?.value)
        assertEquals(listOf("ar-task-a-1", "ar-task-a-2"), taskA.rounds.map { it.roundId })
        assertEquals(
            listOf(
                "Task A: inspect the database schema.",
                "Task A follow-up: include every migration name.",
            ),
            taskA.rounds.map { it.outgoingMessage },
        )
        assertEquals("Schema has migration 001_init.", taskA.rounds[0].reply?.message)
        assertEquals(
            "Schema has migrations 001_init and 002_indexes.",
            taskA.rounds[1].reply?.message,
        )
        assertEquals(
            "Authentication uses short-lived bearer tokens.",
            taskB.rounds.single().reply?.message,
        )
    }

    @Test
    fun eachReplyStaysOnItsCorrelatedRound() {
        val taskA = fixtureExchanges()
            .first { it.exchangeId == "ax-task-a-recipient" }
            .toTimelineProjectionOrNull()
        assertNotNull(taskA)
        assertEquals(
            "Schema has migration 001_init.",
            taskA.rounds.single { it.roundId == "ar-task-a-1" }.reply?.message,
        )
        assertEquals(
            "Schema has migrations 001_init and 002_indexes.",
            taskA.rounds.single { it.roundId == "ar-task-a-2" }.reply?.message,
        )
    }

    @Test
    fun unauthorizedDestinationHasNoNavigationTarget() {
        val wire = fixtureExchanges().first().copy(
            destination = AgentExchangeDestinationWire("conv-recipient-a", authorized = false),
        )
        assertNull(wire.toTimelineProjectionOrNull()?.authorizedConversation)
    }

    @Test
    fun malformedRoundOrUncorrelatedReplyFailsClosed() {
        val base = fixtureExchanges().first()
        assertNull(base.copy(version = 2).toTimelineProjectionOrNull())
        assertNull(base.copy(rounds = base.rounds.map { it.copy(roundId = "") }).toTimelineProjectionOrNull())
        assertNull(
            base.copy(
                rounds = base.rounds.map {
                    it.copy(
                        reply = AgentExchangeReplyWire(
                            "public",
                            AgentExchangeAddressWire("wrong", "conv-recipient-a"),
                        ),
                    )
                },
            ).toTimelineProjectionOrNull(),
        )
        assertNull(
            base.copy(rounds = base.rounds.map { it.copy(events = it.events.reversed()) })
                .toTimelineProjectionOrNull(),
        )
    }

    @Test
    fun codecAcceptsAdditiveFieldsButRejectsInvalidJson() {
        val raw = """
            {"version":1,"exchange_id":"ax","origin":{"chat_task_id":"task",
            "sender":{"agent_id":"a","conversation_id":"c"}},"recipient":{"agent_id":"b"},
            "destination":{"conversation_id":"d","authorized":true},"state":"sent",
            "rounds":[{"round_id":"ar","outgoing":{"message":"hello"},"state":"sent"}],
            "future":"ignored"}
        """.trimIndent()
        assertNotNull(AgentExchangeWireCodec.decodeOrNull(raw))
        assertNull(AgentExchangeWireCodec.decodeOrNull("not json"))
    }

    private fun fixtureExchanges(): List<AgentExchangeWire> = listOf(taskAExchange(), taskBExchange())

    private fun taskAExchange(): AgentExchangeWire = exchange(
        exchangeId = "ax-task-a-recipient",
        taskId = "task-a",
        conversationId = "conv-recipient-a",
        rounds = listOf(
            repliedRound(
                id = "ar-task-a-1",
                conversationId = "conv-recipient-a",
                outgoing = "Task A: inspect the database schema.",
                reply = "Schema has migration 001_init.",
                events = listOf(
                    event(1, AgentExchangeStateWire.Queued, "local_busy_receipt"),
                    event(2, AgentExchangeStateWire.Received, "runtime_input_accepted"),
                    event(3, AgentExchangeStateWire.Replied, "feed_journal_public_final"),
                ),
            ),
            repliedRound(
                id = "ar-task-a-2",
                conversationId = "conv-recipient-a",
                outgoing = "Task A follow-up: include every migration name.",
                reply = "Schema has migrations 001_init and 002_indexes.",
                events = listOf(
                    event(1, AgentExchangeStateWire.Sent, "local_child_started"),
                    event(2, AgentExchangeStateWire.Working, "runtime_turn_started"),
                    event(3, AgentExchangeStateWire.Replied, "feed_journal_public_final"),
                ),
            ),
        ),
    )

    private fun taskBExchange(): AgentExchangeWire = exchange(
        exchangeId = "ax-task-b-recipient",
        taskId = "task-b",
        conversationId = "conv-recipient-b",
        rounds = listOf(
            repliedRound(
                id = "ar-task-b-1",
                conversationId = "conv-recipient-b",
                outgoing = "Task B: inspect the authentication flow.",
                reply = "Authentication uses short-lived bearer tokens.",
                events = listOf(
                    event(1, AgentExchangeStateWire.Sent, "local_child_started"),
                    event(2, AgentExchangeStateWire.Replied, "feed_journal_public_final"),
                ),
            ),
        ),
    )

    private fun exchange(
        exchangeId: String,
        taskId: String,
        conversationId: String,
        rounds: List<AgentExchangeRoundWire>,
    ): AgentExchangeWire = AgentExchangeWire(
        version = 1,
        exchangeId = exchangeId,
        origin = AgentExchangeOriginWire(
            taskId,
            AgentExchangeAddressWire("agent-origin", "conv-origin"),
        ),
        recipient = AgentExchangeRecipientWire("agent-recipient"),
        destination = AgentExchangeDestinationWire(conversationId, authorized = true),
        state = AgentExchangeStateWire.Replied,
        rounds = rounds,
    )

    private fun repliedRound(
        id: String,
        conversationId: String,
        outgoing: String,
        reply: String,
        events: List<AgentExchangeEventWire>,
    ): AgentExchangeRoundWire = AgentExchangeRoundWire(
        id,
        AgentExchangeOutgoingWire(outgoing),
        AgentExchangeStateWire.Replied,
        events = events,
        reply = AgentExchangeReplyWire(
            reply,
            AgentExchangeAddressWire("agent-recipient", conversationId),
        ),
    )

    private fun event(
        sequence: Long,
        state: AgentExchangeStateWire,
        evidence: String,
    ): AgentExchangeEventWire = AgentExchangeEventWire(sequence, state, evidence = evidence)
}
