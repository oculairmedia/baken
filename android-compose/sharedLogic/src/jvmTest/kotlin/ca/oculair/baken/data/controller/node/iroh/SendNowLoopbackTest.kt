package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.chat.send.ChatSendCoordinator
import ca.oculair.baken.data.chat.send.QueueConversationId
import ca.oculair.baken.data.chat.stop.ChatStop
import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaConfig
import ca.oculair.baken.data.node.remoteNodeSessions
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.transport.WsChatBridge
import ca.oculair.baken.data.transport.appserver.stop.SessionChatStops
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohCrossAgentTimelineBleedTest.FakeConversationRepository
import ca.oculair.baken.data.transport.iroh.IrohCrossAgentTimelineBleedTest.NoopUiSink
import ca.oculair.baken.data.transport.iroh.IrohCrossAgentTimelineBleedTest.RecordingTimelineWriter
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.release
import ca.oculair.baken.data.transport.iroh.IrohDialer
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.loopbackHostBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SendNowLoopbackTest {
    @Test fun duringToolSteps() = exercise { steer(3) }

    @Test fun afterTheLastToolStep() = exercise { steer(4) }

    @Test fun doubleTapStartsOneMessage() = exercise { steer(3, doubleTap = true) }

    @Test fun staleQueueTapLeavesReplacementTurnRunning() = exercise {
        prepare(3)
        val previous = queuedId()
        within("T finishes naturally") { server.finish("end_turn") }
        assertEquals("next", within("U starts") { server.started.receive() })
        within("U has a running tool step") { server.step(1, turn = AppServerTurnId("U")) }
        within("U is offered") { awaitRunning("U") }
        within("obsolete Send now tap returns") { coordinator.sendQueue.sendNow(previous).join() }
        assertIs<ChatStop.Offered>(stop.button.value)
        assertTrue(server.aborts.tryReceive().isFailure, "a tap on the drained item must not stop U")
        assertEquals(listOf("first", "next"), server.messages)
    }

    @Test fun plainStopHoldsUntilResume() = exercise {
        prepare(3)
        val button = stop.buttonWithQueueHold { coordinator.sendQueue.holdForStop(queueId) }
        assertIs<ChatStop.Offered>(within("plain Stop offered") { button.first { it is ChatStop.Offered } }).press()
        within("plain Stop cancelled T") { server.ended.receive() }
        within("T disappeared from the Stop control") { button.first { it == ChatStop.Hidden } }
        assertTrue(coordinator.sendQueue.state.value.getValue(queueId).paused)
        assertEquals(listOf("first"), server.messages)
        within("resume completed") { coordinator.sendQueue.resume(queueId).join() }
        assertEquals("next", within("resumed message admitted") { server.started.receive() })
        assertEquals(listOf("first", "next"), server.messages)
    }

    private fun exercise(block: suspend LoopbackSendNow.() -> Unit) = runBlocking {
        val rig = LoopbackSendNow()
        try {
            within("loopback initialized") { rig.open() }
            rig.block()
        } finally {
            within("loopback closed") { rig.close() }
        }
    }
}

private class LoopbackSendNow {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val server = StepServer()
    private val controller = DefaultAppServerController(server, parentCoroutineContext = scope.coroutineContext)
    private val pairing = IrohPairingService(InMemoryPairedPeerStore())
    private val key = ByteArray(32).also(java.security.SecureRandom()::nextBytes)
    private val node = IrohNodeEndpoint(loopbackHostBinding(), scope, IrohAuthPolicy.PairedPeersOnly,
        ::serveIrohCarrierLink, pairingService = pairing)
    private val dialer = IrohDialer(scope, FixedIrohSecretKeyStore(key), onConnectionLost = { _, _ -> },
        bindEndpoint = { key, alpns -> bindLoopbackEndpoint(alpns, key) }, remoteSessions = remoteNodeSessions)
    private val transport = IrohChannelTransport(scope = scope, testDialer = dialer::dial)
    private val bridge = WsChatBridge(transport)
    val queueId = QueueConversationId(ROUTE.conversationId)
    val stop = SessionChatStops(transport, scope).owner(AgentId(ROUTE.agentId), ConversationId(ROUTE.conversationId))
    lateinit var coordinator: ChatSendCoordinator

    suspend fun open() {
        val local = bindLoopbackEndpoint(secretKey = key)
        val peer = try { IrohDiagnostics.endpointIdHex(local.addr().id()) } finally { local.release() }
        assertIs<IrohPairingService.RedeemResult.Paired>(pairing.redeem(pairing.createInvite("phone").secret, peer))
        controller.markConnected()
        node.adminRpcRouter.registerTurnCommand(server)
        node.create()
        node.start(controller)
        val url = "iroh://${node.ticketString()}"
        transport.connect(url, "", "device", "test")
        transport.readyHandle.first { it != null }
        coordinator = coordinator(url)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            bridge.events.collect(coordinator::handleEvent)
        }
    }

    private fun coordinator(url: String): ChatSendCoordinator {
        val ids = AtomicInteger()
        return ChatSendCoordinator(
            scope = scope, agentId = ROUTE.agentId,
            activeConfig = { LettaConfig("iroh", LettaConfig.Mode.SELF_HOSTED, url, accessToken = null) },
            wsChatBridge = bridge, timelineRepository = RecordingTimelineWriter(),
            conversationRepository = FakeConversationRepository(), ui = NoopUiSink(),
            clearComposerAfterSend = {}, activeConversationId = { ROUTE.conversationId }, setActiveConversationId = {},
            startTimelineObserver = {}, clientVersion = { "test" }, otidGenerator = { "otid-${ids.incrementAndGet()}" },
        ).also { it.stopRunningReply = { stop.stopRunning() } }
    }

    suspend fun prepare(step: Int) {
        within("first send returned") { coordinator.send("first").join() }
        assertEquals("first", within("first admitted at the App Server") { server.started.receive() })
        for (index in 1..step) within("tool step $index emitted") { server.step(index) }
        if (step == 4) within("last tool returned without ending T") { server.quiet() }
        within("Stop offered for T") { stop.button.first { it is ChatStop.Offered } }
        within("second send queued") { coordinator.send("next").join() }
    }

    fun queuedId() = coordinator.sendQueue.state.value.getValue(queueId).items.single().id

    suspend fun awaitRunning(turn: String) {
        transport.runningServerTurns.first {
            it[ROUTE] == ca.oculair.baken.data.transport.appserver.observation.ServerTurnState.Running(AppServerTurnId(turn))
        }
        stop.button.first { it is ChatStop.Offered }
    }

    suspend fun steer(step: Int, doubleTap: Boolean = false) {
        prepare(step)
        val id = queuedId()
        within("Send now requested") {
            val tap = coordinator.sendQueue.sendNow(id)
            if (doubleTap) coordinator.sendQueue.sendNow(id).join()
            tap.join()
        }
        val abort = within("upstream abort received") { server.aborts.receive() }
        assertEquals(AppServerTurnId("T"), abort.turnId)
        assertEquals(null, abort.runId)
        assertEquals("cancelled", within("T finished cancelled") { server.ended.receive() })
        val elapsed = within("next starts without backoff") { server.nextDelay.await() }
        println("Send now after step $step: $elapsed from terminal to new input")
        assertTrue(elapsed < 2.seconds, "queued message started $elapsed after terminal")
        assertEquals(listOf("first", "next"), server.messages)
        assertTrue(server.aborts.tryReceive().isFailure, "one upstream stop only")
    }

    suspend fun close() {
        transport.close()
        node.shutdown()
        controller.close()
        scope.cancel()
    }
}

private suspend fun <T : Any> within(message: String, block: suspend () -> T): T =
    checkNotNull(withTimeoutOrNull(12.seconds) { block() }) { "Timed out: $message" }
