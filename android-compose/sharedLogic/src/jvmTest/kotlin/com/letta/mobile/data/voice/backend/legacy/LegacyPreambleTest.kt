package com.letta.mobile.data.voice.backend.legacy

import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.LegacyPreamble
import com.letta.mobile.data.voice.backend.port.PreambleRejected
import com.letta.mobile.data.voice.backend.port.SessionOpen
import com.letta.mobile.data.voice.backend.wire.AgentIdentity
import com.letta.mobile.data.voice.backend.wire.CallBinding
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The silent-context handshake the legacy adapter reads, through the real client socket: the binding header on the upgrade,
 * the context frame first, the seed after it, and a refused call when the frame cannot be queued. This is the only path that
 * tells the deployed adapter who the voice is and what the chat was about, so losing any part of it is silent in production.
 */
class LegacyPreambleTest {
    private val headers = CopyOnWriteArrayList<String?>()
    private val frames = CopyOnWriteArrayList<String>()
    private val closed = CompletableDeferred<Unit>()
    private var server: EmbeddedServer<*, *>? = null
    private val client = HttpClient(CIO) { install(WebSockets) }

    @AfterTest
    fun stop() {
        client.close()
        server?.stop(0, 0)
    }

    /** An adapter that records the upgrade's context header and every text frame, in order, until the socket closes. */
    private fun adapter(): LegacyRealtimeBackend {
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/v1/realtime") {
                    headers += call.request.headers[CONTEXT_HEADER]
                    try {
                        for (frame in incoming) if (frame is Frame.Text) frames += frame.readText()
                    } finally {
                        closed.complete(Unit)
                    }
                }
            }
        }
        embedded.start(wait = false)
        server = embedded
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        return LegacyRealtimeBackend(BackendName("personaplex"), "ws://127.0.0.1:$port/v1/realtime", client)
    }

    private fun request(preamble: LegacyPreamble?, opening: String? = null) = SessionOpen(
        binding = CallBinding("call-1", "agent-1", "chat-1", REVISION),
        agent = AgentIdentity("agent-1"),
        persona = null,
        context = null,
        opening = opening,
        tools = emptyList(),
        legacyPreamble = preamble,
    )

    private fun sending(frame: String) = LegacyPreamble(BINDING) { outgoing -> outgoing.trySend(Frame.Text(frame)).isSuccess }

    private suspend fun awaitFrames(count: Int): List<String> {
        withTimeout(WAIT_MS) { while (frames.size < count) delay(POLL_MS) }
        return frames.toList()
    }

    private fun type(frame: String) = Json.parseToJsonElement(frame).jsonObject["type"]?.jsonPrimitive?.content

    @Test
    fun theUpgradeCarriesTheBindingAndTheContextFrameIsTheFirstThingTheAdapterReads() = runBlocking {
        val call = adapter().connect().open(request(sending(CONTEXT_FRAME)))
        val got = awaitFrames(1)
        assertEquals(listOf<String?>(BINDING), headers.toList())
        assertEquals(CONTEXT_FRAME, got.first())
        call.close()
    }

    @Test
    fun onASeededCallTheSeedFollowsTheContextFrame() = runBlocking {
        val call = adapter().connect().open(request(sending(CONTEXT_FRAME), opening = "seed words"))
        val got = awaitFrames(2)
        assertEquals(listOf("baken.live_context.v1", "conversation.item.create"), got.map(::type))
        assertTrue("seed words" in got[1], got[1])
        call.close()
    }

    @Test
    fun withoutAPreambleThereIsNoHeaderAndNoContextFrame() = runBlocking {
        val call = adapter().connect().open(request(preamble = null, opening = "seed words"))
        val got = awaitFrames(1)
        assertEquals(1, headers.size)
        assertNull(headers.single())
        assertEquals(listOf("conversation.item.create"), got.map(::type))
        call.close()
    }

    @Test
    fun aPreambleThatCannotBeQueuedRefusesTheCallAndClosesTheSocket() = runBlocking<Unit> {
        val backend = adapter()
        val refused = LegacyPreamble(BINDING) { false }
        assertFailsWith<PreambleRejected> { backend.connect().open(request(refused, opening = "seed words")) }
        assertTrue(withTimeoutOrNull(WAIT_MS) { closed.await() } != null, "the adapter socket was left open")
        assertTrue(frames.isEmpty(), "nothing may reach the adapter on a refused call: $frames")
    }

    private companion object {
        const val CONTEXT_HEADER = "X-Baken-Live-Context"
        const val REVISION = "rev-7"
        const val BINDING = "call-1:agent-1:chat-1:$REVISION"
        const val CONTEXT_FRAME = """{"type":"baken.live_context.v1","call":"call-1","agent":"agent-1",""" +
            """"conversation":"chat-1","revision":"rev-7","agent_name":"Lester"}"""
        const val WAIT_MS = 5_000L
        const val POLL_MS = 10L
    }
}
