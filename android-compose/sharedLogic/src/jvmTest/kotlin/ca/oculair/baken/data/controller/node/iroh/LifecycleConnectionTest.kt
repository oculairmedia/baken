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
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.reconnect.ReconnectingAppServerClient
import ca.oculair.baken.data.controller.reconnect.ReconnectingAppServerClientTest.FakeGeneration
import ca.oculair.baken.data.controller.reconnect.ReconnectingAppServerClientTest.FakeGenerationClient
import ca.oculair.baken.data.controller.reconnect.ReconnectingClientListener
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.coroutines.channels.Channel
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.assertIs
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
        val (viewer, node) = reconnect(4)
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
        val (viewer, node) = reconnect(null)
        node.frames.emit(status("U").copy(connectionGeneration = null))
        testScheduler.runCurrent()
        assertEquals(listOf("T", "UNKNOWN", "U"), viewer.states())
    }

    private suspend fun kotlinx.coroutines.test.TestScope.reconnect(
        generation: Long?,
    ): Pair<ServerStartedTurnViewer, ServerStartedTurnNode> {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        node.frames.emit(status("T").copy(connectionGeneration = generation))
        testScheduler.runCurrent()
        node.host.lifecycle.disconnected()
        node.host.lifecycle.connect(controllerRunning { kotlinx.coroutines.flow.emptyFlow() })
        testScheduler.runCurrent()
        return viewer to node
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

    @Test fun controllerFenceMatchesEveryPipedGeneration() = runTest(timeout = 15.seconds) {
        val viewer = ServerStartedTurnViewer("phone")
        val node = startedTurnNode { setOf(viewer) }
        val generations = List(4) { FakeGeneration().apply { ready() } }
        val received = mutableListOf<AppServerReceivedFrame>()
        val disconnects = mutableListOf<Long?>()
        val retries = Channel<Unit>()
        val recoveryMayFinish = Channel<Unit>()
        var attempt = 0
        lateinit var controller: DefaultAppServerController
        val client = ReconnectingAppServerClient(
            connect = {
                val next = attempt++
                if (next == 1) error("connect failed before pipe")
                generations[next].handle()
            },
            listener = object : ReconnectingClientListener {
                override suspend fun onDisconnected(reason: String?) {
                    controller.onTransportDisconnected(reason)
                    disconnects += assertIs<AppServerControllerState.Disconnected>(controller.state.value).failedGeneration
                }

                override suspend fun onRecovered(client: AppServerClient) {
                    if (attempt == 3) failAfterFrame(client as FakeGenerationClient, recoveryMayFinish)
                    controller.markConnected()
                }
            },
            sleep = { retries.receive() },
        )
        controller = DefaultAppServerController(client, parentCoroutineContext = backgroundScope.coroutineContext)
        observeController(controller, node, received)
        client.start(backgroundScope)
        testScheduler.runCurrent()
        generations[0].client.emitted.emit(status("T1"))
        testScheduler.runCurrent()
        assertEquals(0L, received.single().connectionGeneration)
        generations[0].fail("served transport dropped")
        testScheduler.runCurrent()
        assertEquals(listOf(received[0].connectionGeneration), disconnects)
        signal(retries, "retry after served drop")
        testScheduler.runCurrent()
        assertEquals(2, attempt)
        assertEquals(1, disconnects.size)
        assertEquals(1, received.size)
        signal(retries, "retry after connect failure")
        testScheduler.runCurrent()
        signal(recoveryMayFinish, "emit during recovery")
        testScheduler.runCurrent()
        assertEquals("T3", viewer.states().last())
        signal(recoveryMayFinish, "fail recovery after frame")
        testScheduler.runCurrent()
        assertEquals(1L, received[1].connectionGeneration)
        assertEquals(received.map { it.connectionGeneration }, disconnects)
        assertEquals("UNKNOWN", viewer.states().last())
        node.frames.emit(status("late").copy(connectionGeneration = 1))
        testScheduler.runCurrent()
        assertEquals("UNKNOWN", viewer.states().last())
        signal(retries, "retry after failed recovery")
        testScheduler.runCurrent()
        generations[3].client.emitted.emit(status("T4"))
        testScheduler.runCurrent()
        assertEquals(2L, received[2].connectionGeneration)
        assertEquals("T4", viewer.states().last())
        generations[3].fail("last served transport dropped")
        testScheduler.runCurrent()
        assertEquals(received.map { it.connectionGeneration }, disconnects)
    }

    private fun kotlinx.coroutines.test.TestScope.observeController(
        controller: DefaultAppServerController,
        node: ServerStartedTurnNode,
        received: MutableList<AppServerReceivedFrame>,
    ) {
        node.host.lifecycle.connect(controller)
        backgroundScope.launch {
            controller.observeRuntimeFrames().collect { frame ->
                received += frame
                node.frames.emit(frame)
            }
        }
    }

    private suspend fun failAfterFrame(client: FakeGenerationClient, gate: Channel<Unit>) {
        gate.receive()
        client.emitted.emit(status("T3"))
        gate.receive()
        error("recovery failed after status")
    }

    private suspend fun signal(gate: Channel<Unit>, step: String) {
        check(withTimeoutOrNull(1_000) { gate.send(Unit); true } == true) { "Timed out: $step" }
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
