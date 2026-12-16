package com.letta.mobile.data.controller.node.iroh.feed

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentExchangeLedgerTest {
    @Test
    fun explicitRoundIdsPreserveOutOfOrderRepliesAndRejectDuplicates() {
        val ledger = AgentExchangeLedger()
        ledger.observe(submit("send-a", "ax-a", "ar-a", "task-a", "conv-a", "A"))
        ledger.observe(submit("send-b", "ax-b", "ar-b", "task-b", "conv-b", "B"))
        ledger.observe(reply("reply-b", "ax-b", "ar-b", "conv-b", "reply B"))
        ledger.observe(reply("reply-a", "ax-a", "ar-a", "conv-a", "reply A"))

        assertEquals(listOf("reply A", "reply B"), ledger.snapshots().map { it.rounds.single().reply?.message })
        assertNull(ledger.observe(reply("reply-a", "ax-a", "ar-a", "conv-a", "replacement")))
        assertEquals("reply A", ledger.snapshots().first().rounds.single().reply?.message)
    }

    @Test
    fun restartKeepsDestinationAndSameTaskFollowUpInOneExchange() {
        val dir = Files.createTempDirectory("agent-exchange")
        val file = dir.resolve("ledger.jsonl")
        AgentExchangeLedger(file).observe(submit("send-a", "ax-a", "ar-a-1", "task-a", "conv-a", "first"))

        val restarted = AgentExchangeLedger(file)
        restarted.observe(
            AgentExchangeObservation.FollowUp(
                id = "send-a-2",
                exchangeId = "ax-a",
                roundId = "ar-a-2",
                destination = AgentExchangeDestination("conv-a", true),
                message = "second",
                event = AgentExchangeEvent(1, "sent", evidence = "local_child_started"),
            ),
        )

        val snapshot = restarted.snapshots().single()
        assertEquals("conv-a", snapshot.destination.conversationId)
        assertEquals(listOf("ar-a-1", "ar-a-2"), snapshot.rounds.map { it.roundId })
    }

    @Test
    fun clientMessageLookupIsolatesConcurrentSameRecipientRoundsAndSurvivesReplay() {
        val file = Files.createTempDirectory("agent-exchange-client-id").resolve("ledger.jsonl")
        val ledger = AgentExchangeLedger(file)
        ledger.observe(submit("send-a", "ax-a", "ar-a", "task-a", "conv-a", "A", "client-a"))
        ledger.observe(submit("send-b", "ax-b", "ar-b", "task-b", "conv-b", "B", "client-b"))

        assertEquals("ax-a", ledger.openRound("client-a", AgentExchangeAddress("agent-recipient", "conv-a"))?.exchangeId)
        assertNull(ledger.openRound("client-a", AgentExchangeAddress("agent-recipient", "conv-b")))
        assertEquals("ax-b", AgentExchangeLedger(file).openRound("client-b", AgentExchangeAddress("agent-recipient", "conv-b"))?.exchangeId)
    }

    @Test
    fun mismatchedDestinationCannotAttachReply() {
        val ledger = AgentExchangeLedger()
        ledger.observe(submit("send-a", "ax-a", "ar-a", "task-a", "conv-a", "A"))

        assertNull(ledger.observe(reply("wrong", "ax-a", "ar-a", "conv-other", "not yours")))
        assertNull(ledger.snapshots().single().rounds.single().reply)
    }

    private fun submit(
        id: String,
        exchange: String,
        round: String,
        task: String,
        destination: String,
        message: String,
        clientMessageId: String? = null,
    ) =
        AgentExchangeObservation.Submit(
            id = id,
            exchangeId = exchange,
            roundId = round,
            origin = AgentExchangeOrigin(task, AgentExchangeAddress("agent-origin", "conv-origin")),
            recipient = AgentExchangeAddress("agent-recipient"),
            destination = AgentExchangeDestination(destination, true),
            message = message,
            event = AgentExchangeEvent(1, "sent", evidence = "local_child_started"),
            clientMessageId = clientMessageId,
        )

    private fun reply(id: String, exchange: String, round: String, conversation: String, message: String) =
        AgentExchangeObservation.Reply(
            id = id,
            exchangeId = exchange,
            roundId = round,
            sender = AgentExchangeAddress("agent-recipient", conversation),
            messageValue = message,
            event = AgentExchangeEvent(2, "replied", evidence = "feed_journal_public_final"),
        )
}
