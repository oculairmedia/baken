package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import com.letta.mobile.data.controller.node.iroh.voice.StoredVoiceSetup
import com.letta.mobile.data.controller.node.iroh.voice.VoiceGrantsReader
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupState
import com.letta.mobile.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceCallJournal
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallRecord
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceSpeaker
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerInputPayload
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.voice.backend.BackendFixtures
import com.letta.mobile.data.voice.backend.legacy.FakeBackendCall
import com.letta.mobile.data.voice.backend.manifest.PartyIdentity
import com.letta.mobile.data.voice.backend.port.BackendCall
import com.letta.mobile.data.voice.backend.port.BackendConnection
import com.letta.mobile.data.voice.backend.port.BackendName
import com.letta.mobile.data.voice.backend.port.ContextRelease
import com.letta.mobile.data.voice.backend.port.PreambleRejected
import com.letta.mobile.data.voice.backend.port.SessionOpen
import com.letta.mobile.data.voice.backend.port.VoiceBackendPlugin
import com.letta.mobile.data.voice.backend.registry.ActiveVoiceBackend
import com.letta.mobile.data.voice.backend.wire.BackendEndReason
import com.letta.mobile.data.voice.backend.wire.BackendEvent
import com.letta.mobile.data.voice.backend.wire.BackendEventType
import com.letta.mobile.data.voice.host.HostVoiceGrants
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceAgentId
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import com.letta.mobile.data.voice.host.v2.live.ResponseStatus
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgement
import com.letta.mobile.data.voice.host.v2.turn.VoiceJudgementRequest
import com.letta.mobile.data.voice.host.v2.turn.VoiceProbability
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.NoHandle
import computer.iroh.RecvStream
import computer.iroh.SendStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * A live voice call is journaled into the agent's conversation: what the person said and what the voice said back, in order and
 * marked as a voice call, written once when the call ends or drops, only for a peer that may read that conversation, and read
 * back by the next call's handoff as turns. Exercised through the real route, relay, journal writer and handoff preparation; only
 * the App Server, the plugin and the device's QUIC stream are fakes.
 */
class VoiceCallJournalTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun stop() = scope.cancel()

    /**
     * The App Server as the journal and the handoff see it, with the real client's preconditions: an input needs a `request_id`
     * to be acknowledged, and only a conversation the agent owns takes one. An accepted input becomes the conversation's next user
     * row, and (it is a turn on letta-code 0.34.70) the agent's reply after it, "Noted.", as the journal asks.
     */
    private class Server : AppServerClient {
        override val events = MutableSharedFlow<AppServerReceivedFrame>(replay = 1)
        val inputs = CopyOnWriteArrayList<AppServerCommand.Input>()
        val runtimeStarts = AtomicInteger()
        private val rows = CopyOnWriteArrayList<JsonObject>()

        override suspend fun inputAwaitingAcceptance(command: AppServerCommand.Input): AppServerInboundFrame.InputAccepted {
            val requestId = requireNotNull(command.requestId) { "input requires request_id to await input_accepted." }
            val owned = command.runtime.agentId == AGENT && command.runtime.conversationId == CHAT
            if (owned) {
                inputs += command
                val message = (command.payload as AppServerInputPayload.CreateMessage).messages.single()
                rows += row("u${rows.size}", message.role, (message.content as JsonPrimitive).content)
                rows += row("a${rows.size}", "assistant", "Noted.")
            }
            return AppServerInboundFrame.InputAccepted(requestId, command.runtime, owned, if (owned) "queued" else null)
        }

        override suspend fun agentRetrieve(command: AppServerCommand.AgentRetrieve) = AppServerInboundFrame.AgentRetrieveResponse(
            command.requestId, true, buildJsonObject { put("id", command.agentId); put("name", "Lester") },
        )

        override suspend fun conversationRetrieve(command: AppServerCommand.ConversationRetrieve) =
            AppServerInboundFrame.ConversationRetrieveResponse(
                command.requestId, true, buildJsonObject { put("id", command.conversationId); put("agent_id", AGENT) },
            )

        override suspend fun conversationMessagesList(command: AppServerCommand.ConversationMessagesList) =
            AppServerInboundFrame.ConversationMessagesListResponse(command.requestId, true, JsonArray(rows.asReversed().toList()))

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse {
            runtimeStarts.incrementAndGet()
            error("the journal never starts a runtime")
        }
        override suspend fun input(command: AppServerCommand.Input): Unit = error("the journal awaits its acknowledgement")
        override suspend fun sync(command: AppServerCommand.Sync) = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage) = error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc) = error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unused")

        private fun row(id: String, role: String, text: String) = buildJsonObject {
            put("id", id); put("role", role)
            put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", text) })))
        }
    }

    /** A contract plugin whose every call is a [FakeBackendCall] the test scripts; [opened] is every `session.open` asked for. */
    private class Plugin : VoiceBackendPlugin {
        override val name = BackendName("test")
        val opened = CopyOnWriteArrayList<SessionOpen>()
        val calls = CopyOnWriteArrayList<FakeBackendCall>()

        override suspend fun connect(): BackendConnection = object : BackendConnection {
            override val identity = PartyIdentity("fake", "1")
            override val manifest = BackendFixtures.load("handshake-personaplex.json").manifest()
            override suspend fun open(request: SessionOpen): BackendCall {
                // As the contract client does: a call whose context may no longer go out at all is not opened.
                if (request.release?.invoke() == ContextRelease.NOTHING) throw PreambleRejected()
                opened += request
                return FakeBackendCall().also { calls += it }
            }
            override fun close() = Unit
        }
    }

    /** The device's side of the call's QUIC stream: it sends nothing until it [hangUp]s or [drop]s, and reads what it is sent. */
    private class Device {
        val shown = CopyOnWriteArrayList<ByteArray>()
        private val gone = CompletableDeferred<Boolean>()

        fun hangUp() { gone.complete(false) }
        fun drop() { gone.complete(true) }

        private val send = object : SendStream(NoHandle) {
            override suspend fun writeAll(buf: ByteArray) { shown += buf }
            override fun close() = Unit
        }
        private val recv = object : RecvStream(NoHandle) {
            override suspend fun read(sizeLimit: UInt): ByteArray =
                if (gone.await()) throw IOException("connection lost") else ByteArray(0)
            override fun close() = Unit
        }
        val connection = object : Connection(NoHandle) {
            override suspend fun acceptBi(): BiStream = object : BiStream(NoHandle) {
                override fun send(): SendStream = send
                override fun recv(): RecvStream = recv
                override fun close() = Unit
            }
            override fun close() = Unit
        }
    }

    private class Host(val routes: VoiceLiveRoutes, val router: AdminRpcRouter, val context: AdminRpcRequestContext)

    private fun host(server: Server, plugin: Plugin, capabilities: Set<String>): Host {
        val routes = VoiceLiveRoutes(ActiveVoiceBackend(plugin), scope)
        val devices = ActiveVoiceDevices().also { it.select(PEER, false) }
        val router = AdminRpcRouter()
        val grants = VoiceGrantsReader(
            InMemoryVoiceSetupPersistence(
                VoiceSetupState(setup = StoredVoiceSetup("https://speech.example", grants = HostVoiceGrants(audioForTranscription = true))),
            ),
        )
        routes.register(
            router, devices, AtomicBoolean(),
            VoiceLiveAppServer(AppServerVoiceConversations(server), journal = AppServerVoiceCallJournal(server)),
            settings = { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }, grants = grants,
        )
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = PEER, pairedDevice = true,
            authorizedAgentIds = setOf(AGENT), grantedCapabilities = capabilities,
        )
        context.refreshFromConnection = { context }
        return Host(routes, router, context)
    }

    /** Starts a call focused on the chat, attaches the device, lets the plugin [speak], and ends the call as [end] does. */
    private suspend fun call(
        host: Host,
        plugin: Plugin,
        speak: (FakeBackendCall) -> Unit,
        lastWords: String,
        end: (Device, FakeBackendCall) -> Unit,
    ) {
        val params = buildJsonObject {
            putJsonObject("target") {
                put("agent_id", AGENT)
                putJsonObject("focus") { put("agent_id", AGENT); put("conversation_id", CHAT) }
            }
        }
        val response = host.router.dispatch(AdminRpcInvocation("start", HostVoiceV2Wire.LIVE_START, params, host.context))
        assertTrue(response.contains("\"success\":true"), response)
        val device = Device()
        val before = plugin.calls.size
        val attached = scope.async { runCatching { host.routes.accept(device.connection, TransportPeerId(PEER)) } }
        withTimeout(WAIT_MS) { while (plugin.calls.size == before) delay(POLL_MS) }
        val backend = plugin.calls.last()
        speak(backend)
        // Every scripted event was relayed once the device was shown the last words.
        withTimeout(WAIT_MS) { while (device.shown.none { lastWords in it.decodeToString() }) delay(POLL_MS) }
        end(device, backend)
        withTimeout(WAIT_MS) { attached.await() }
    }

    private fun hangUp(device: Device, backend: FakeBackendCall) {
        backend.push(BackendEvent(type = BackendEventType.ENDED, tMs = 99, reason = BackendEndReason.CLIENT_END))
        device.hangUp()
    }

    private val drop = { device: Device, _: FakeBackendCall -> device.drop() }

    private fun FakeBackendCall.userSays(item: String, words: String, at: Long) {
        push(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = at, itemId = item))
        push(BackendEvent(type = BackendEventType.USER_SPEECH_ENDED, tMs = at + 1, itemId = item))
        push(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = at + 2, itemId = item, text = words))
    }

    private fun FakeBackendCall.voiceSays(response: String, item: String, words: List<String>, at: Long, done: Boolean = true) {
        push(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = at, responseId = response, itemId = item))
        words.forEach { delta ->
            push(BackendEvent(type = BackendEventType.REPLY_TEXT, tMs = at + 1, responseId = response, itemId = item, delta = delta))
        }
        if (done) {
            push(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = at + 2, responseId = response, itemId = item,
                    status = ResponseStatus.COMPLETED, text = words.joinToString(""),
                ),
            )
        }
    }

    private fun twoTurns(backend: FakeBackendCall) {
        backend.userSays("item-u1", "What did we decide about Lisbon?", 10)
        backend.voiceSays("resp-1", "item-a1", listOf("Alfama, ", "for the viewpoints."), 20)
        backend.userSays("item-u2", "And the dates?", 30)
        backend.voiceSays("resp-2", "item-a2", listOf("The second week ", "of May."), 40)
    }

    private suspend fun awaitInputs(server: Server, count: Int) = withTimeout(WAIT_MS) { while (server.inputs.size < count) delay(POLL_MS) }

    private val readAndSend = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND)

    @Test
    fun aCallWithTwoTurnsEachWritesOneVoiceMarkedJournalEntryToItsConversationInOrder() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        call(host(server, plugin, readAndSend), plugin, ::twoTurns, LAST_WORDS, ::hangUp)
        awaitInputs(server, 1)
        delay(SETTLE_MS)
        val input = server.inputs.single()
        assertEquals(CHAT, input.runtime.conversationId, "the call's own conversation")
        assertEquals(AGENT, input.runtime.agentId)
        val message = (input.payload as AppServerInputPayload.CreateMessage).messages.single()
        val id = message.clientMessageId.orEmpty()
        assertTrue(id.startsWith(VoiceCallRecord.MESSAGE_PREFIX), "marked as a voice call: $id")
        val text = (message.content as JsonPrimitive).content
        assertTrue(text.startsWith("<${VoiceCallRecord.TAG} "), text)
        val lines = assertNotNull(VoiceCallRecord.linesIn(text), text)
        assertEquals(
            listOf(
                VoiceSpeaker.USER to "What did we decide about Lisbon?",
                VoiceSpeaker.VOICE to "Alfama, for the viewpoints.",
                VoiceSpeaker.USER to "And the dates?",
                VoiceSpeaker.VOICE to "The second week of May.",
            ),
            lines.map { it.speaker to it.text },
        )
        assertTrue(lines.none { it.interrupted }, "$lines")
    }

    /**
     * letta-code 0.34.70 has no way to add a message without a turn (the writer's comment has the evidence), so the call is filed
     * as exactly one marked input the agent is told to file without answering: no runtime is started, nothing is listened to,
     * interactive tools are left out, and the instruction says not to reply.
     */
    @Test
    fun theJournalIsExactlyOneMarkedInputThatStartsNoRuntimeAndAsksForNoAnswer() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        call(host(server, plugin, readAndSend), plugin, ::twoTurns, LAST_WORDS, ::hangUp)
        awaitInputs(server, 1)
        delay(SETTLE_MS)
        assertEquals(1, server.inputs.size, "one write per call")
        assertEquals(0, server.runtimeStarts.get(), "no runtime is started")
        val payload = server.inputs.single().payload as AppServerInputPayload.CreateMessage
        assertEquals(true, payload.excludeInteractiveTools, "a headless input: no question can be put to the person")
        val text = (payload.messages.single().content as JsonPrimitive).content
        assertTrue(VoiceCallRecord.INSTRUCTION in text && "do not reply" in text, text)
    }

    @Test
    fun aPeerWithoutChatReadHasNothingWritten() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        call(host(server, plugin, setOf(IrohPeerCapabilities.CHAT_SEND)), plugin, ::twoTurns, LAST_WORDS, ::hangUp)
        delay(SETTLE_MS)
        assertEquals(emptyList(), server.inputs.toList(), "a peer that may not read the conversation may not write the call into it")
    }

    @Test
    fun aDroppedCallStillWritesWhatWasHeard() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        val speak = { backend: FakeBackendCall ->
            backend.userSays("item-u1", "Book the table for eight.", 10)
            backend.voiceSays("resp-1", "item-a1", listOf("Booking it for ", "eight o'clock"), 20, done = false)
        }
        call(host(server, plugin, readAndSend), plugin, speak, "eight o'clock", drop)
        awaitInputs(server, 1)
        val message = (server.inputs.single().payload as AppServerInputPayload.CreateMessage).messages.single()
        val lines = assertNotNull(VoiceCallRecord.linesIn((message.content as JsonPrimitive).content))
        assertEquals(listOf("Book the table for eight.", "Booking it for eight o'clock"), lines.map { it.text })
        assertTrue(lines.last().interrupted, "a reply the drop cut off is marked so: $lines")
    }

    /** The next call is told what the person said on the last one, never what the voice said (it would copy its own lines). */
    @Test
    fun theNextCallsLiveContextIncludesTheJournaledUserTurnsButNotTheVoicesOwn() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        val host = host(server, plugin, readAndSend)
        call(host, plugin, ::twoTurns, LAST_WORDS, ::hangUp)
        awaitInputs(server, 1)
        call(host, plugin, { it.userSays("item-u9", "Thanks.", 10) }, "Thanks.", ::hangUp)
        val context = assertNotNull(plugin.opened.last().context, "the second call is told the chat")
        val turns = context.recentTurns.map { it.role.name to it.text }
        assertEquals(
            listOf("USER" to "What did we decide about Lisbon?", "USER" to "And the dates?"),
            turns.take(2),
            "the first call's user turns, as turns: $turns",
        )
        assertTrue(
            turns.none { "Alfama" in it.second || "second week" in it.second },
            "the voice's own lines from the first call are left out: $turns",
        )
        assertTrue(turns.none { "voice_call" in it.second || it.second == "Noted." }, "no journal markup or acknowledgement: $turns")
    }

    @Test
    fun aDelegatedRequestIsItsOwnTurnAndIsNotWrittenAgainByTheJournal() = runBlocking {
        val delegated = CopyOnWriteArrayList<String>()
        val relayTurns = VoiceTurns { _, _, _, text ->
            delegated += text
            flow { emit(VoiceReply.Text("It is sunny.")); emit(VoiceReply.Finished(false)) }
        }
        val record = journalOf(relayTurns) { relay ->
            relay.fromBackend(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = "item-u1"))
            relay.fromBackend(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 2, itemId = "item-u1", text = "Weather?"))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.TOOL_CALL, tMs = 3, callId = "call_1", name = "delegate_to_chat",
                    arguments = JsonObject(mapOf("request" to JsonPrimitive("weather in Lisbon"))),
                ),
            )
        }
        withTimeout(WAIT_MS) { while (delegated.isEmpty()) delay(POLL_MS) }
        assertEquals(listOf("weather in Lisbon"), delegated.toList(), "the delegation is still submitted as its own turn")
        assertEquals(listOf("Weather?"), record.lines.map { it.text }, "the journal holds the call's words, not the delegation")
    }

    /**
     * The host's own delegation (a `host_` call, made when Jev judges a line to need the agent) is its own turn too: the journal
     * keeps the call's words, never the delegated request, the host's `tool.result` or the joined model call it answered.
     */
    @Test
    fun aHostDelegationIsItsOwnTurnAndIsNotWrittenAgainByTheJournal() = runBlocking {
        val delegated = CopyOnWriteArrayList<String>()
        val relayTurns = VoiceTurns { _, _, _, text ->
            delegated += text
            flow { emit(VoiceReply.Text("Jazz downtown.")); emit(VoiceReply.Finished(false)) }
        }
        val backend = FakeBackendCall()
        val everyLineNeedsTheAgent = object : VoiceDecisionModel {
            override suspend fun judge(request: VoiceJudgementRequest): VoiceJudgement = VoiceJudgement.Answered(
                request.questions.associate { it.id to VoiceProbability(1.0) },
            )
        }
        val judge = LiveLineJudge(everyLineNeedsTheAgent, VoiceAgentId(AGENT), "call-1", { true })
        val record = journalOf(relayTurns, backend = backend, judge = judge) { relay ->
            relay.fromBackend(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 1, itemId = "item-u1"))
            relay.fromBackend(
                BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 2, itemId = "item-u1", text = "Toronto this weekend?"),
            )
            withTimeout(WAIT_MS) {
                while (backend.sent.none { it.callId == "host_1" && it.type == BackendEventType.TOOL_RESULT }) delay(POLL_MS)
            }
            // The model calls the tool for the same line late: it joins the host's delegation and is answered, no new turn.
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.TOOL_CALL, tMs = 3, callId = "call_late", name = "delegate_to_chat",
                    arguments = JsonObject(mapOf("request" to JsonPrimitive("Toronto events"))),
                ),
            )
            relay.fromBackend(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 4, responseId = "resp-2", itemId = "item-a2"))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 5, responseId = "resp-2", itemId = "item-a2",
                    status = ResponseStatus.COMPLETED, text = "There's jazz downtown.",
                ),
            )
        }
        assertEquals(listOf("Toronto this weekend?"), delegated.toList(), "one host delegation, its own turn")
        assertEquals(
            listOf(
                "host_1" to BackendEventType.TOOL_PROGRESS,
                "host_1" to BackendEventType.TOOL_RESULT,
                "call_late" to BackendEventType.TOOL_RESULT,
            ),
            backend.sent.map { it.callId to it.type },
            "the host's lookup-started progress and result, then the joined call's answer",
        )
        assertEquals(
            listOf(VoiceSpeaker.USER to "Toronto this weekend?", VoiceSpeaker.VOICE to "There's jazz downtown."),
            record.lines.map { it.speaker to it.text },
            "the journal holds the call's words, not the host's delegation or its result",
        )
        assertTrue(record.lines.none { "Jazz downtown." == it.text || "Toronto events" in it.text }, "${record.lines}")
    }

    /** The journal keeps the voice's words; the next call's context reads back only the person's (see LiveTranscriptJournalTest). */
    @Test
    fun aJournalEntryReadsBackAsTheUsersTurnsAndTheAgentsBareAcknowledgementIsNotATurn() {
        val record = VoiceCallRecord(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call-7"), 0, 65_000,
            listOf(
                com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(VoiceSpeaker.USER, 1_000, "Hi there."),
                com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(
                    VoiceSpeaker.VOICE, 62_000, "Hello, I was about to", interrupted = true,
                ),
            ),
        )
        val text = record.render()
        assertTrue("[01:02] you (voice): Hello, I was about to [cut off]" in text, text)
        assertEquals(record.lines, VoiceCallRecord.linesIn(text))
        val rows = JsonArray(
            listOf("a1" to ("assistant" to "Noted."), "u1" to ("user" to text), "a0" to ("assistant" to "Earlier answer."))
                .map { (id, body) ->
                    buildJsonObject {
                        put("id", id); put("role", body.first)
                        put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", body.second) })))
                    }
                },
        )
        val spans = assertNotNull(parseTranscript(rows)).spans.map { it.role to it.text }
        assertEquals(
            listOf(
                TranscriptRole.Assistant to "Earlier answer.",
                TranscriptRole.User to "Hi there.",
            ),
            spans,
        )
    }

    /**
     * A user message that merely looks like a journal entry (the tag, but no call header and no call lines) is the person's own
     * words: it stays in the next call's context as they wrote it, and the agent's answer after it, even a bare "Noted.", stays too.
     */
    @Test
    fun aUserMessageThatOnlyLooksLikeAJournalEntryStaysTheUsersOwnWords() {
        val typed = "<${VoiceCallRecord.TAG}>\nPlease explain this format.\n</${VoiceCallRecord.TAG}>"
        val headerOnly = "<${VoiceCallRecord.TAG} call=\"call-9\">\n[00:01] user: hi\n</${VoiceCallRecord.TAG}>"
        val noLines = VoiceCallRecord(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call-8"), 0, 1_000,
            listOf(com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(VoiceSpeaker.USER, 0, "x")),
        ).render().lines().filterNot { it.startsWith("[00:00]") }.joinToString("\n")
        for (text in listOf(typed, headerOnly, noLines)) {
            assertEquals(null, VoiceCallRecord.linesIn(text), "not a journal entry: $text")
            val rows = JsonArray(
                listOf("a1" to ("assistant" to "Noted."), "u1" to ("user" to text)).map { (id, body) ->
                    buildJsonObject {
                        put("id", id); put("role", body.first)
                        put("content", JsonArray(listOf(buildJsonObject { put("type", "text"); put("text", body.second) })))
                    }
                },
            )
            val spans = assertNotNull(parseTranscript(rows)).spans.map { it.role to it.text }
            assertEquals(listOf(TranscriptRole.User to text, TranscriptRole.Assistant to "Noted."), spans, text)
        }
    }

    /** Timestamps are written in ASCII digits whatever the host's locale, so an entry written under one reads back. */
    @Test
    fun aJournalEntryReadsBackUnderALocaleWithOtherDigits() {
        val record = VoiceCallRecord(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call-7"), 0, 65_000,
            listOf(com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallLine(VoiceSpeaker.USER, 62_000, "Hi there.")),
        )
        val before = java.util.Locale.getDefault()
        val text = try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            record.render()
        } finally {
            java.util.Locale.setDefault(before)
        }
        assertTrue("[01:02] user: Hi there." in text, text)
        assertEquals(record.lines, VoiceCallRecord.linesIn(text))
    }

    /**
     * The journal keeps what the device was shown: a completed reply's words reached the device with its transcript row, so a
     * later frame of the same event (the `response.done` after it) that fails to send does not lose them or leave them unfinished.
     * A frame that never reached the device is not kept.
     */
    @Test
    fun wordsTheDeviceWasShownAreKeptWhenALaterFrameOfTheirEventFailsToSend() = runBlocking {
        val failing: suspend (String) -> Unit = { raw ->
            if ("\"response.done\"" in raw || "Never shown." in raw) throw IOException("stream reset")
        }
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }, failing) { relay ->
            relay.fromBackend(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 1, itemId = "item-u1", text = "Lisbon?"))
            relay.fromBackend(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 2, responseId = "resp-1", itemId = "item-a1"))
            relay.fromBackend(
                BackendEvent(type = BackendEventType.REPLY_TEXT, tMs = 3, responseId = "resp-1", itemId = "item-a1", delta = "Alfama."),
            )
            val done = BackendEvent(
                type = BackendEventType.REPLY_DONE, tMs = 4, responseId = "resp-1", itemId = "item-a1",
                status = ResponseStatus.COMPLETED, text = "Alfama.",
            )
            runCatching { relay.fromBackend(done) }
            val unseen = BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 5, itemId = "item-u2", text = "Never shown.")
            runCatching { relay.fromBackend(unseen) }
        }
        assertEquals(
            listOf(VoiceSpeaker.USER to "Lisbon?", VoiceSpeaker.VOICE to "Alfama."),
            record.lines.map { it.speaker to it.text },
        )
        assertTrue(record.lines.none { it.interrupted }, "the reply the device was shown completing is not cut off: ${record.lines}")
    }

    private fun ev(type: BackendEventType, at: Long, item: String, response: String? = null, text: String? = null, delta: String? = null) =
        BackendEvent(type = type, tMs = at, itemId = item, responseId = response, text = text, delta = delta)

    /**
     * The plugin's ASR final can land well after the voice's reply has started. The user's line is where the user began speaking,
     * stamped with that moment (the plugin's `user.speech_started` stage clock), not where its final transcript was delivered.
     */
    @Test
    fun aUserLineWhoseFinalTranscriptArrivesAfterTheVoiceReplyStartedIsJournaledBeforeThatReplyWithItsSpokenStart() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_STARTED, 4_000, "item-u1"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_ENDED, 4_900, "item-u1"))
            relay.fromBackend(ev(BackendEventType.REPLY_STARTED, 5_200, "item-a1", response = "resp-1"))
            relay.fromBackend(ev(BackendEventType.REPLY_TEXT, 5_300, "item-a1", response = "resp-1", delta = "Anytime."))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 5_900, responseId = "resp-1", itemId = "item-a1",
                    status = ResponseStatus.COMPLETED, text = "Anytime.",
                ),
            )
            // The ASR final lands 0.8 s+ after speech ended: after the reply it prompted has already started and finished.
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 6_100, "item-u1", text = "Thank you."))
        }
        assertEquals(
            listOf(Triple(VoiceSpeaker.USER, 4_000L, "Thank you."), Triple(VoiceSpeaker.VOICE, 5_200L, "Anytime.")),
            record.lines.map { Triple(it.speaker, it.atMs, it.text) },
            "the user's line is first, stamped when they began speaking: ${record.lines}",
        )
        val text = record.render()
        assertTrue(text.indexOf("[00:04] user: Thank you.") in 0 until text.indexOf("[00:05] you (voice): Anytime."), text)
    }

    @Test
    fun anInterleavedMultiTurnCallRendersInTheOrderTheWordsWereSpoken() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            fun voice(item: String, response: String, start: Long, words: String) {
                runBlocking {
                    relay.fromBackend(ev(BackendEventType.REPLY_STARTED, start, item, response = response))
                    relay.fromBackend(
                        BackendEvent(
                            type = BackendEventType.REPLY_DONE, tMs = start + 500, responseId = response, itemId = item,
                            status = ResponseStatus.COMPLETED, text = words,
                        ),
                    )
                }
            }
            // Every user final is delivered after the reply it prompted has started (and the last after it ended).
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_STARTED, 1_000, "item-u1"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_ENDED, 2_000, "item-u1"))
            voice("item-a1", "resp-1", 2_500, "Alfama, for the viewpoints.")
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 3_600, "item-u1", text = "Where should we stay?"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_STARTED, 10_000, "item-u2"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_ENDED, 11_000, "item-u2"))
            voice("item-a2", "resp-2", 11_400, "The second week of May.")
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 12_400, "item-u2", text = "And the dates?"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_STARTED, 20_000, "item-u3"))
            relay.fromBackend(ev(BackendEventType.USER_SPEECH_ENDED, 20_600, "item-u3"))
            voice("item-a3", "resp-3", 21_000, "Anytime.")
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 22_000, "item-u3", text = "Thank you."))
        }
        assertEquals(
            listOf(
                Triple(VoiceSpeaker.USER, 1_000L, "Where should we stay?"),
                Triple(VoiceSpeaker.VOICE, 2_500L, "Alfama, for the viewpoints."),
                Triple(VoiceSpeaker.USER, 10_000L, "And the dates?"),
                Triple(VoiceSpeaker.VOICE, 11_400L, "The second week of May."),
                Triple(VoiceSpeaker.USER, 20_000L, "Thank you."),
                Triple(VoiceSpeaker.VOICE, 21_000L, "Anytime."),
            ),
            record.lines.map { Triple(it.speaker, it.atMs, it.text) },
        )
    }

    @Test
    fun aCutReplyKeepsOnlyTextExplicitlyAttributedToHeardPlayback() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            relay.fromBackend(ev(BackendEventType.REPLY_STARTED, 1_000, "item-a1", response = "resp-1"))
            relay.fromBackend(ev(BackendEventType.REPLY_TEXT, 1_100, "item-a1", response = "resp-1", delta = "The unheard tail"))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.ITEM_TRUNCATED, tMs = 1_200, itemId = "item-a1",
                    playedSamples = com.letta.mobile.data.voice.host.v2.base.CallSample(0),
                ),
            )
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 1_300, responseId = "resp-1", itemId = "item-a1",
                    status = ResponseStatus.INCOMPLETE, text = "The unheard tail",
                ),
            )
        }
        assertTrue(record.lines.none { it.speaker == VoiceSpeaker.VOICE }, "zero played samples are unknown, not spoken: ${record.lines}")
    }

    @Test
    fun aCutReplyPreservesKnownHeardWordsAndIgnoresLaterDoneTail() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            relay.fromBackend(ev(BackendEventType.REPLY_STARTED, 1_000, "item-a1", response = "resp-1"))
            relay.fromBackend(ev(BackendEventType.REPLY_TEXT, 1_100, "item-a1", response = "resp-1", delta = "Known heard words plus tail"))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.ITEM_TRUNCATED, tMs = 1_200, itemId = "item-a1", text = "Known heard words",
                    playedSamples = com.letta.mobile.data.voice.host.v2.base.CallSample(8_000),
                ),
            )
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 1_300, responseId = "resp-1", itemId = "item-a1",
                    status = ResponseStatus.INCOMPLETE, text = "Known heard words plus tail",
                ),
            )
        }
        assertEquals(listOf("Known heard words"), record.lines.map { it.text })
        assertTrue(record.lines.single().interrupted)
    }

    @Test
    fun anIncompleteDoneWithoutHeardEvidenceDoesNotFallBackToStreamedGeneratedWords() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            relay.fromBackend(ev(BackendEventType.REPLY_STARTED, 1_000, "item-a1", response = "resp-1"))
            relay.fromBackend(ev(BackendEventType.REPLY_TEXT, 1_100, "item-a1", response = "resp-1", delta = "Generated but unheard"))
            relay.fromBackend(
                BackendEvent(
                    type = BackendEventType.REPLY_DONE, tMs = 1_200, responseId = "resp-1", itemId = "item-a1",
                    status = ResponseStatus.INCOMPLETE,
                ),
            )
        }
        assertTrue(record.lines.none { it.speaker == VoiceSpeaker.VOICE }, "incomplete without playback evidence: ${record.lines}")
    }

    /** No `user.speech_started` reached the device for an item: its first partial is the best start there is, before its final. */
    @Test
    fun aUserLineWithNoSpeechStartIsPlacedAtItsFirstPartial() = runBlocking {
        val record = journalOf(VoiceTurns { _, _, _, _ -> flow { } }) { relay ->
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_PARTIAL, 3_000, "item-u1", delta = "Thank"))
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_PARTIAL, 3_400, "item-u1", delta = " you"))
            relay.fromBackend(ev(BackendEventType.REPLY_STARTED, 3_800, "item-a1", response = "resp-1"))
            relay.fromBackend(ev(BackendEventType.REPLY_TEXT, 3_900, "item-a1", response = "resp-1", delta = "Anytime."))
            relay.fromBackend(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 4_500, "item-u1", text = "Thank you."))
        }
        assertEquals(
            listOf(VoiceSpeaker.USER to 3_000L, VoiceSpeaker.VOICE to 3_800L),
            record.lines.map { it.speaker to it.atMs },
        )
    }

    /** End to end through the route, relay and writer: the journal entry the agent receives lists the late-final user line first. */
    @Test
    fun theWrittenEntryListsALateUserFinalBeforeTheReplyItPrompted() = runBlocking {
        val server = Server()
        val plugin = Plugin()
        val speak = { backend: FakeBackendCall ->
            backend.push(ev(BackendEventType.USER_SPEECH_STARTED, 4_000, "item-u1"))
            backend.push(ev(BackendEventType.USER_SPEECH_ENDED, 4_900, "item-u1"))
            backend.voiceSays("resp-1", "item-a1", listOf("Any", "time."), 5_200)
            backend.push(ev(BackendEventType.USER_TRANSCRIPT_FINAL, 6_100, "item-u1", text = "Thank you."))
        }
        call(host(server, plugin, readAndSend), plugin, speak, "Thank you.", ::hangUp)
        awaitInputs(server, 1)
        val message = (server.inputs.single().payload as AppServerInputPayload.CreateMessage).messages.single()
        val lines = assertNotNull(VoiceCallRecord.linesIn((message.content as JsonPrimitive).content))
        assertEquals(listOf("Thank you.", "Anytime."), lines.map { it.text })
        assertEquals(listOf(4_000L, 5_000L), lines.map { it.atMs }, "stamped when each line began (whole seconds in the entry): 4 s, 5.2 s")
    }

    /** The record a relay over [turns] keeps of what [drive] made it show the device, written with [toDevice]. */
    private suspend fun journalOf(
        turns: VoiceTurns,
        toDevice: suspend (String) -> Unit = {},
        backend: FakeBackendCall = FakeBackendCall(),
        judge: LiveLineJudge? = null,
        drive: suspend (BackendCallRelay) -> Unit,
    ): VoiceCallRecord {
        val heard = com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceCallJournal(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call-1"),
        )
        val target = RelayedCallTarget(
            com.letta.mobile.data.voice.host.v2.base.VoiceCallId("call-1"),
            com.letta.mobile.data.model.AgentId(AGENT), com.letta.mobile.data.model.ConversationId(CHAT), "test",
        )
        val relay = BackendCallRelay(backend, target, scope, turns, toDevice, { true }, judge, heard)
        drive(relay)
        return heard.record()
    }

    private companion object {
        const val PEER = "peer"
        const val AGENT = "agent"
        const val CHAT = "chat"
        const val WAIT_MS = 10_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 300L
        /** The last words of [twoTurns]: the second reply's completed transcript. */
        const val LAST_WORDS = "The second week of May."
    }
}
