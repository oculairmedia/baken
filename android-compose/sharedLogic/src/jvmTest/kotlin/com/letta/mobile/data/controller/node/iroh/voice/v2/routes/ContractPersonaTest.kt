package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import com.letta.mobile.data.controller.node.iroh.voice.StoredVoiceSetup
import com.letta.mobile.data.controller.node.iroh.voice.VoiceGrantsReader
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupState
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.ContractBackendPlugin
import com.letta.mobile.data.voice.backend.port.ContractV1
import com.letta.mobile.data.voice.backend.registry.ActiveVoiceBackend
import com.letta.mobile.data.voice.host.HostVoiceGrants
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * What a live call tells a contract plugin in `session.open`: the agent's persona (section 9) and the prepared chat context
 * (section 8), through the real route, the real preparation and the real contract client against a scripted plugin server.
 * The legacy adapter keeps getting its identity from the `baken.live_context.v1` preamble and from nothing else.
 */
class ContractPersonaTest {
    private val frames = CopyOnWriteArrayList<String>()
    private val headers = CopyOnWriteArrayList<String?>()
    private var server: EmbeddedServer<*, *>? = null
    private val client = HttpClient(CIO) { install(WebSockets) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun stop() {
        scope.cancel()
        client.close()
        server?.stop(0, 0)
    }

    private class Chat(val turns: List<Pair<String, String>>, val readDelayMs: Long = 0) : AppServerClient {
        override val events = MutableSharedFlow<AppServerReceivedFrame>(replay = 1)
        val reads = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun agentRetrieve(command: AppServerCommand.AgentRetrieve) = AppServerInboundFrame.AgentRetrieveResponse(
            command.requestId, true, buildJsonObject {
                put("id", command.agentId); put("name", "Lester"); put("description", "A dry-witted travel planner.")
            },
        )

        override suspend fun conversationRetrieve(command: AppServerCommand.ConversationRetrieve) =
            AppServerInboundFrame.ConversationRetrieveResponse(
                command.requestId, true, buildJsonObject {
                    put("id", command.conversationId); put("agent_id", "agent"); put("summary", "Planning a trip to Portugal")
                },
            )

        override suspend fun conversationMessagesList(
            command: AppServerCommand.ConversationMessagesList,
        ): AppServerInboundFrame.ConversationMessagesListResponse {
            reads.incrementAndGet()
            if (readDelayMs > 0) delay(readDelayMs)
            val rows = turns.asReversed().mapIndexed { index, (role, text) ->
                buildJsonObject {
                    put("id", "m${turns.size - index}"); put("role", role)
                    put("content", kotlinx.serialization.json.JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) })))
                }
            }
            return AppServerInboundFrame.ConversationMessagesListResponse(command.requestId, true, JsonArray(rows))
        }

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart) = error("unused")
        override suspend fun input(command: AppServerCommand.Input): Unit = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unused")
    }

    /** Twelve turns that cannot all be quoted in a small budget: the older ones can only be summarised. */
    private val trip = (1..12).map { index ->
        val role = if (index % 2 == 1) "user" else "assistant"
        role to if (role == "user") {
            "Question $index: which neighbourhood in Lisbon suits a week of walking, food markets and quiet evenings, please?"
        } else {
            "Answer $index: Alfama has the viewpoints and the old tram lines, while Campo de Ourique is calmer with good markets."
        }
    }

    /** A contract plugin that answers `hello` with the PersonaPlex manifest ([edit]ed) and records every frame it reads. */
    private fun contractBackend(edit: (String) -> String = { it }): ActiveVoiceBackend {
        val ack = BackendFixtures.load("handshake-personaplex.json").frames.first { it.type == "hello.ack" }.frame!!.toString()
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/voice-backend/v1", protocol = ContractV1.SUBPROTOCOL) {
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        frames += text
                        if (Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content == "hello") {
                            send(Frame.Text(edit(ack)))
                        }
                    }
                }
            }
        }
        embedded.start(wait = false)
        server = embedded
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        return ActiveVoiceBackend(ContractBackendPlugin(BackendName("test"), "ws://127.0.0.1:$port/voice-backend/v1", client))
    }

    /** The adapter behind the shim: records the upgrade's context header and every text frame. */
    private fun legacyUrl(): String {
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/v1/realtime") {
                    headers += call.request.headers["X-Baken-Live-Context"]
                    for (frame in incoming) if (frame is Frame.Text) frames += frame.readText()
                }
            }
        }
        embedded.start(wait = false)
        server = embedded
        return "ws://127.0.0.1:${runBlocking { embedded.engine.resolvedConnectors().first().port }}/v1/realtime"
    }

    private class Outcome(val opened: Boolean, val refusals: List<String>)

    /**
     * Starts a live call as a paired peer with [capabilities] and attaches, as the device's stream does; [revoke] flips after
     * preparation.
     */
    private suspend fun liveCall(
        routes: VoiceLiveRoutes,
        chat: Chat,
        capabilities: Set<String> = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
        revoke: AtomicBoolean? = null,
    ): Outcome {
        val devices = ActiveVoiceDevices().also { it.select("peer", false) }
        val router = AdminRpcRouter()
        val grants = VoiceGrantsReader(
            InMemoryVoiceSetupPersistence(
                VoiceSetupState(setup = StoredVoiceSetup("https://speech.example", grants = HostVoiceGrants(audioForTranscription = true))),
            ),
        )
        routes.register(
            router, devices, AtomicBoolean(), VoiceLiveAppServer(AppServerVoiceConversations(chat)),
            settings = { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }, grants = grants,
        )
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = "peer", pairedDevice = true,
            authorizedAgentIds = setOf("agent"), grantedCapabilities = capabilities,
        )
        context.refreshFromConnection = { context.takeUnless { revoke?.get() == true } }
        val params = buildJsonObject {
            putJsonObject("target") {
                put("agent_id", "agent")
                putJsonObject("focus") { put("agent_id", "agent"); put("conversation_id", "chat") }
            }
        }
        val response = router.dispatch(AdminRpcInvocation("start", HostVoiceV2Wire.LIVE_START, params, context))
        assertTrue(response.contains("\"success\":true"), response)
        if (revoke != null) {
            // Let the preparation finish (it reads the chat twice), then withdraw the peer's authorization before the attach.
            withTimeout(WAIT_MS) { while (chat.reads.get() < 2) delay(POLL_MS) }
            delay(SETTLE_MS)
            revoke.set(true)
        }
        val refusals = mutableListOf<String>()
        val call = withTimeout(WAIT_MS) { routes.openCurrent { refusals += it } }
        return Outcome(call != null, refusals).also { call?.close() }
    }

    private suspend fun sessionOpen(): JsonObject {
        withTimeout(WAIT_MS) { while (frames.none(::isSessionOpen)) delay(POLL_MS) }
        return Json.parseToJsonElement(frames.first(::isSessionOpen)).jsonObject
    }

    private fun isSessionOpen(frame: String) =
        Json.parseToJsonElement(frame).jsonObject["type"]?.jsonPrimitive?.content == "session.open"

    private fun JsonObject.persona() = getValue("persona").jsonObject.getValue("text").jsonPrimitive.content

    private fun JsonObject.turns() = this["context"]?.jsonObject?.get("recent_turns")?.jsonArray.orEmpty()
        .map { it.jsonObject.getValue("text").jsonPrimitive.content }

    private fun JsonObject.summary() = this["context"]?.jsonObject?.get("summary")?.jsonPrimitive?.content

    /** The tokens the plugin's manifest hint estimates for the persona, summary and turns together: what `max_tokens` bounds. */
    private fun JsonObject.estimated(manifestTokens: com.letta.mobile.data.voice.backend.manifest.TokenizerHint): Int =
        manifestTokens.estimateTokens(persona().length + (summary()?.length ?: 0) + turns().sumOf { it.length })

    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    @Test
    fun aContractPluginIsToldWhoTheAgentIsAndWhatTheChatWasAbout() = runBlocking {
        val outcome = liveCall(VoiceLiveRoutes(contractBackend(), scope), Chat(trip))
        val open = sessionOpen()
        assertTrue(outcome.opened, "the call opens on a contract plugin: ${outcome.refusals}")
        assertEquals("Lester", open.getValue("agent").jsonObject.getValue("name").jsonPrimitive.content)
        assertTrue("Lester" in open.persona(), open.persona())
        assertTrue("Don't introduce yourself or say your name unless asked." in open.persona(), open.persona())
        assertEquals("false", open.getValue("persona").jsonObject.getValue("introduce_by_name").jsonPrimitive.content)
        assertTrue("Portugal" in open.summary().orEmpty(), "the summary says what the chat was about: ${open.summary()}")
        assertTrue(open.turns().isNotEmpty() && open.turns().last().startsWith("Answer 12"), "the newest turns are quoted: ${open.turns()}")
        val labelled = open.turns().filter { it.startsWith("User: ") || it.startsWith("Assistant: ") }
        assertTrue(labelled.isEmpty(), "roles are fields, not text: $labelled")
        assertTrue(open.estimated(personaplex.context.tokenizer) <= personaplex.context.maxTokens, "within the manifest's max_tokens")
        assertTrue("alba" !in open.persona().lowercase(), "no engine's default persona leaks in: ${open.persona()}")
    }

    @Test
    fun aPeerWithoutChatReadGetsTheIdentityAndNoTranscript() = runBlocking {
        val chat = Chat(trip)
        val outcome = liveCall(VoiceLiveRoutes(contractBackend(), scope), chat, setOf(IrohPeerCapabilities.CHAT_SEND))
        val open = sessionOpen()
        assertTrue(outcome.opened, "${outcome.refusals}")
        assertEquals(0, chat.reads.get(), "the chat was never read")
        assertTrue("Lester" in open.persona(), open.persona())
        assertNull(open["context"], "no context for a peer that may not read the chat: ${open["context"]}")
    }

    @Test
    fun aPreparationThatTimesOutStillOpensTheCallWithANeutralPersona() = runBlocking {
        val outcome = liveCall(VoiceLiveRoutes(contractBackend(), scope), Chat(trip, readDelayMs = 5_000))
        val open = sessionOpen()
        assertTrue(outcome.opened, "a late handoff never stops a call: ${outcome.refusals}")
        assertTrue(open.persona().isNotBlank() && "Lester" !in open.persona(), "a neutral persona: ${open.persona()}")
        assertTrue("Don't introduce yourself or say your name unless asked." in open.persona(), open.persona())
        assertNull(open["context"])
        assertNull(open.getValue("agent").jsonObject["name"], "no name was learned")
    }

    @Test
    fun aRevokedAuthorizationRefusesTheCallAsTheLegacyPathDoes() = runBlocking {
        val contract = liveCall(VoiceLiveRoutes(contractBackend(), scope), Chat(trip), revoke = AtomicBoolean())
        assertTrue(!contract.opened)
        assertEquals(listOf(liveContextFailureFrame()), contract.refusals)
        assertTrue(frames.none { it.contains("session.open") }, "nothing may reach the plugin: $frames")
        val legacy = liveCall(VoiceLiveRoutes(legacyUrl(), scope), Chat(trip), revoke = AtomicBoolean())
        assertTrue(!legacy.opened)
        assertEquals(contract.refusals, legacy.refusals, "the same code on both paths")
    }

    @Test
    fun aSmallerManifestBudgetShrinksTheContext() = runBlocking {
        liveCall(VoiceLiveRoutes(contractBackend(), scope), Chat(trip))
        val roomy = sessionOpen()
        frames.clear()
        val small = personaplex.context.maxTokens / 2
        val halved = contractBackend { it.replace("\"max_tokens\":${personaplex.context.maxTokens}", "\"max_tokens\":$small") }
        liveCall(VoiceLiveRoutes(halved, scope), Chat(trip))
        val tight = sessionOpen()
        assertTrue(tight.turns().isNotEmpty(), "the smaller budget still quotes something")
        assertTrue(tight.estimated(personaplex.context.tokenizer) <= small, "within the smaller max_tokens ($small)")
        assertTrue(
            tight.turns().sumOf { it.length } + tight.summary().orEmpty().length <
                roomy.turns().sumOf { it.length } + roomy.summary().orEmpty().length,
            "the context shrank with the manifest: ${tight.turns().size} turns vs ${roomy.turns().size}",
        )
    }

    @Test
    fun theLegacyAdapterStillGetsItsIdentityFromThePreambleAlone() = runBlocking {
        val outcome = liveCall(VoiceLiveRoutes(legacyUrl(), scope), Chat(trip))
        assertTrue(outcome.opened, "${outcome.refusals}")
        withTimeout(WAIT_MS) { while (frames.isEmpty()) delay(POLL_MS) }
        assertNotNull(headers.single(), "the binding header is on the upgrade")
        val preamble = Json.parseToJsonElement(frames.first()).jsonObject
        assertEquals("baken.live_context.v1", preamble.getValue("type").jsonPrimitive.content)
        assertEquals("Lester", preamble.getValue("agent_name").jsonPrimitive.content)
        assertTrue("Portugal" in preamble.getValue("summary").jsonPrimitive.content)
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 150L
    }
}
