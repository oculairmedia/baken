package ca.oculair.baken.data.node.joinwriter

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.core.TrackedRuntimeTurnControl
import ca.oculair.baken.data.node.core.TurnLedgerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking

class JoinedMoveFenceTest {
    @Test
    fun refuseBusySiblingAndRestartAfterCommitOrAbort(): Unit = runBlocking {
        val registry = TurnLedgerRegistry()
        val control = TrackedRuntimeTurnControl(registry)
        val agent = AgentId("agent-a")
        val sibling = AgentId("agent-b")
        var busy = true
        var launches = 0
        var stops = 0
        val session = JoinedSession(JoinedWriter("test", { true }, { true }, { true }) {
            launches++
            AutoCloseable { stops++ }
        })
        session.bind(registry, { setOf(agent, sibling) }) { it == sibling && busy }
        session.onActive()
        session.start { true }
        assertFalse(control.quiesce(agent, Duration.ZERO))
        assertFails { control.checkpoint(agent) }
        assertEquals(0, stops)
        busy = false
        for (remaining in listOf(setOf(agent, sibling), setOf(sibling))) {
            assertTrue(control.quiesce(agent, Duration.ZERO))
            control.checkpoint(agent)
            assertTrue(registry.paused())
            assertFails { session.start { true } }
            session.resolved(agent) { remaining.isNotEmpty() }
            assertFalse(registry.paused())
        }
        assertEquals(3, launches)
        assertEquals(2, stops)
    }
}
