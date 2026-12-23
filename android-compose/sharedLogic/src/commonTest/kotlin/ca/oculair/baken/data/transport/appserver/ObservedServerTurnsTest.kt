package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.transport.appserver.observation.ObservedServerTurns
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ObservedServerTurnsTest {
    private val turns = ObservedServerTurns()
    private var scope = AppServerRuntimeScope("a", "default")
    private var seq = 0
    private val current get() = turns.running.value[scope]?.value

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

    @Test fun missingIsNotLocalOrPrevious() {
        frame("T")
        frame(null)
        assertNull(current)
    }

    @Test fun survivesRunsUntilReplacedAndEnded() {
        frame("T", "update_loop_status")
        assertEquals("T", current)
        frame("T", run = "r2")
        assertEquals("T", current)
        frame("U")
        assertEquals("U", current)
        frame("U", "turn_finished")
        assertNull(current)
    }

    @Test fun lateFramesCannotReopenOrDisplace() {
        frame("T", "turn_finished")
        frame("T")
        assertNull(current)
        frame("U")
        frame("T", "update_loop_status")
        frame("T", "turn_finished")
        assertEquals("U", current)
    }

    @Test fun reconnectRequiresCurrentStatus() {
        frame("T")
        turns.reset(1)
        frame("T", generation = 1)
        assertNull(current)
        frame("U", "update_loop_status", generation = 1)
        frame("T", "update_loop_status")
        assertEquals("U", current)
    }

    @Test fun scopeIncludesAgentAndConversation() {
        frame("T")
        scope = scope.copy(agentId = "b")
        assertNull(current)
        frame("U")
        scope = scope.copy(conversationId = "other")
        assertNull(current)
        assertEquals(2, turns.running.value.size)
    }

    @Test fun boundedEndHistory() {
        repeat(500) { frame("T$it", "turn_finished") }
        assertEquals(256, turns.endedCount)
    }
}
