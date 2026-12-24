package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.CONVERSATION
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.decode
import ca.oculair.baken.data.controller.node.iroh.ServerStartedTurnFixtures.envelope
import ca.oculair.baken.data.controller.node.iroh.feed.FeedJournalStore
import ca.oculair.baken.data.controller.AppServerController
import ca.oculair.baken.data.controller.AppServerControllerState
import kotlinx.coroutines.flow.MutableStateFlow
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.serveIrohCarrierLink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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

    @Test fun delayedDisconnectDoesNotEraseNewerGeneration() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val states = MutableStateFlow<AppServerControllerState>(AppServerControllerState.Connected)
        val delegate = controllerRunning { kotlinx.coroutines.flow.emptyFlow() }
        val controller = object : AppServerController by delegate {
            override val state = states
        }
        node.host.lifecycle.connect(controller)
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        node.frames.emit(status("U").copy(connectionGeneration = 5))
        testScheduler.runCurrent()
        states.value = AppServerControllerState.Disconnected("4", failedGeneration = 4)
        testScheduler.runCurrent()
        states.value = AppServerControllerState.Connected
        node.frames.emit(status("V").copy(connectionGeneration = 5))
        testScheduler.runCurrent()
        assertEquals("V", viewer.states().last())
    }

    @Test fun conflatedDisconnectStillInvalidatesOldGeneration() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val states = MutableStateFlow<AppServerControllerState>(AppServerControllerState.Connected)
        val delegate = controllerRunning { kotlinx.coroutines.flow.emptyFlow() }
        node.host.lifecycle.connect(object : AppServerController by delegate {
            override val state = states
        })
        testScheduler.runCurrent()
        node.frames.emit(status("T").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        states.value = AppServerControllerState.Disconnected(failedGeneration = 4)
        states.value = AppServerControllerState.Connected
        node.frames.emit(status("U").copy(connectionGeneration = 5))
        node.frames.emit(status("stale").copy(connectionGeneration = 4))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "U"), viewer.states())
    }

    @Test fun unstampedStreamResumesAfterConnected() = runTest {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T").copy(connectionGeneration = null))
        testScheduler.runCurrent()
        node.host.lifecycle.disconnected()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        node.frames.emit(status("U").copy(connectionGeneration = null))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "U"), viewer.states())
    }

    @Test fun endpointWithoutRuntimeFramesEvictsStalledReplayViewer() = runTest {
        val registry = ConnectionRegistry()
        val endpoint = IrohNodeEndpoint(
            appServerLinks = ::serveIrohCarrierLink,
            scope = backgroundScope,
            authPolicy = IrohAuthPolicy.InsecureAnonymousForTestOnly,
            connectionRegistry = registry,
        )
        val controller = controllerRunning { kotlinx.coroutines.flow.emptyFlow() }
        assertEquals(null, controller.observeRuntimeFrames())
        val host = endpoint.startTurnHost(controller)
        val stalled = object : ViewerHandle {
            override val connectionId = "stalled"
            override suspend fun writeFrame(frame: String): Boolean = kotlinx.coroutines.awaitCancellation()
        }
        host.lifecycle.register(CONVERSATION, stalled) {
            registry.register(CONVERSATION.value, stalled)
            true
        }
        testScheduler.advanceTimeBy(5_001)
        assertEquals(emptySet(), registry.viewersFor(CONVERSATION.value))
    }

    @Test fun attachedRedialUsesObserverTimeout() = runTest {
        assertEquals(listOf("U", "peer"), clientTurnWrite(detach = false, redial = true))
    }

    @Test fun detachedRedialUsesObserverTimeout() = runTest {
        assertEquals(listOf("U", "peer"), clientTurnWrite(detach = true))
    }

    @Test fun liveInitiatorCanWritePastObserverTimeout() = runTest {
        assertEquals(listOf("U", "delivered"), clientTurnWrite(detach = false))
    }

    private suspend fun kotlinx.coroutines.test.TestScope.clientTurnWrite(detach: Boolean, redial: Boolean = detach): List<String> {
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
        val liveViewer = if (redial) initiator else slow
        val fanout = ConversationTurnFanout(key.conversationId, key, TurnFanoutDelivery(viewersFor = { emptySet() }), liveViewer)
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

internal fun ServerStartedTurnViewer.states() = allFrames.map { raw ->
    val frame = Json.parseToJsonElement(raw).jsonObject
    val status = frame["loop_status"]?.jsonObject
    status?.text("turn_id") ?: status?.text("status") ?: frame.text("type")
}
