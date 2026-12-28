package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TrackedRuntimeTurnControl
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking

class JoinedCheckpointTest {
    @Test
    fun idleLedgerDoesNotProveAnAutonomousChildStopped(): Unit = runBlocking {
        val registry = TurnLedgerRegistry()
        val turns = TrackedRuntimeTurnControl(registry)
        val agent = AgentId("agent-joined")
        val marker = Files.createTempFile("joined", "marker")
        var blocked = true
        val writer = JoinedWriter("synthetic", { true }, { true }, { true }) {
            AutoCloseable {
                check(!blocked)
                Files.writeString(marker, "last write")
            }
        }
        try {
            val session = JoinedSession(writer)
            session.bind(registry)
            session.onActive()
            session.start { true }
            session.onClose()
            assertTrue(turns.quiesce(agent, Duration.ZERO))
            assertFails { turns.checkpoint(agent) }
            blocked = false
            turns.checkpoint(agent)
            assertEquals("last write", Files.readString(marker))
            assertFails { session.onActive() }
            assertFails { session.start { true } }
        } finally {
            Files.deleteIfExists(marker)
        }
    }
}
