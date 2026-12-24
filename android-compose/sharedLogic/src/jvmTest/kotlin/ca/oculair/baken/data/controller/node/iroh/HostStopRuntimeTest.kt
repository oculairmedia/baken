package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.DefaultAppServerClient
import ca.oculair.baken.data.transport.appserver.KtorAppServerWebSocketTransport
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import ca.oculair.baken.data.transport.appserver.observation.ObservedServerTurns
import ca.oculair.baken.data.transport.appserver.observation.ServerTurnState
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import kotlinx.coroutines.sync.Mutex
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Opt in on a Linux builder with the pinned bundle via BAKEN_TEST_TURN_RUNTIME=1. */
class HostStopRuntimeTest {
    private val json = AppServerProtocol.json
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host = NodeTurnHost(scope)
    private val peers = List(2) { ObservedServerTurns() }
    private val viewers = peers.mapIndexed { index, peer ->
        val decoder = IrohFrameCodec.Decoder(IrohFrameCodec.DEFAULT_MAX_FRAME_BYTES, IrohFrameCodec.DEFAULT_MAX_REASSEMBLED_BYTES)
        val sink = object : ViewerFrameSink {
            override suspend fun writeAll(bytes: ByteArray) {
                decoder.feed(bytes).forEach { peer.observe(AppServerProtocol.decodeFrame(it)) }
            }
        }
        IrohViewerHandle("client-$index", sink, IrohEventSeqAllocator.newConnectionSeq(), Mutex(), { false },
            IrohFrameCodec.DEFAULT_MAX_FRAME_BYTES)
    }.toSet()
    private val ends = Channel<AppServerInboundFrame.TurnFinished>(Channel.UNLIMITED)
    private val router = AdminRpcRouter()

    @Test
    fun staleThenCurrentThroughHost() = runBlocking {
        if (System.getenv("BAKEN_TEST_TURN_RUNTIME") != "1") return@runBlocking
        val script = File("../../scripts/node/turn-identity-probe.mjs").canonicalFile
        val process = ProcessBuilder("/usr/bin/node", script.path).apply {
            environment()["PROBE_ONLY"] = "jvm-host"
            environment().remove("NODE_OPTIONS")
            redirectError(ProcessBuilder.Redirect.INHERIT)
        }.start()
        val ready = Channel<JsonObject>(1)
        scope.launch {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val item = json.parseToJsonElement(line).jsonObject
                    if (item["event"]?.jsonPrimitive?.content == "host-ready") ready.send(item)
                }
            }
            ready.close()
        }
        try {
            withTimeout(180_000) {
                drive(ready.receive(), process, 1)
                drive(ready.receive(), process, 2)
            }
        } finally {
            process.outputStream.close()
            check(process.waitFor(15, TimeUnit.SECONDS))
            scope.cancel()
            assertEquals(0, process.exitValue())
        }
    }

    private suspend fun drive(config: JsonObject, process: Process, generation: Long) {
        val runtime = json.decodeFromJsonElement(AppServerRuntimeScope.serializer(), config.getValue("runtime"))
        val http = HttpClient(CIO) { install(WebSockets) }
        val socket = KtorAppServerWebSocketTransport(http, config.getValue("url").jsonPrimitive.content, scope)
        try {
            val client = DefaultAppServerClient(socket, parentScope = scope)
            ConversationAdminHandlers.register(router, NativeReadTiers(nativeClient = client))
            val frames = client.events.map { it.copy(connectionGeneration = generation) }
            host.relayServerStartedTurns(frames, TurnFanoutDelivery(viewersFor = { viewers }))
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.events.collect {
                    (it.frame as? AppServerInboundFrame.TurnFinished)?.let { end -> ends.send(end) }
                }
            }
            client.isConnected.first { it }
            // Subscribe on the new socket before requesting its authoritative replay.
            check(client.sync(AppServerCommand.Sync(runtime, "sync", recoverApprovals = false)).success)
            suspend fun start(text: String) {
                val message = AppServerInputMessage.userText(text, text)
                val payload = AppServerInputPayload.CreateMessage(listOf(message))
                client.input(AppServerCommand.Input(runtime, payload, text))
            }
            if (generation == 2L) {
                // The local backend can resume interrupted work on attach; do not assume idle.
                val restored = peers.first().running.first { it[runtime] != ServerTurnState.Unknown }
                if (restored[runtime] == ServerTurnState.Idle) start("HOLD-reconnected")
                val next = observed(runtime)
                assertEquals("accepted", stop(runtime, next))
                return
            }
            start("HOLD-first")
            val first = observed(runtime)
            process.outputStream.write("first\n".toByteArray())
            process.outputStream.flush()
            val ended = ends.receive()
            assertEquals(first, ended.turnId)
            assertEquals("end_turn", ended.stopReason)
            peers.forEach { peer -> peer.running.first { it[runtime] == ServerTurnState.Idle } }
            start("HOLD-second")
            val current = observed(runtime)
            check(first != current)
            assertEquals("stale_turn", stop(runtime, requireNotNull(ended.turnId)))
            assertEquals("accepted", stop(runtime, current))
            val cancelled = ends.receive()
            assertEquals(current, cancelled.turnId)
            assertEquals("cancelled", cancelled.stopReason)
            start("HOLD-before-restart")
            observed(runtime)
            process.outputStream.write("restart\n".toByteArray())
            process.outputStream.flush()
            client.isConnected.first { !it }
            host.lifecycle.disconnected()
            peers.forEach { peer -> peer.running.first { it[runtime] == ServerTurnState.Unknown } }
        } finally {
            socket.close()
            http.close()
        }
    }

    private suspend fun observed(runtime: AppServerRuntimeScope): AppServerTurnId = peers.map { peer ->
        val state = peer.running.first { it[runtime] is ServerTurnState.Running }
        (state.getValue(runtime) as ServerTurnState.Running).id
    }.distinct().single()

    private suspend fun stop(runtime: AppServerRuntimeScope, turn: AppServerTurnId): String {
        val params = buildJsonObject {
            put("op", "stop")
            put("turn", turn.value)
            put("key", "k1")
            put("conversation_id", runtime.conversationId)
            put("agent_id", runtime.agentId)
        }
        val context = AdminRpcRequestContext(true, grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_SEND))
        val raw = router.dispatch(AdminRpcInvocation("outer", TURN_COMMAND, params, context))
        val result = json.parseToJsonElement(raw).jsonObject.getValue("result").jsonObject
        return (result["code"] ?: result.getValue("status")).jsonPrimitive.content
    }
}
