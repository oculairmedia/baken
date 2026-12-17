package com.letta.mobile.data.voice.backend.port

import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.wire.AgentIdentity
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendErrorCode
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.backend.wire.CallBinding
import com.letta.mobile.data.voice.backend.wire.PersonaPayload
import com.letta.mobile.data.voice.backend.wire.ToolOffer
import com.letta.mobile.data.voice.backend.wire.TurnRole
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The contract WebSocket client against a scripted plugin server that replays the contract's own fixtures: the handshake, the
 * negotiation against the manifest, the binary audio convention, the typed failures, and a dropped socket.
 */
class ContractPluginTest {
    private val received = CopyOnWriteArrayList<String>()
    private var server: EmbeddedServer<*, *>? = null
    private val client = HttpClient(CIO) { install(WebSockets) }

    @AfterTest
    fun stop() {
        client.close()
        server?.stop(0, 0)
    }

    private fun plugin(script: suspend DefaultWebSocketServerSession.() -> Unit): ContractBackendPlugin {
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing { webSocket("/voice-backend/v1", protocol = ContractV1.SUBPROTOCOL) { script() } }
        }
        embedded.start(wait = false)
        server = embedded
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        return ContractBackendPlugin(BackendName("test"), "ws://127.0.0.1:$port/voice-backend/v1", client)
    }

    private fun fixture(name: String) = BackendFixtures.load(name)

    private fun ack(name: String): JsonElement = fixture(name).frames.first { it.type == "hello.ack" }.frame!!

    private suspend fun DefaultWebSocketServerSession.handshake(name: String) {
        received += (incoming.receive() as Frame.Text).readText()
        send(Frame.Text(ack(name).toString()))
    }

    private fun request(opening: String? = null, tools: List<ToolOffer> = emptyList()) = SessionOpen(
        binding = CallBinding("call-1", "agent-1", "conv-1", "r1"),
        agent = AgentIdentity("agent-1", "Juniper"),
        persona = PersonaPayload("Speak briefly.", introduceByName = false),
        context = null, opening = opening, tools = tools,
    )

    @Test
    fun theHandshakeReturnsTheManifestTheHostBudgetsAgainst() = runBlocking {
        val connection = plugin { handshake("handshake-personaplex.json") }.connect()
        assertEquals("personaplex", connection.identity.name)
        assertEquals(375, connection.manifest.context.maxTokens)
        assertEquals("personaplex-2026-12-09", connection.manifest.revision)
        connection.close()
        assertTrue(received.single().contains("\"contract_versions\":[1]"), received.single())
    }

    @Test
    fun aPluginThatAnswersAnotherVersionOrNothingIsRefused() = runBlocking {
        val wrongVersion = plugin {
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(ack("handshake-personaplex.json").toString().replace("\"contract_version\":1", "\"contract_version\":2")))
        }
        assertEquals(BackendErrorCode.UNSUPPORTED_CONTRACT_VERSION, assertFailsWith<BackendFailure> { wrongVersion.connect() }.code)
        val nothing = ContractBackendPlugin(BackendName("down"), "ws://127.0.0.1:1/x", client)
        assertEquals(BackendErrorCode.BACKEND_UNAVAILABLE, assertFailsWith<BackendFailure> { nothing.connect() }.code)
    }

    @Test
    fun sessionOpenNamesOnlyWhatTheManifestOffersAndTheCallRelaysEventsWithTheirStamps() = runBlocking {
        val plugin = plugin {
            handshake("handshake-personaplex.json")
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(fixture("happy-call.json").frames.first { it.type == "session.ready" }.frame.toString()))
            for (step in fixture("happy-call.json").frames.filter { !it.fromHost && it.type !in setOf("session.ready") }) {
                send(Frame.Text(step.frame.toString()))
            }
        }
        val call = withTimeout(5_000) { plugin.connect().open(request(opening = "hello there", tools = listOf(tool()))) }
        val events = withTimeout(5_000) { call.events.toList() }
        val open = received.last()
        assertTrue("\"extensions\":[\"tools\"" in open, open)
        assertTrue("\"reply_to_user_text\"" in open && "\"hello there\"" in open, open)
        assertEquals(BackendEventType.SESSION_READY, events.first().type)
        assertEquals(BackendEventType.ENDED, events.last().type)
        assertTrue(events.filter { it.type == BackendEventType.REPLY_AUDIO }.all { it.tMs != null })
    }

    @Test
    fun aRequestThePluginCannotServeIsRefusedBeforeAnythingIsSent() = runBlocking {
        val noSeed = plugin { handshake("handshake-cascade.json") }
        val connection = noSeed.connect()
        assertEquals(BackendErrorCode.UNSUPPORTED_AUDIO_FORMAT, assertFailsWith<BackendFailure> { connection.open(request()) }.code)
        val personaless = plugin { handshake("handshake-personaplex.json") }.connect()
        val request = SessionOpen(request().binding, request().agent, null, null, null, emptyList())
        assertEquals(BackendErrorCode.INVALID_SESSION_OPEN, assertFailsWith<BackendFailure> { personaless.open(request) }.code)
        assertTrue(received.none { "session.open" in it }, "no session.open was sent: $received")
    }

    @Test
    fun audioIsDroppedUntilReadyAndAnExtensionEventNeverNamedIsNeverSent() = runBlocking {
        val plugin = plugin {
            handshake("handshake-personaplex.json")
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(fixture("happy-call.json").frames.first { it.type == "session.ready" }.frame.toString()))
            for (frame in incoming) received += (frame as Frame.Text).readText()
        }
        val call = plugin.connect().open(request())
        val collected = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reading = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).also {
            it.launch { call.events.collect { event -> if (event.type == BackendEventType.SESSION_READY) collected.complete(Unit) } }
        }
        call.send(BackendEvent(type = BackendEventType.AUDIO_IN, audio = "AAAA"))
        withTimeout(5_000) { collected.await() }
        call.send(BackendEvent(type = BackendEventType.AUDIO_IN, audio = "AAAA"))
        call.send(BackendEvent(type = BackendEventType.INPUT_TEXT, role = TurnRole.USER, text = "typed"))
        call.end(BackendEndReason.CLIENT_END)
        withTimeout(5_000) { while (received.size < 4) kotlinx.coroutines.delay(20) }
        val sent = received.drop(2)
        assertEquals(listOf("audio.in", "end"), sent.map { Regex("\"type\":\"([a-z._]+)\"").find(it)!!.groupValues[1] }, "$sent")
        call.close()
        reading.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aWriteWhoseConditionNoLongerHoldsWhenItsTurnComesIsNeverSent(): Unit = runBlocking {
        val plugin = plugin {
            handshake("handshake-personaplex.json")
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(fixture("happy-call.json").frames.first { it.type == "session.ready" }.frame.toString()))
            for (frame in incoming) received += (frame as Frame.Text).readText()
        }
        val call = plugin.connect().open(request())
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val reading = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).also {
            it.launch { call.events.collect { event -> if (event.type == BackendEventType.SESSION_READY) ready.complete(Unit) } }
        }
        withTimeout(5_000) { ready.await() }
        val overtaken = WriteCondition { false }
        kotlinx.coroutines.withContext(overtaken) { call.send(BackendEvent(type = BackendEventType.AUDIO_IN, audio = "AAAA")) }
        val admitted = WriteCondition { true }
        kotlinx.coroutines.withContext(admitted) { call.send(BackendEvent(type = BackendEventType.AUDIO_IN, audio = "BBBB")) }
        call.end(BackendEndReason.CLIENT_END)
        withTimeout(5_000) { while (received.size < 4) kotlinx.coroutines.delay(20) }
        val sent = received.drop(2)
        assertEquals(listOf("audio.in", "end"), sent.map { Regex("\"type\":\"([a-z._]+)\"").find(it)!!.groupValues[1] }, "$sent")
        assertTrue("BBBB" in sent.first() && overtaken.refused, "only the admitted write went out; the writer learns of the drop")
        call.close()
        reading.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun aSocketThatDropsWithoutEndedEndsTheCallWithAnErrorEnded() = runBlocking {
        val plugin = plugin {
            handshake("handshake-personaplex.json")
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(fixture("happy-call.json").frames.first { it.type == "session.ready" }.frame.toString()))
        }
        val events = withTimeout(5_000) { plugin.connect().open(request()).events.toList() }
        assertEquals(BackendEventType.ENDED, events.last().type)
        assertEquals(BackendEndReason.ERROR, events.last().reason)
    }

    @Test
    fun binaryAudioFollowsItsHeaderAndIsHandedOverAsBase64() = runBlocking {
        val audioOut = "\"audio_out\":{\"formats\":[{\"codec\":\"opus_ogg\",\"sample_rate_hz\":24000,\"channels\":1," +
            "\"frame_samples\":1920,\"native\":true}],\"transport\":"
        val binaryOut = ack("handshake-personaplex.json").toString().replace("$audioOut\"base64\"", "$audioOut\"binary\"")
        assertTrue("\"transport\":\"binary\"" in binaryOut, "the manifest places audio in binary frames")
        val plugin = plugin {
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(binaryOut))
            received += (incoming.receive() as Frame.Text).readText()
            send(Frame.Text(fixture("happy-call.json").frames.first { it.type == "session.ready" }.frame.toString()))
            send(Frame.Text(buildJsonObject {
                put("type", "reply.audio"); put("t_ms", 5); put("response_id", "r"); put("item_id", "a"); put("sample_offset", 0)
                put("samples", 2); put("bytes", 4)
            }.toString()))
            send(Frame.Binary(true, byteArrayOf(1, 2, 3, 4)))
            send(Frame.Text("""{"type":"ended","t_ms":9,"reason":"client_end"}"""))
        }
        val events = withTimeout(5_000) { plugin.connect().open(request()).events.toList() }
        val audio = events.single { it.type == BackendEventType.REPLY_AUDIO }
        assertEquals("AQIDBA==", audio.audio)
        assertEquals(null, audio.bytes)
    }

    private fun tool() = ToolOffer("delegate_to_chat", "Hand off.", JsonObject(emptyMap()))
}
