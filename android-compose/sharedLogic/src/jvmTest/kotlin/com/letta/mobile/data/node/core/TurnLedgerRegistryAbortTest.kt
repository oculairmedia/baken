package com.letta.mobile.data.node.core

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class TurnLedgerRegistryAbortTest {
    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("conv-1")

    @Test
    fun `a throwing ledger does not stop the others from aborting`() = runTest {
        val registry = TurnLedgerRegistry()
        val failing = Ledger(agent, conversation) { throw IOException("socket closed") }
        val working = Ledger(agent, conversation) { true }
        registry.install(failing)
        registry.install(working)

        assertTrue(registry.abort(agent, conversation))
        assertEquals(1, failing.calls)
        assertEquals(1, working.calls)
    }

    @Test
    fun `every ledger failing is an unconfirmed abort, not an exception`() = runTest {
        val registry = TurnLedgerRegistry()
        registry.install(Ledger(agent, conversation) { throw IOException("socket closed") })
        registry.install(Ledger(agent, conversation) { false })

        assertFalse(registry.abort(agent, conversation))
    }

    private class Ledger(
        private val agent: AgentId,
        private val conversation: ConversationId,
        private val answer: () -> Boolean,
    ) : AppServerTurnLedger {
        var calls = 0

        override fun inFlight(agent: AgentId): Set<ConversationId> =
            if (agent == this.agent) setOf(conversation) else emptySet()

        override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
            calls += 1
            return answer()
        }
    }
}
