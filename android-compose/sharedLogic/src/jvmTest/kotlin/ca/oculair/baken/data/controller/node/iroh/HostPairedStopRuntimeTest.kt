package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.appserver.KtorAppServerWebSocketTransport
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

import ca.oculair.baken.data.controller.DefaultAppServerController
import ca.oculair.baken.data.controller.reconnect.AppServerClientGeneration
import ca.oculair.baken.data.controller.reconnect.ReconnectingAppServerClient
import ca.oculair.baken.data.controller.reconnect.ReconnectingClientListener
import ca.oculair.baken.data.controller.node.iroh.auth.IrohAuthPolicy
import ca.oculair.baken.data.node.remoteNodeSessions
import ca.oculair.baken.data.node.serveIrohCarrierLink
import ca.oculair.baken.data.transport.iroh.IrohChannelTransport
import ca.oculair.baken.data.transport.iroh.IrohDiagnostics
import ca.oculair.baken.data.transport.iroh.IrohDialer
import ca.oculair.baken.data.transport.iroh.bindLoopbackEndpoint
import ca.oculair.baken.data.transport.iroh.loopbackHostBinding
import ca.oculair.baken.data.transport.iroh.release
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlinx.coroutines.flow.onEach

/** Opt in with BAKEN_TEST_TURN_RUNTIME=1 and the pinned runtime installed under build/pinned. */
class HostPairedStopRuntimeTest {
    @Test
    fun twoPairedDevicesObserveTheSameTurn() = runBlocking {
        if (System.getenv("BAKEN_TEST_TURN_RUNTIME") != "1") return@runBlocking
        val fixture = PairedStopFixture()
        try {
            withTimeout(180_000) {
                fixture.setup()
                assertEquals(2, fixture.peerCount)
                val t = fixture.step1()
                fixture.step2(t)
                fixture.step3(t)
                fixture.step4()
                fixture.step5()
            }
        } finally {
            fixture.close()
        }
    }
}

private class PairedStopFixture {
    val json = AppServerProtocol.json
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val log = File("build/paired-stop-frames.jsonl").apply { parentFile.mkdirs(); writeText("") }
    fun trace(peer: String, raw: String) = synchronized(log) {
        log.appendText(buildJsonObject { put("peer", peer); put("frame", raw) }.toString() + "\n")
    }
    val process = ProcessBuilder("env", "-u", "NODE_OPTIONS", "DISABLE_AUTOUPDATER=1", "/usr/bin/node",
        File("../../scripts/node/paired-stop-fixture.mjs").canonicalPath)
        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val ready = Channel<JsonObject>(Channel.UNLIMITED)
    val pairing = IrohPairingService(InMemoryPairedPeerStore())
    val server = IrohNodeEndpoint(loopbackHostBinding(), scope, IrohAuthPolicy.PairedPeersOnly,
        ::serveIrohCarrierLink, pairingService = pairing)
    val http = HttpClient(CIO) { install(WebSockets) }
    val clients = mutableListOf<IrohChannelTransport>()
    val urls = Channel<String>(Channel.UNLIMITED)
    val runtimeFrames = List(2) { CopyOnWriteArrayList<AppServerInboundFrame>() }
    val terminals = List(2) { Channel<AppServerInboundFrame.TurnFinished>(Channel.UNLIMITED) }
    val sockets = mutableListOf<KtorAppServerWebSocketTransport>()
    lateinit var controller: DefaultAppServerController
    val backend = ReconnectingAppServerClient(connect = {
        val socket = KtorAppServerWebSocketTransport(http, urls.receive(), scope)
        sockets.add(socket)
        AppServerClientGeneration(DefaultAppServerClient(socket, parentScope = scope), socket.connectionState,
            { scope.launch { socket.close() } })
    }, listener = object : ReconnectingClientListener {
        override suspend fun onDisconnected(reason: String?) = controller.onTransportDisconnected(reason)
        override suspend fun onRecovered(client: ca.oculair.baken.data.transport.appserver.AppServerClient) = controller.markConnected()
    })
    private lateinit var runtime: AppServerRuntimeScope
    private lateinit var url: String
    private val a get() = clients[0]
    private val b get() = clients[1]
    val peerCount get() = server.appServerPeerCount

    suspend fun setup() {
        scope.launch { readFixtureOutput() }
        val config = ready.receive()
        urls.send(config.getValue("url").jsonPrimitive.content)
        runtime = json.decodeFromJsonElement(AppServerRuntimeScope.serializer(), config.getValue("runtime"))
            .copy(actingUserId = null)
        controller = DefaultAppServerController(backend, parentCoroutineContext = scope.coroutineContext)
        backend.start(scope)
        backend.isConnected.first { it }
        controller.markConnected()
        ConversationAdminHandlers.register(server.adminRpcRouter, NativeReadTiers(nativeClient = backend), controller)
        server.create()
        server.start(controller)
        url = "iroh://${server.ticketString()}"
        for (peer in Peer.entries) {
            clients.add(createClient(peer))
            attach(peer)
        }
        trace("step", "paired: two distinct loopback QUIC peers")
    }

    private suspend fun readFixtureOutput() {
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    trace("fixture", line)
                    val row = json.parseToJsonElement(line).jsonObject
                    if (row["event"]?.jsonPrimitive?.content == "host-ready") ready.send(row)
                }
            }
        } finally { ready.close() }
    }

    private suspend fun attach(peer: Peer) {
        val client = clients[peer.ordinal]
        client.connect(url, "", peer.name, "test")
        val handle = checkNotNull(client.readyHandle.first { it != null })
        check(handle.isConnectionAlive && handle.pairedEndpoint != null)
        val response = client.adminRpc("message.list", messagePath(), null)
        trace(peer.name, response.toString())
        check(response.success) { response.toString() }
    }

    private fun messagePath() = "/v1/conversations/${runtime.conversationId}/messages?limit=50&order=desc"

    private suspend fun createClient(peer: Peer): IrohChannelTransport {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val local = bindLoopbackEndpoint(secretKey = key)
        val id = try { IrohDiagnostics.endpointIdHex(local.addr().id()) } finally { local.release() }
        assertIs<IrohPairingService.RedeemResult.Paired>(pairing.redeem(pairing.createInvite(peer.name).secret, id))
        val dialer = IrohDialer(scope, FixedIrohSecretKeyStore(key), { _, _ -> },
            bindEndpoint = { secret, alpns -> bindLoopbackEndpoint(alpns, secret) }, remoteSessions = remoteNodeSessions)
        return IrohChannelTransport(scope = scope, forcedIrohUrl = url, onConnect = {}, testDialer = { dialConfig ->
            val handle = dialer.dial(dialConfig)
            handle.copy(observerStreamFrames = checkNotNull(handle.effectiveObserverStreamFrames).onEach {
                trace(peer.name, it.raw.toString())
                runtimeFrames[peer.ordinal].add(it.frame)
                (it.frame as? AppServerInboundFrame.TurnFinished)?.let { end -> terminals[peer.ordinal].send(end) }
            }).also { it.pairedEndpoint = handle.pairedEndpoint }
        })
    }

    private enum class Peer { A, B }

    private suspend fun await(client: IrohChannelTransport, matches: (ServerTurnState?) -> Boolean): ServerTurnState? =
        client.runningServerTurns.first { matches(it[runtime]) }[runtime]
    private suspend fun running(client: IrohChannelTransport): AppServerTurnId =
        (await(client) { it is ServerTurnState.Running } as ServerTurnState.Running).id

    private suspend fun start(label: String): AppServerTurnId {
        awaitAdmission(label)
        return withTimeout(20_000) { running(a).also { assertEquals(it, running(b)) } }
    }

    private suspend fun awaitAdmission(label: String) {
        var firstRefusal = 0L
        var refusals = 0
        while (!a.send(runtime.agentId, runtime.conversationId, "HOLD-$label", label, null, false)) {
            if (refusals++ == 0) firstRefusal = System.nanoTime()
            val waited = elapsedMillis(firstRefusal)
            check(waited <= 200) { "A refused $label for $waited ms ($refusals attempts)" }
            delay(1)
        }
        val waited = if (refusals == 0) 0.0 else elapsedMillis(firstRefusal)
        trace("busy", "$label ms=$waited refusals=$refusals accepted=true")
        check(waited <= 200) { "A refused $label for $waited ms" }
    }

    private fun elapsedMillis(start: Long) = (System.nanoTime() - start) / 1_000_000.0

    private suspend fun idle(client: IrohChannelTransport) { await(client) { it == ServerTurnState.Idle } }
    private suspend fun terminal(peer: Peer, id: AppServerTurnId, reason: String) {
        assertEquals(id, withTimeout(15_000) { terminals[peer.ordinal].receive() }.turnId)
        idle(clients[peer.ordinal])
        val terminal = runtimeFrames[peer.ordinal].filterIsInstance<AppServerInboundFrame.TurnFinished>()
            .filter { it.turnId == id }.single()
        assertEquals(reason, terminal.stopReason)
    }
    private suspend fun stop(id: AppServerTurnId): String {
        val body = buildJsonObject {
            put("op", "stop"); put("turn", id.value); put("key", "stop-${id.value}")
            put("conversation_id", runtime.conversationId); put("agent_id", runtime.agentId)
        }
        val response = b.adminRpc(TURN_COMMAND, "", body.toString())
        trace("B", response.toString())
        val result = checkNotNull(response.result) { response.toString() }.jsonObject
        return (result["code"] ?: result.getValue("status")).jsonPrimitive.content
    }

    private fun command(text: String) {
        process.outputStream.write("$text\n".toByteArray())
        process.outputStream.flush()
    }

    suspend fun step1(): AppServerTurnId {
        val t = start("T")
        trace("step", "1: Running $t on A and B")
        return t
    }

    suspend fun step2(t: AppServerTurnId) {
        command("release T")
        terminal(Peer.A, t, "end_turn"); terminal(Peer.B, t, "end_turn")
        trace("step", "2: Idle on both, one end_turn each")
    }

    suspend fun step3(t: AppServerTurnId) {
        val u = start("U")
        assertNotEquals(t, u)
        assertEquals("stale_turn", stop(t))
        assertEquals(u, running(a)); assertEquals(u, running(b))
        assertEquals("accepted", stop(u))
        terminal(Peer.A, u, "cancelled"); terminal(Peer.B, u, "cancelled")
        trace("step", "3: stale_turn for T; accepted and cancelled U on both")
    }

    suspend fun step4() {
        val v = start("V")
        b.disconnect()
        command("release V")
        terminal(Peer.A, v, "end_turn")
        runtimeFrames[1].clear()
        attach(Peer.B); idle(b)
        check(runtimeFrames[1].filterIsInstance<AppServerInboundFrame.UpdateLoopStatus>().none { it.loopStatus.turnId == v })
        trace("step", "4: B redialed to Idle without seeing V running")
    }

    suspend fun step5() {
        val w = start("W")
        command("restart")
        for (client in clients) await(client) { it == ServerTurnState.Unknown }
        assertEquals(2, server.appServerPeerCount)
        val restarted = ready.receive()
        urls.send(restarted.getValue("url").jsonPrimitive.content)
        backend.isConnected.first { it }
        val next = await(a) { it == ServerTurnState.Idle || it is ServerTurnState.Running }
        if (next == ServerTurnState.Idle) start("X") else {
            val id = running(a)
            assertNotEquals(w, id); assertEquals(id, running(b))
        }
        trace("step", "5: Unknown on both after App Server restart, then both saw the next turn")
    }

    suspend fun close() {
        clients.forEach { it.close() }
        server.shutdown()
        sockets.forEach { it.close() }
        http.close()
        scope.cancel()
        process.outputStream.close()
        check(process.waitFor(20, TimeUnit.SECONDS)) { "Fixture did not exit; see $log" }
    }
}
