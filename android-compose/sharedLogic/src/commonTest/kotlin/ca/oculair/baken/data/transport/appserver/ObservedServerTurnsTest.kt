package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.transport.appserver.observation.ObservedServerTurns
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ObservedServerTurnsTest {
    private val turns = ObservedServerTurns()
    private var scope = AppServerRuntimeScope("a", "default")
    private var seq = 0
    private val current get() = (turns.running.value[scope] as? ServerTurnState.Running)?.id?.value

    private fun frame(turn: String?, kind: String = "stream_delta", run: String = "r", generation: Long = 0) {
        val field = turn?.let { ""","turn_id":"$it"""" }.orEmpty()
        val fields = when (kind) {
            "update_loop_status" -> """"loop_status":{"status":"PROCESSING_API_RESPONSE"$field}"""
            "turn_finished" -> """"stop_reason":"end_turn"$field"""
            else -> """"delta":{"run_id":"$run","turn_id":"local"}$field"""
        }
        val runtime = AppServerProtocol.json.encodeToString(AppServerRuntimeScope.serializer(), scope)
        val raw = """{"type":"$kind","runtime":$runtime,"event_seq":${++seq},"emitted_at":"now","idempotency_key":"$seq",$fields}"""
        turns.observe(AppServerProtocol.decodeFrame(raw).copy(connectionGeneration = generation))
    }

    @Test fun workingWithoutIdentityIsUnknownNotIdle() {
        frame("T", "update_loop_status")
        frame(null, "update_loop_status")
        assertEquals(ServerTurnState.Unknown, turns.running.value[scope])
        frame("U", "update_loop_status")
        frame("U", "turn_finished")
        assertEquals(ServerTurnState.Idle, turns.running.value[scope])
    }

    @Test fun matchingTerminalSettlesAfterUnknownWithoutRestoringStopAuthority() {
        frame("T", "update_loop_status")
        frame(null, "update_loop_status")
        frame("U", "turn_finished")
        assertEquals(ServerTurnState.Unknown, turns.running.value[scope])
        frame("T", "turn_finished")
        assertEquals(ServerTurnState.Idle, turns.running.value[scope])
    }

    @Test fun lateDeltaCannotReplaceCurrent() {
        frame("U", "update_loop_status")
        frame("T")
        assertEquals("U", current)
    }

    @Test fun anonymousDeltaCannotEraseCurrent() {
        frame("U", "update_loop_status")
        frame(null)
        assertEquals("U", current)
    }

    @Test fun anonymousTerminalCannotEraseCurrent() {
        frame("U", "update_loop_status")
        frame(null, "turn_finished")
        assertEquals("U", current)
    }

    @Test fun oldStatusCannotReplaceCurrent() {
        seq = 9
        frame("U", "update_loop_status")
        seq = 1
        frame("T", "update_loop_status")
        assertEquals("U", current)
    }

    @Test fun mismatchedFinishCannotClearCurrent() {
        frame("U", "update_loop_status")
        frame("T", "turn_finished")
        assertEquals("U", current)
    }

    @Test fun reconnectRequiresCurrentStatus() {
        frame("T", "update_loop_status")
        turns.reset(1)
        frame("T", generation = 1)
        assertNull(current)
        frame("U", "update_loop_status", generation = 1)
        frame("T", "update_loop_status")
        assertEquals("U", current)
    }

    @Test fun scopeIncludesAgentAndConversation() {
        frame("T", "update_loop_status")
        scope = scope.copy(agentId = "b")
        assertNull(current)
        frame("U", "update_loop_status")
        scope = scope.copy(conversationId = "other")
        assertNull(current)
        assertEquals(2, turns.running.value.size)
    }
}
