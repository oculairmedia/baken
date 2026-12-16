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
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AgentMemoryBlocks
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.localBackendMemory
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.ContractBackendPlugin
import com.letta.mobile.data.voice.backend.port.ContractPrompts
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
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
    /** Every server a test started: a test may start several, and each one is stopped. */
    private val servers = CopyOnWriteArrayList<EmbeddedServer<*, *>>()
    private val client = HttpClient(CIO) { install(WebSockets) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun stop() {
        scope.cancel()
        client.close()
        servers.forEach { it.stop(0, 0) }
    }

    /** A chat of [turns], oldest first; [idOf] names the row of turn n (1-based), as the App Server would. */
    private class Chat(
        val turns: List<Pair<String, String>>,
        val readDelayMs: Long = 0,
        val idOf: (Int) -> String = { "m$it" },
    ) : AppServerClient {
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
                    put("id", idOf(turns.size - index)); put("role", role)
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

    /** A receipt belongs to one server, including when a test opens two calls in succession. */
    private class TestBackend(val routes: VoiceLiveRoutes, val received: CompletableDeferred<Unit>)

    /**
     * A contract plugin that answers `hello` with the PersonaPlex manifest ([edit]ed) and records every frame it reads. Before
     * answering the `hello` of its [connection]th socket (0: the manifest read that sizes the context, 1: the call's own open) it
     * waits for [hold].
     */
    private fun contractBackend(
        edit: (String) -> String = { it },
        hold: suspend (connection: Int) -> Unit = {},
    ): TestBackend {
        val received = CompletableDeferred<Unit>()
        val ack = edit(BackendFixtures.load("handshake-personaplex.json").frames.first { it.type == "hello.ack" }.frame!!.toString())
        val connections = AtomicInteger()
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/voice-backend/v1", protocol = ContractV1.SUBPROTOCOL) {
                    val connection = connections.getAndIncrement()
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        frames += text
                        when (Json.parseToJsonElement(text).jsonObject["type"]?.jsonPrimitive?.content) {
                            "hello" -> {
                                hold(connection)
                                send(Frame.Text(ack))
                            }
                            "session.open" -> received.complete(Unit)
                        }
                    }
                }
            }
        }
        embedded.start(wait = false)
        servers += embedded
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        val backend = ActiveVoiceBackend(ContractBackendPlugin(BackendName("test"), "ws://127.0.0.1:$port/voice-backend/v1", client))
        return TestBackend(VoiceLiveRoutes(backend, scope), received)
    }

    /** The adapter behind the shim: records the upgrade's context header and every text frame. */
    private fun legacyBackend(): TestBackend {
        val received = CompletableDeferred<Unit>()
        val embedded = embeddedServer(ServerCIO, port = 0) {
            install(ServerWebSockets)
            routing {
                webSocket("/v1/realtime") {
                    headers += call.request.headers["X-Baken-Live-Context"]
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        frames += frame.readText()
                        received.complete(Unit)
                    }
                }
            }
        }
        embedded.start(wait = false)
        servers += embedded
        val port = runBlocking { embedded.engine.resolvedConnectors().first().port }
        return TestBackend(VoiceLiveRoutes("ws://127.0.0.1:$port/v1/realtime", scope), received)
    }

    private class Outcome(val opened: Boolean, val refusals: List<String>)

    /**
     * Starts a live call as a paired peer with [capabilities] and attaches, as the device's stream does, after [beforeAttach];
     * the peer's authorization is withdrawn from the moment [revoked] is set.
     */
    private suspend fun liveCall(
        backend: TestBackend,
        chat: Chat,
        capabilities: Set<String> = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
        revoked: AtomicBoolean = AtomicBoolean(),
        memory: AgentMemoryBlocks? = null,
        beforeAttach: suspend () -> Unit = {},
    ): Outcome {
        val devices = ActiveVoiceDevices().also { it.select("peer", false) }
        val router = AdminRpcRouter()
        val grants = VoiceGrantsReader(
            InMemoryVoiceSetupPersistence(
                VoiceSetupState(setup = StoredVoiceSetup("https://speech.example", grants = HostVoiceGrants(audioForTranscription = true))),
            ),
        )
        backend.routes.register(
            router, devices, AtomicBoolean(), VoiceLiveAppServer(AppServerVoiceConversations(chat, memory = memory)),
            settings = { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }, grants = grants,
        )
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = "peer", pairedDevice = true,
            authorizedAgentIds = setOf("agent"), grantedCapabilities = capabilities,
        )
        context.refreshFromConnection = { context.takeUnless { revoked.get() } }
        val params = buildJsonObject {
            putJsonObject("target") {
                put("agent_id", "agent")
                putJsonObject("focus") { put("agent_id", "agent"); put("conversation_id", "chat") }
            }
        }
        val response = router.dispatch(AdminRpcInvocation("start", HostVoiceV2Wire.LIVE_START, params, context))
        assertTrue(response.contains("\"success\":true"), response)
        beforeAttach()
        val refusals = mutableListOf<String>()
        val call = withTimeout(WAIT_MS) { backend.routes.openCurrent { refusals += it } }
            ?: return Outcome(false, refusals)
        try {
            // Opening can return with a queued send. Closing now would cancel it before the server reads it.
            withTimeout(WAIT_MS) { backend.received.await() }
            return Outcome(true, refusals)
        } finally {
            call.close()
        }
    }

    /** Lets the preparation finish (it reads the chat twice), then withdraws the peer's authorization before the attach. */
    private suspend fun revokeAfterPreparation(chat: Chat, revoked: AtomicBoolean) {
        withTimeout(WAIT_MS) { while (chat.reads.get() < 2) delay(POLL_MS) }
        delay(SETTLE_MS)
        revoked.set(true)
    }

    private fun sessionOpen(): JsonObject = Json.parseToJsonElement(frames.first(::isSessionOpen)).jsonObject

    private fun isSessionOpen(frame: String) =
        Json.parseToJsonElement(frame).jsonObject["type"]?.jsonPrimitive?.content == "session.open"

    private fun JsonObject.persona() = getValue("persona").jsonObject.getValue("text").jsonPrimitive.content

    private fun JsonObject.closing() = getValue("persona").jsonObject["closing"]?.jsonPrimitive?.content

    private fun JsonObject.turns() = this["context"]?.jsonObject?.get("recent_turns")?.jsonArray.orEmpty()
        .map { it.jsonObject.getValue("text").jsonPrimitive.content }

    private fun JsonObject.summary() = this["context"]?.jsonObject?.get("summary")?.jsonPrimitive?.content

    /** The tokens the plugin's manifest hint estimates for the persona, summary and turns together: what `max_tokens` bounds. */
    private fun JsonObject.estimated(manifestTokens: com.letta.mobile.data.voice.backend.manifest.TokenizerHint): Int =
        manifestTokens.estimateTokens(persona().length + (summary()?.length ?: 0) + turns().sumOf { it.length })

    private val personaplex = BackendFixtures.load("handshake-personaplex.json").manifest()

    @Test
    fun aContractPluginIsToldWhoTheAgentIsAndWhatTheChatWasAbout() = runBlocking {
        val outcome = liveCall(contractBackend(), Chat(trip))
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
        val outcome = liveCall(contractBackend(), chat, setOf(IrohPeerCapabilities.CHAT_SEND))
        val open = sessionOpen()
        assertTrue(outcome.opened, "${outcome.refusals}")
        assertEquals(0, chat.reads.get(), "the chat was never read")
        assertTrue("Lester" in open.persona(), open.persona())
        assertNull(open["context"], "no context for a peer that may not read the chat: ${open["context"]}")
    }

    @Test
    fun aPreparationThatTimesOutStillOpensTheCallWithANeutralPersona() = runBlocking {
        val outcome = liveCall(contractBackend(), Chat(trip, readDelayMs = 5_000))
        val open = sessionOpen()
        assertTrue(outcome.opened, "a late handoff never stops a call: ${outcome.refusals}")
        assertTrue(open.persona().isNotBlank() && "Lester" !in open.persona(), "a neutral persona: ${open.persona()}")
        assertTrue("Don't introduce yourself or say your name unless asked." in open.persona(), open.persona())
        assertNull(open["context"])
        assertNull(open.getValue("agent").jsonObject["name"], "no name was learned")
    }

    @Test
    fun aRevokedAuthorizationRefusesTheCallAsTheLegacyPathDoes() = runBlocking {
        val contractChat = Chat(trip)
        val contractRevoked = AtomicBoolean()
        val contract = liveCall(contractBackend(), contractChat, revoked = contractRevoked) {
            revokeAfterPreparation(contractChat, contractRevoked)
        }
        assertTrue(!contract.opened)
        assertEquals(listOf(liveContextFailureFrame()), contract.refusals)
        assertTrue(frames.none { it.contains("session.open") }, "nothing may reach the plugin: $frames")
        val legacyChat = Chat(trip)
        val legacyRevoked = AtomicBoolean()
        val legacy = liveCall(legacyBackend(), legacyChat, revoked = legacyRevoked) {
            revokeAfterPreparation(legacyChat, legacyRevoked)
        }
        assertTrue(!legacy.opened)
        assertEquals(contract.refusals, legacy.refusals, "the same code on both paths")
    }

    @Test
    fun aChatThatLapsesDuringThePluginHandshakeIsNotSentButTheIdentityIs() = runBlocking {
        // The call's own handshake outlasts the chat's freshness window: the chat may no longer go out when session.open does.
        val backend = contractBackend(hold = { connection -> if (connection == 1) delay(CHAT_LAPSE_MS) })
        val outcome = liveCall(backend, Chat(trip))
        val open = sessionOpen()
        assertTrue(outcome.opened, "an authorized peer's call still opens: ${outcome.refusals}")
        assertNull(open["context"], "no chat once its release lapsed before session.open was sent: ${open["context"]}")
        assertTrue("Lester" in open.persona(), "the identity still goes out: ${open.persona()}")
        assertEquals("Lester", open.getValue("agent").jsonObject.getValue("name").jsonPrimitive.content)
    }

    @Test
    fun anAuthorizationRevokedDuringThePluginHandshakeRefusesTheCall() = runBlocking {
        val revoked = AtomicBoolean()
        val backend = contractBackend(hold = { connection -> if (connection == 1) revoked.set(true) })
        val outcome = liveCall(backend, Chat(trip), revoked = revoked)
        assertTrue(!outcome.opened, "a revoked peer's call does not open")
        assertEquals(listOf(liveContextFailureFrame()), outcome.refusals, "the legacy path's refusal")
        delay(SETTLE_MS)
        assertTrue(frames.none(::isSessionOpen), "no session.open may reach the plugin: $frames")
    }

    @Test
    fun anAuthorizationRevokedDuringTheManifestReadRefusesTheCallInsteadOfOpeningItNeutral() = runBlocking {
        val revoked = AtomicBoolean()
        val reading = CompletableDeferred<Unit>()
        val revokedNow = CompletableDeferred<Unit>()
        val backend = contractBackend(
            hold = { connection ->
                if (connection == 0) {
                    reading.complete(Unit)
                    revokedNow.await()
                }
            },
        )
        val outcome = liveCall(backend, Chat(trip), revoked = revoked) {
            // The preparation is waiting on the manifest; the peer loses its authorization before the context is prepared.
            withTimeout(WAIT_MS) { reading.await() }
            revoked.set(true)
            revokedNow.complete(Unit)
        }
        assertTrue(!outcome.opened, "a revoked peer's call does not open as a neutral call")
        assertEquals(listOf(liveContextFailureFrame()), outcome.refusals, "the legacy path's refusal")
        delay(SETTLE_MS)
        assertTrue(frames.none(::isSessionOpen), "no session.open may reach the plugin: $frames")
    }

    /**
     * The AmphionLive plugin's own manifest numbers (`tools/voice-amphionlive/amphion_plugin/manifest.py`, read from the live
     * plugin's `hello.ack` on 2026-12-10): `max_tokens` 2750, `max_chars` 11000, an approximate tokenizer at 4.0 chars per token
     * with a 0.25 margin.
     */
    private fun amphionSized(ack: String): String {
        val root = Json.parseToJsonElement(ack).jsonObject
        val manifest = root.getValue("manifest").jsonObject
        val context = buildJsonObject {
            put("max_tokens", AMPHION_MAX_TOKENS); put("max_chars", AMPHION_MAX_CHARS)
            putJsonObject("tokenizer") { put("family", "approximate"); put("approx_chars_per_token", 4.0); put("estimate_margin", 0.25) }
        }
        return JsonObject(root + ("manifest" to JsonObject(manifest + ("context" to context)))).toString()
    }

    private val amphion = com.letta.mobile.data.voice.backend.manifest.TokenizerHint(
        "approximate", approxCharsPerToken = 4.0, estimateMargin = 0.25,
    )

    private fun JsonObject.tokenEstimate() = this["context"]?.jsonObject?.get("token_estimate")?.jsonPrimitive?.content?.toInt() ?: 0

    @Test
    fun anAmphionLiveSizedCallCarriesTheChatSummaryAndRecentTurns() = runBlocking {
        val outcome = liveCall(contractBackend(edit = ::amphionSized), Chat(trip))
        val open = sessionOpen()
        assertTrue(outcome.opened, "${outcome.refusals}")
        assertNotNull(open["context"], "an AmphionLive-sized manifest leaves room for the chat")
        assertTrue(open.tokenEstimate() > 0, "tokens > 0: ${open["context"]}")
        assertTrue("Portugal" in open.summary().orEmpty(), "the summary: ${open.summary()}")
        assertTrue(open.turns().isNotEmpty() && open.turns().last().startsWith("Answer 12"), "the recent turns: ${open.turns()}")
        assertTrue(open.estimated(amphion) <= AMPHION_MAX_TOKENS, "within the manifest's max_tokens")
    }

    /**
     * The chat the AmphionLive calls of 2026-12-10 read: the App Server names the second text part of one stored reply (a reply
     * that followed its reasoning or a tool call) `<row id>:assistant:<part>`. Such a chat must not lose its whole handoff.
     */
    @Test
    fun aChatWhoseRepliesTheAppServerSplitIntoPartsStillReachesAnAmphionLiveSizedCall() = runBlocking {
        val split = Chat(trip) { n ->
            if (n % 4 == 0) "ui-msg-3b5e6441-3dfc-440d-9a64-f4b77e5$n:assistant:1" else "ui-msg-6e0c1f2a-9f15-$n"
        }
        val outcome = liveCall(contractBackend(edit = ::amphionSized), split)
        val open = sessionOpen()
        assertTrue(outcome.opened, "${outcome.refusals}")
        assertNotNull(open["context"], "the chat's handoff is not dropped for the App Server's own row ids")
        assertTrue(open.tokenEstimate() > 0, "tokens > 0: ${open["context"]}")
        assertTrue(open.turns().any { it.startsWith("Answer 12") }, "the split reply is quoted: ${open.turns()}")
        assertTrue(open.turns().none { "ui-msg" in it }, "row ids never reach the plugin: ${open.turns()}")
    }

    @Test
    fun aSmallerManifestBudgetShrinksTheContext() = runBlocking {
        liveCall(contractBackend(), Chat(trip))
        val roomy = sessionOpen()
        frames.clear()
        val small = personaplex.context.maxTokens / 2
        val halved = contractBackend(edit = { it.replace("\"max_tokens\":${personaplex.context.maxTokens}", "\"max_tokens\":$small") })
        liveCall(halved, Chat(trip))
        val tight = sessionOpen()
        assertTrue(tight.turns().isNotEmpty(), "the smaller budget still quotes something")
        assertTrue(tight.estimated(personaplex.context.tokenizer) <= small, "within the smaller max_tokens ($small)")
        assertTrue(
            tight.turns().sumOf { it.length } + tight.summary().orEmpty().length <
                roomy.turns().sumOf { it.length } + roomy.summary().orEmpty().length,
            "the context shrank with the manifest: ${tight.turns().size} turns vs ${roomy.turns().size}",
        )
    }

    /** A memfs holding [blocks] (label to file text) for the agent `agent`, as the letta-code local backend stores them. */
    private fun memfs(blocks: Map<String, String>): AgentMemoryBlocks {
        val root = java.nio.file.Files.createTempDirectory("contract-persona-memfs").toFile().apply { deleteOnExit() }
        val system = root.resolve("memfs/agent/memory/system").apply { mkdirs() }
        blocks.forEach { (label, text) -> system.resolve("$label.md").writeText(text) }
        roots += root
        return localBackendMemory(root)
    }

    private val roots = CopyOnWriteArrayList<java.io.File>()

    @AfterTest
    fun removeMemfs() {
        roots.forEach { it.deleteRecursively() }
    }

    @Test
    fun aPersonaBlockInMemoryIsWhatTheVoiceIsToldWithItsFrontMatterStripped() = runBlocking {
        val memory = memfs(
            mapOf(
                "persona" to "---\ndescription: The persona.\n---\nI'm Lester. I plan trips and I keep my answers dry and short.",
                "human" to "The user is Sam, who lives in Porto.",
            ),
        )
        val outcome = liveCall(contractBackend(edit = ::amphionSized), Chat(trip), memory = memory)
        val open = sessionOpen()
        assertTrue(outcome.opened, "${outcome.refusals}")
        val persona = open.persona()
        assertTrue("I'm Lester. I plan trips and I keep my answers dry and short." in persona, persona)
        assertTrue("description:" !in persona && "---" !in persona, "front matter stripped: $persona")
        assertTrue("Sam" !in persona && "Porto" !in persona, "the human block is never the identity: $persona")
        assertTrue(ContractPrompts.OWN_WORDS in persona, "framed as the voice itself: $persona")
        assertTrue(ContractPrompts.NO_INTRODUCTION in persona, persona)
        assertEquals("false", open.getValue("persona").jsonObject.getValue("introduce_by_name").jsonPrimitive.content)
        assertNotNull(open["context"], "the chat still goes out beside the persona")
    }

    @Test
    fun anAgentNamedWhoIAmBlockIsChosenAndAPersonaLongerThanItsShareIsTrimmedAndTheChatShrinks() = runBlocking {
        val first = liveCall(contractBackend(edit = ::amphionSized), Chat(longTrip))
        assertTrue(first.opened, "${first.refusals}")
        val oneLine = sessionOpen()
        frames.clear()
        val memory = memfs(
            mapOf(
                "lester" to PersonaMemoryTest.MERIDIAN.replace("Meri", "Lester") + "\n\n" + PersonaMemoryTest.LONG_TAIL,
                "human" to "---\ndescription: Who I am talking to.\n---\nSam lives in Porto.",
            ),
        )
        val outcome = liveCall(contractBackend(edit = ::amphionSized), Chat(longTrip), memory = memory)
        assertTrue(outcome.opened, "${outcome.refusals}")
        val open = sessionOpen()
        val persona = open.persona()
        assertTrue(persona.contains("I'm Lester. Lesterdian when it's formal."), persona)
        assertTrue("Porto" !in persona, "human.md is never included: $persona")
        assertTrue("Playbook line 40" !in persona, "the later sections are cut: $persona")
        val share = AMPHION_MAX_TOKENS * ContractPrompts.PERSONA_SHARE_PERCENT / 100
        assertTrue(amphion.estimateTokens(persona.length) <= share, "the persona stays within its share: ${persona.length} chars")
        assertTrue(persona.length <= AMPHION_MAX_CHARS * ContractPrompts.PERSONA_SHARE_PERCENT / 100)
        val chars = persona.length + open.summary().orEmpty().length + open.turns().sumOf { it.length }
        assertTrue(open.estimated(amphion) <= AMPHION_MAX_TOKENS, "the whole stays within max_tokens: ${open.estimated(amphion)}")
        assertTrue(chars <= AMPHION_MAX_CHARS, "the whole stays within max_chars: $chars")
        assertTrue(open.tokenEstimate() <= AMPHION_MAX_TOKENS && open.tokenEstimate() > 0, "token_estimate: ${open.tokenEstimate()}")
        // The handoff is composed against what the persona actually sent leaves: fewer recent turns are quoted. (The summary is
        // not monotone in the budget: a smaller budget lowers the composer's gist threshold, so it may summarise more.)
        assertTrue(
            open.turns().size < oneLine.turns().size,
            "the chat's room shrinks by the persona sent: ${open.turns().size} turns vs ${oneLine.turns().size}; persona ${persona.length}",
        )
        assertTrue(open.turns().isNotEmpty(), "the chat still goes out")
    }

    @Test
    fun anIdentityBlockInMemoryOpensThePersonaAndClosesTheInstructions() = runBlocking {
        val memory = memfs(
            mapOf(
                "identity" to "---\ndescription: Who I am, in short.\n---\nI'm Lester. I plan trips. If asked who I am, I say Lester.",
                "persona" to "I'm Lester. I plan trips and I keep my answers dry and short.",
                "human" to "The user is Sam, who lives in Porto.",
            ),
        )
        val outcome = liveCall(contractBackend(edit = ::amphionSized), Chat(longTrip), memory = memory)
        assertTrue(outcome.opened, "${outcome.refusals}")
        val open = sessionOpen()
        val identity = "I'm Lester. I plan trips. If asked who I am, I say Lester."
        assertTrue(open.persona().startsWith(identity + "\n\n" + ContractPrompts.OWN_WORDS), open.persona())
        assertEquals(identity, open.closing(), "the identity block closes the instructions")
        assertTrue("Porto" !in open.persona() + open.closing(), "the human block is never the identity")
        val chars = open.persona().length + open.closing().orEmpty().length + open.summary().orEmpty().length +
            open.turns().sumOf { it.length }
        assertTrue(amphion.estimateTokens(chars) <= AMPHION_MAX_TOKENS, "the whole, closing included, fits: $chars chars")
        assertTrue(chars <= AMPHION_MAX_CHARS, "the whole, closing included, fits max_chars: $chars")
        assertEquals(amphion.estimateTokens(chars), open.tokenEstimate(), "token_estimate counts the closing")
        assertTrue(open.turns().isNotEmpty(), "the chat still goes out")
    }

    @Test
    fun theLegacyAdapterNeverSeesTheIdentityBlock() = runBlocking {
        val memory = memfs(mapOf("identity" to "I'm Lester, the identity block. I plan trips."))
        val outcome = liveCall(legacyBackend(), Chat(trip), memory = memory)
        assertTrue(outcome.opened, "${outcome.refusals}")
        val preamble = Json.parseToJsonElement(frames.first()).jsonObject
        assertEquals("A dry-witted travel planner.", preamble.getValue("persona").jsonPrimitive.content)
        assertTrue(frames.none { "the identity block" in it }, "the identity block never reaches the legacy adapter: $frames")
    }

    @Test
    fun withoutAPersonaBlockTheVoiceKeepsTodaysDescriptionLine() = runBlocking {
        val memory = memfs(mapOf("human" to "---\ndescription: Who I am talking to.\n---\nSam.", "notes" to "Trip notes."))
        liveCall(contractBackend(edit = ::amphionSized), Chat(trip), memory = memory)
        assertEquals(
            "You are Lester, speaking with the user by voice. A dry-witted travel planner. ${ContractPrompts.NO_INTRODUCTION}",
            sessionOpen().persona(),
        )
    }

    @Test
    fun theLegacyAdapterKeepsItsOneLinePersonaWhenTheAgentHasAPersonaBlock() = runBlocking {
        val memory = memfs(mapOf("persona" to "I'm Lester. A long first-person persona that the pinned prompt cannot take."))
        val outcome = liveCall(legacyBackend(), Chat(trip), memory = memory)
        assertTrue(outcome.opened, "${outcome.refusals}")
        val preamble = Json.parseToJsonElement(frames.first()).jsonObject
        assertEquals("A dry-witted travel planner.", preamble.getValue("persona").jsonPrimitive.content)
        assertTrue(frames.none { "first-person persona" in it }, "the persona block never reaches the legacy adapter: $frames")
    }

    /** A chat long enough to fill an AmphionLive-sized budget, so a larger persona visibly costs it room. */
    private val longTrip = (1..60).map { index ->
        val role = if (index % 2 == 1) "user" else "assistant"
        role to "Turn $index: " + "we compared trams, markets, viewpoints and quiet evenings in Lisbon and Porto. ".repeat(4)
    }

    @Test
    fun theLegacyAdapterStillGetsItsIdentityFromThePreambleAlone() = runBlocking {
        val outcome = liveCall(legacyBackend(), Chat(trip))
        assertTrue(outcome.opened, "${outcome.refusals}")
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
        const val AMPHION_MAX_TOKENS = 2750
        const val AMPHION_MAX_CHARS = 11000

        /** Longer than the chat's one-second freshness window: what the held handshake costs the chat. */
        const val CHAT_LAPSE_MS = 1_200L
    }
}
