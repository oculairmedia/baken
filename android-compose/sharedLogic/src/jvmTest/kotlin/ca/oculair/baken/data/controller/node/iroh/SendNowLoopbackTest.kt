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
import ca.oculair.baken.data.transport.appserver.AppServerChannel
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInfoData
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class SendNowLoopbackTest {
    @Test fun duringToolSteps() = exercise { steer(3) }

    @Test fun afterTheLastToolStep() = exercise { steer(4) }

    @Test fun doubleTapStartsOneMessage() = exercise { steer(3, doubleTap = true) }

    @Test fun staleQueueTapLeavesReplacementTurnRunning() = exercise {
        prepare(3)
        val previous = queuedId()
        within("T finishes naturally") { server.finish("end_turn") }
        assertEquals("next", within("U starts") { server.started.receive() })
        within("U has a running tool step") { server.step(1, turn = "U") }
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
            stopRunningReply = { stop.stopRunning() },
        )
    }

    suspend fun prepare(step: Int) {
        within("first send returned") { coordinator.send("first").join() }
        assertEquals("first", within("first admitted at the App Server") { server.started.receive() })
        for (index in 1..step) within("tool step $index emitted") { server.step(index) }
        if (step == 4) within("last tool returned without ending T") { server.step(step, quiet = true) }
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

private class StepServer : AppServerClient by FakeNativeClient() {
    private val stream = MutableSharedFlow<AppServerReceivedFrame>(extraBufferCapacity = 32)
    override val events = stream
    override val currentConnection: AppServerClient get() = this
    override val serverInfo = MutableStateFlow<AppServerInfoData?>(
        AppServerInfoData(capabilities = buildJsonObject { put("turn_authority_v1", true) }),
    )
    val messages = CopyOnWriteArrayList<String>()
    val started = Channel<String>(Channel.UNLIMITED)
    val ended = Channel<String>(Channel.UNLIMITED)
    val aborts = Channel<AppServerCommand.AbortMessage>(Channel.UNLIMITED)
    val nextDelay = kotlinx.coroutines.CompletableDeferred<kotlin.time.Duration>()
    private var terminal: TimeSource.Monotonic.ValueTimeMark? = null
    private var currentRun = ""
    private var messageId = ""
    private val sequence = AtomicInteger()

    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) =
        AppServerInboundFrame.RuntimeStartResponse(requestId = command.requestId, runtime = ROUTE, success = true)

    override suspend fun sync(command: AppServerCommand.Sync) =
        AppServerInboundFrame.SyncResponse(checkNotNull(command.requestId), command.runtime, true)

    override suspend fun input(command: AppServerCommand.Input) {
        accept(command)
    }

    override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
        accept(command)
        return AppServerInboundFrame.InputAccepted(checkNotNull(command.requestId), command.runtime, true, "started")
    }

    private fun accept(command: AppServerCommand.Input) {
        val message = (command.payload as AppServerInputPayload.CreateMessage).messages.single()
        messageId = checkNotNull(message.clientMessageId)
        val text = message.content.jsonPrimitive.content
        messages += text
        terminal?.let { nextDelay.complete(it.elapsedNow()) }
        started.trySend(text)
    }

    suspend fun step(index: Int, turn: String = "T", quiet: Boolean = false) {
        currentRun = "run-$index"
        val status = if (quiet) "WAITING_FOR_API_RESPONSE" else "EXECUTING_CLIENT_SIDE_TOOL"
        frame("update_loop_status", """"loop_status":{"status":"$status","turn_id":"$turn",
            "active_run_ids":["$currentRun"],"client_message_ids_by_run_id":{"$currentRun":["$messageId"]}}""")
    }

    override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse {
        aborts.send(command)
        val stopped = command.turnId == AppServerTurnId("T") || command.turnId == null && command.runId == currentRun
        if (stopped) finish("cancelled")
        return AppServerInboundFrame.AbortMessageResponse(command.requestId.orEmpty(), command.runtime, stopped, true)
    }

    suspend fun finish(reason: String) {
        terminal = TimeSource.Monotonic.markNow()
        frame("turn_finished", """"turn_id":"T","run_id":"$currentRun","stop_reason":"$reason"""")
        ended.send(reason)
    }

    private suspend fun frame(type: String, fields: String) {
        val seq = sequence.incrementAndGet()
        stream.emit(AppServerProtocol.decodeFrame(
            """{"type":"$type","runtime":{"agent_id":"${ROUTE.agentId}","conversation_id":"${ROUTE.conversationId}"},
                "event_seq":$seq,"emitted_at":"2026-12-24T00:00:00Z","idempotency_key":"frame-$seq",$fields}""",
            AppServerChannel.Stream,
        ))
    }
}

private val ROUTE = AppServerRuntimeScope("agent-a", "local-conv-a")

private suspend fun <T : Any> within(message: String, block: suspend () -> T): T =
    checkNotNull(withTimeoutOrNull(12.seconds) { block() }) { "Timed out: $message" }
