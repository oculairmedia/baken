package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.envelope
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class LifecycleConnectionTest {
    private fun status(turn: String, prompt: String? = null) = decode(envelope(EnvelopeType.LoopStatus) {
        put("loop_status", buildJsonObject {
            put("status", "PROCESSING_API_RESPONSE")
            put("turn_id", turn)
            prompt?.let {
                put("client_message_ids_by_run_id", buildJsonObject {
                    put("run", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(it)) })
                })
            }
        })
    })

    @Test fun reconnectRejectsTheFailedGeneration() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        node.host.lifecycle.disconnected()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        node.frames.emit(status("stale").copy(connectionGeneration = 4))
        node.frames.emit(status("U").copy(connectionGeneration = 5))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "U"), viewer.states())
    }

    @Test fun detachedRedialUsesObserverTimeout() = runTest {
        assertEquals(listOf("U", "peer"), clientTurnWrite(detach = true))
    }

    @Test fun liveInitiatorCanWritePastObserverTimeout() = runTest {
        assertEquals(listOf("U", "delivered"), clientTurnWrite(detach = false))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.clientTurnWrite(detach: Boolean): List<String> {
        val initiator = ServerStartedTurnViewer("peer")
        val healthy = ServerStartedTurnViewer("healthy")
        val journal = FeedJournalStore()
        val key = ServerStartedTurnFixtures.RUNTIME_SCOPE
        val host = NodeTurnHost(backgroundScope, journal)
        val outcomes = mutableListOf<String>()
        val slow = object : ViewerHandle {
            override val connectionId = "peer"
            override suspend fun writeFrame(frame: String): Boolean {
                kotlinx.coroutines.delay(25)
                outcomes += "delivered"
                return true
            }
        }
        val fanout = ConversationTurnFanout(key.conversationId, key, TurnFanoutDelivery(viewersFor = { emptySet() }), initiator)
        val writer = journal.openTurn(ca.oculair.baken.data.model.AgentId(key.agentId), CONVERSATION, "mine")
        val turn = NodeTurn(key.conversationId, "mine", fanout, writer, initiatorEndpointId = "peer") {
            kotlinx.coroutines.awaitCancellation()
        }
        val caller = backgroundScope.launch { host.run(turn) }
        testScheduler.runCurrent()
        if (detach) caller.cancel()
        testScheduler.runCurrent()
        host.lifecycle.delivery = TurnFanoutDelivery(
            viewersFor = { setOf(healthy) },
            unregisterViewer = { _, viewer -> outcomes += viewer.connectionId },
            observerWriteTimeoutMs = 10,
        )
        host.lifecycle.register(CONVERSATION, slow) { true }
        host.lifecycle.apply(key, status("U"), host.lifecycle.delivery)
        testScheduler.runCurrent()
        outcomes.addAll(healthy.states().filterNotNull())
        testScheduler.advanceTimeBy(30)
        return outcomes
    }

    @Test fun stalledInitialReplayTimesOut() = runTest {
        val healthy = ServerStartedTurnViewer("healthy")
        var stopped = false
        val stalled = object : ViewerHandle {
            override val connectionId = "stalled"
            override suspend fun writeFrame(frame: String): Boolean = try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                stopped = true
            }
        }
        val lifecycle = HostLifecycle(backgroundScope, ObserverWriteQueue(backgroundScope))
        lifecycle.register(CONVERSATION, stalled) { true }
        lifecycle.register(CONVERSATION, healthy) { true }
        testScheduler.advanceTimeBy(60_000)
        assertEquals(true, stopped)
        assertEquals(listOf("UNKNOWN"), healthy.states())
    }

    @Test fun stalledLifecycleViewerIsDroppedWithoutBlockingAnotherViewer() = runTest {
        val healthy = ServerStartedTurnViewer("healthy")
        val stalled = object : ViewerHandle {
            override val connectionId = "stalled"
            override suspend fun writeFrame(frame: String): Boolean = kotlinx.coroutines.awaitCancellation()
        }
        val dropped = mutableListOf<ViewerHandle>()
        val delivery = TurnFanoutDelivery(
            viewersFor = { setOf(stalled, healthy) },
            unregisterViewer = { _, viewer -> dropped.add(viewer) },
            observerWriteTimeoutMs = 10,
        )
        val lifecycle = HostLifecycle(backgroundScope, ObserverWriteQueue(backgroundScope))
        lifecycle.apply(ServerStartedTurnFixtures.RUNTIME_SCOPE, status("T"), delivery)
        testScheduler.advanceTimeBy(11)
        assertEquals(listOf<ViewerHandle>(stalled), dropped.toList())
        assertEquals(listOf("T"), healthy.states())
    }

}
