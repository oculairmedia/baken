package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.core.ffi.LocalPlacement
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TrackedRuntimeTurnControl
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class JoinedPlacementTest {
    private val self = "aa".repeat(32)
    private val other = "bb".repeat(32)
    private fun row(id: String, owner: String = self, recovering: Boolean = false) = LocalPlacement(
        id, id, owner, 1uL, owner, "active", null, if (owner == self) "active" else "not_holder", false, recovering,
    )

    @Test
    fun recoveryRollbackSiblingAndUnknown(): Unit = runBlocking {
        var starts = 0
        val registry = TurnLedgerRegistry()
        val writer = JoinedWriter("fake", { true }, { true }, { true }) { starts++; AutoCloseable {} }
        val session = JoinedSession(writer)
        session.bindPlacements(registry, self)
        session.onActive()
        session.observe(listOf(row("a", recovering = true)))
        assertFalse(writer.snapshot().childRunning)
        session.observe(listOf(row("a"), row("b")))
        val turns = TrackedRuntimeTurnControl(registry)
        turns.checkpoint(AgentId("a"))
        session.refreshPlacements { listOf(row("a"), row("b")) }
        session.tick()
        turns.checkpoint(AgentId("a"))
        session.refreshPlacements { listOf(row("a", other), row("b")) }
        session.tick()
        assertEquals(3, starts)
        session.observe(null)
        assertFalse(session.snapshot().placementKnown)
        assertTrue(writer.snapshot().childRunning)
        turns.checkpoint(AgentId("b"))
        session.refreshPlacements { listOf(row("a", other), row("b", other)) }
        session.tick()
        assertFalse(writer.snapshot().childRunning)
    }
}
