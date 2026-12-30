package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * letta-mobile-6vf4r (S3): only a relayed turn's initiator got its `update_loop_status`, so a
 * device that opened the conversation mid-turn did not know a turn was running (and its send hit
 * the busy rejection). A viewer that joins while the run is bound now gets the same frame; one that
 * joins after the turn finished gets none.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LoopStatusReplayTest {
    private class RecordingViewer(override val connectionId: String) : ViewerHandle {
        val frames = CopyOnWriteArrayList<String>()
        override suspend fun writeFrame(frame: String): Boolean = frames.add(frame)
    }

    @Test
    fun aViewerJoiningMidTurnLearnsTheRunningTurnAndOneJoiningAfterItDoesNot() = runTest {
        val host = NodeTurnHost.childOf(backgroundScope)
        val connections = ConnectionRegistry()
        connections.lifecycle = host.lifecycle
        val delivery = TurnFanoutDelivery(viewersFor = connections::viewersFor)
        val working = """{"status":"PROCESSING_API_RESPONSE","turn_id":"T","active_run_ids":["$RUN"],
            "client_message_ids_by_run_id":{"$RUN":["$CLIENT_MESSAGE_ID"]}}"""
        host.lifecycle.apply(runtime, status(working, 1), delivery)

        val midTurn = RecordingViewer("laptop")
        connections.register(runtime.conversationId, connections.claim(midTurn))

        runCurrent()
        val replayed = midTurn.frames.singleOrNull() ?: fail("a viewer joining mid-turn gets the loop status: ${midTurn.frames}")
        val frame = Json.parseToJsonElement(replayed).jsonObject
        assertEquals("update_loop_status", frame["type"]?.jsonPrimitive?.content)
        val loopStatus = frame.getValue("loop_status").jsonObject
        assertEquals(listOf(RUN), loopStatus.getValue("active_run_ids").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            listOf(CLIENT_MESSAGE_ID),
            (loopStatus.getValue("client_message_ids_by_run_id").jsonObject.getValue(RUN) as JsonArray).map { it.jsonPrimitive.content },
        )

        host.lifecycle.apply(runtime, status("""{"status":"WAITING_ON_INPUT"}""", 2), delivery)
        runCurrent()
        val afterTurn = RecordingViewer("tablet")
        connections.register(runtime.conversationId, connections.claim(afterTurn))
        runCurrent()
        val snapshot = Json.parseToJsonElement(afterTurn.frames.single()).jsonObject.getValue("loop_status").jsonObject
        assertEquals("WAITING_ON_INPUT", snapshot.getValue("status").jsonPrimitive.content)
    }

    @Test
    fun clientRelayReplaysCurrentServerLeaseBeforeDeltas() = runTest {
        val phone = FakePhoneLink(runtime, CLIENT_MESSAGE_ID, "request", backgroundScope)
        val connections = ConnectionRegistry().apply { lifecycle = phone.host.lifecycle }
        val upstream = MutableSharedFlow<ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame>()
        val done = CompletableDeferred<Unit>()
        val controller = controllerRunning(upstream) { flow { done.await() } }
        val relay = launch { phone.relay(controller, turnCommandFor(runtime, CLIENT_MESSAGE_ID)) }
        runCurrent()
        upstream.emit(status("""{"status":"PROCESSING_API_RESPONSE","turn_id":"T"}""", 1))
        runCurrent()
        val viewer = RecordingViewer("viewer")
        connections.register(runtime.conversationId, connections.claim(viewer))
        runCurrent()
        val frame = Json.parseToJsonElement(viewer.frames.single()).jsonObject
        assertEquals("T", frame.getValue("loop_status").jsonObject.getValue("turn_id").jsonPrimitive.content)
        done.complete(Unit)
        relay.join()
    }

    @Test
    fun unresolvedJoinGetsUnknownBeforeItsStatus() = runTest {
        val host = NodeTurnHost.childOf(backgroundScope)
        val connections = ConnectionRegistry().apply { lifecycle = host.lifecycle }
        val viewer = RecordingViewer("new")
        val delivery = TurnFanoutDelivery(viewersFor = connections::viewersFor)
        var attempts = 0
        host.lifecycle.owner = { if (attempts++ == 0) null else runtime.agentId }
        host.lifecycle.requestSync = { scope ->
            host.lifecycle.apply(scope, status("""{"status":"PROCESSING_API_RESPONSE","turn_id":"U"}""", 1), delivery)
        }
        connections.register(runtime.conversationId, connections.claim(viewer))
        runCurrent()
        assertEquals(listOf("UNKNOWN", "PROCESSING_API_RESPONSE"), viewer.frames.map {
            Json.parseToJsonElement(it).jsonObject.getValue("loop_status").jsonObject.getValue("status").jsonPrimitive.content
        })
    }

    private companion object {
        const val CLIENT_MESSAGE_ID = "cm-follow-up"
        const val RUN = "local-run-205"
        val runtime = AppServerRuntimeScope("agent-1", "local-conv-95806427")

        fun status(loop: String, seq: Long) = AppServerProtocol.decodeFrame(
            """{"type":"update_loop_status","event_seq":$seq,"emitted_at":"now","idempotency_key":"$seq",
                "runtime":{"agent_id":"${runtime.agentId}","conversation_id":"${runtime.conversationId}"},"loop_status":$loop}""",
        )
    }
}
