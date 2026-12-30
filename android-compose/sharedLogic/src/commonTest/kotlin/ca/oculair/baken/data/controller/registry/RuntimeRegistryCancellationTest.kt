package ca.oculair.baken.data.controller.registry

import ca.oculair.baken.data.controller.CanonicalRuntime
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.runtime.ConversationId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

/** A registry call that is cancelled stays cancelled; any other failure is wrapped with what was attempted. */
class RuntimeRegistryCancellationTest {
    private val agent = AgentId("agent-1")
    private val conversation = ConversationId("conv-1")

    private fun coordinator(failure: Exception) =
        RuntimeRegistryCoordinator(FakeAppServerControllerForRecovery(), FailingRegistry(failure))

    @Test
    fun cancellationPassesThroughEveryRegistryCall() = runTest {
        val cancelled = CancellationException("stop")
        val coordinator = coordinator(cancelled)

        assertEquals("stop", assertFailsWith<CancellationException> { coordinator.recover() }.message)
        assertEquals("stop", assertFailsWith<CancellationException> { coordinator.ensureRecord(agent, conversation) }.message)
        assertEquals("stop", assertFailsWith<CancellationException> { coordinator.removeRecord("record-1") }.message)
    }

    @Test
    fun otherFailuresNameTheAttemptAndKeepTheCause() = runTest {
        val broken = IllegalStateException("disk full")
        val coordinator = coordinator(broken)

        val list = assertFailsWith<Exception> { coordinator.recover() }
        assertEquals("Failed to load runtime records from registry", list.message)
        assertEquals(broken.message, list.cause?.message)
        assertEquals(
            "Failed to find runtime record for $agent/$conversation",
            assertFailsWith<Exception> { coordinator.ensureRecord(agent, conversation) }.message,
        )
        assertEquals(
            "Failed to remove runtime record record-1",
            assertFailsWith<Exception> { coordinator.removeRecord("record-1") }.message,
        )
    }

    private class FailingRegistry(private val failure: Exception) : RuntimeRegistry {
        override suspend fun save(record: RuntimeRecord): Unit = throw failure

        override suspend fun load(id: String): RuntimeRecord? = throw failure

        override suspend fun list(): List<RuntimeRecord> = throw failure

        override suspend fun remove(id: String): Unit = throw failure

        override suspend fun markStarted(
            id: String,
            canonicalRuntime: CanonicalRuntime,
            lastStartedAt: kotlin.time.Instant,
        ): Unit = throw failure

        override suspend fun findByAgentAndConversation(agentId: AgentId, conversationId: ConversationId): RuntimeRecord? =
            throw failure
    }
}
