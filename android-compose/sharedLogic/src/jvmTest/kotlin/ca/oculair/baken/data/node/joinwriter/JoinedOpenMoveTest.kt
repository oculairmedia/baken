package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JoinedOpenMoveTest {
    @Test
    fun openMoveBlocksNewChildButKeepsExistingWriter(): Unit {
        val self = "aa".repeat(32)
        val moving = LocalPlacement("a", "a", self, 1uL, self, "active", null, "active", true, false)
        val settled = moving.copy(moveInProgress = false)
        JoinedSession(JoinedWriter("fake", { true }, { true }, { true }) { AutoCloseable {} }).use { session ->
            session.bindPlacements(TurnLedgerRegistry(), self)
            session.onActive()
            session.observe(listOf(moving))
            assertEquals(setOf(AgentId("a")), session.heldAgents)
            assertFalse(session.snapshot().childRunning)
            session.observe(listOf(settled))
            assertTrue(session.snapshot().childRunning)
            session.observe(listOf(moving))
            assertTrue(session.snapshot().childRunning)
        }
    }
}
