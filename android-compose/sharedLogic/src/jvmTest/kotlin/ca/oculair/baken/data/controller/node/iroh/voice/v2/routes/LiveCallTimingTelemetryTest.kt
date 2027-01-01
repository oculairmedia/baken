package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.voice.InMemoryVoiceSetupPersistence
import ca.oculair.baken.data.controller.node.iroh.voice.StoredVoiceSetup
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceGrantsReader
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceSetupState
import ca.oculair.baken.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceReply
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.voice.backend.BackendFixtures
import ca.oculair.baken.data.voice.backend.legacy.FakeBackendCall
import ca.oculair.baken.data.voice.backend.manifest.PartyIdentity
import ca.oculair.baken.data.voice.backend.port.BackendCall
import ca.oculair.baken.data.voice.backend.port.BackendConnection
import ca.oculair.baken.data.voice.backend.port.BackendName
import ca.oculair.baken.data.voice.backend.port.ContextRelease
import ca.oculair.baken.data.voice.backend.port.PreambleRejected
import ca.oculair.baken.data.voice.backend.port.SessionOpen
import ca.oculair.baken.data.voice.backend.port.VoiceBackendPlugin
import ca.oculair.baken.data.voice.backend.registry.ActiveVoiceBackend
import ca.oculair.baken.data.voice.backend.wire.BackendEndReason
import ca.oculair.baken.data.voice.backend.wire.BackendEvent
import ca.oculair.baken.data.voice.backend.wire.BackendEventType
import ca.oculair.baken.data.voice.host.HostVoiceGrants
import ca.oculair.baken.data.voice.host.v2.HostVoiceV2Settings
import ca.oculair.baken.data.voice.host.v2.base.CallSample
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceSettingsRevision
import ca.oculair.baken.data.voice.host.v2.live.ResponseStatus
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.TelemetryRecorder
import ca.oculair.baken.util.TelemetryValue
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.NoHandle
import computer.iroh.RecvStream
import computer.iroh.SendStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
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
 * The host-side stamps of a live call, through the real routes and relay: the device's attach after `live.start`
 * (`live.attached`), the preparation's own duration on `live.context.prepared`, the plugin's clock anchored to the host's at
 * the first stamped plugin event (`live.clock`), and a delegated line timed from its `checking` row to its done row
 * (`live.delegation`). Only the App Server, the plugin and the device's QUIC stream are fakes; each line is asserted on the
 * recorded telemetry, never on the log's rendering.
 */
class LiveCallTimingTelemetryTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun stop() = scope.cancel()

    /** The App Server as the handoff preparation sees it: an agent with a name, a conversation, and no rows. */
    private class Server(private val snapshotAvailable: Boolean) : AppServerClient {
        override val events = MutableSharedFlow<AppServerReceivedFrame>(replay = 1)

        override suspend fun agentRetrieve(command: AppServerCommand.AgentRetrieve) =
            AppServerInboundFrame.AgentRetrieveResponse(
                command.requestId, true, buildJsonObject { put("id", command.agentId); put("name", "Lester") },
            )

        override suspend fun conversationRetrieve(command: AppServerCommand.ConversationRetrieve) =
            AppServerInboundFrame.ConversationRetrieveResponse(
                command.requestId, true, buildJsonObject { put("id", command.conversationId); put("agent_id", AGENT) },
            )

        override suspend fun conversationMessagesList(command: AppServerCommand.ConversationMessagesList) =
            AppServerInboundFrame.ConversationMessagesListResponse(
                command.requestId, snapshotAvailable, JsonArray(emptyList()).takeIf { snapshotAvailable },
            )

        override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): AppServerInboundFrame.RuntimeStartResponse =
            error("unused")

        override suspend fun input(command: AppServerCommand.Input): Unit = error("unused")
        override suspend fun sync(command: AppServerCommand.Sync): AppServerInboundFrame.SyncResponse = error("unused")
        override suspend fun abort(command: AppServerCommand.AbortMessage): AppServerInboundFrame.AbortMessageResponse =
            error("unused")
        override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse =
            error("unused")
        override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Unit = error("unused")
    }

    /** A contract plugin whose every call is a [FakeBackendCall] the test scripts. */
    private class Plugin : VoiceBackendPlugin {
        override val name = BackendName("test")
        val calls = CopyOnWriteArrayList<FakeBackendCall>()

        override suspend fun connect(): BackendConnection = object : BackendConnection {
            override val identity = PartyIdentity("fake", "1")
            override val manifest = BackendFixtures.load("handshake-personaplex.json").manifest()
            override suspend fun open(request: SessionOpen): BackendCall {
                if (request.release?.invoke() == ContextRelease.NOTHING) throw PreambleRejected()
                return FakeBackendCall().also { calls += it }
            }
            override fun close() = Unit
        }
    }

    /** The device's side of the call's QUIC stream: it sends nothing until it [hangUp]s, and reads what it is sent. */
    private class Device {
        val shown = CopyOnWriteArrayList<ByteArray>()
        private val gone = CompletableDeferred<Boolean>()

        fun hangUp() { gone.complete(false) }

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

    /** The agent's answer to a delegated line: immediate words, so the call needs no virtual clock. */
    private val turns = VoiceTurns { _, _, _, _ ->
        flow { emit(VoiceReply.Text("Jazz festival downtown.")); emit(VoiceReply.Finished(false)) }
    }

    /** Everything a started call needs: the registered routes, the fake plugin and the RPC context a device speaks with. */
    private class Host(val routes: VoiceLiveRoutes, val router: AdminRpcRouter, val plugin: Plugin, val context: AdminRpcRequestContext)

    private fun host(snapshotAvailable: Boolean = true): Host {
        val server = Server(snapshotAvailable)
        val plugin = Plugin()
        val devices = ActiveVoiceDevices().also { it.select(PEER, false) }
        val router = AdminRpcRouter()
        val routes = VoiceLiveRoutes(ActiveVoiceBackend(plugin), scope)
        val grants = VoiceGrantsReader(
            InMemoryVoiceSetupPersistence(
                VoiceSetupState(setup = StoredVoiceSetup("https://speech.example", grants = HostVoiceGrants(audioForTranscription = true))),
            ),
        )
        routes.register(
            router, devices, AtomicBoolean(),
            VoiceLiveAppServer(AppServerVoiceConversations(server), turns = turns),
            settings = { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }, grants = grants,
        )
        val context = AdminRpcRequestContext(
            authenticated = true, authenticatedEndpointId = PEER, pairedDevice = true,
            authorizedAgentIds = setOf(AGENT), grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
        )
        context.refreshFromConnection = { context }
        return Host(routes, router, plugin, context)
    }

    /** Starts the call, attaches the device, scripts the plugin, and ends the call as the person's device would. */
    private suspend fun callOnce(host: Host): List<String> {
        val params = buildJsonObject {
            putJsonObject("target") {
                put("agent_id", AGENT)
                putJsonObject("focus") { put("agent_id", AGENT); put("conversation_id", CHAT) }
            }
        }
        val response = host.router.dispatch(AdminRpcInvocation("start", HostVoiceV2Wire.LIVE_START, params, host.context))
        assertTrue(response.contains("\"success\":true"), response)
        val device = Device()
        val attached = scope.async { runCatching { host.routes.accept(device.connection, TransportPeerId(PEER)) } }
        withTimeout(WAIT_MS) { while (host.plugin.calls.isEmpty()) delay(POLL_MS) }
        val backend = host.plugin.calls.single()
        speak(backend)
        withTimeout(WAIT_MS) { while (device.shown.none { LAST_WORDS in it.decodeToString() }) delay(POLL_MS) }
        // The delegated line answered the plugin before the call ends, so its done row is not cut off.
        withTimeout(WAIT_MS) {
            while (backend.sent.none { it.callId == "delegate_1" && it.type == BackendEventType.TOOL_RESULT }) delay(POLL_MS)
        }
        backend.push(BackendEvent(type = BackendEventType.ENDED, tMs = 99, reason = BackendEndReason.CLIENT_END))
        device.hangUp()
        withTimeout(WAIT_MS) { attached.await() }
        delay(SETTLE_MS)
        return device.shown.map { it.decodeToString() }
    }

    @Test
    fun readyFrameWarnsAboutUnavailableChatButAnEmptySnapshotIsValid() = runBlocking {
        val unavailable = callOnce(host(snapshotAvailable = false))
        assertTrue(unavailable.any { "session.created" in it && "\"chat_context_unavailable\":true" in it })
        val empty = callOnce(host())
        assertTrue(empty.any { "session.created" in it })
        assertTrue(empty.none { "\"chat_context_unavailable\":true" in it })
    }

    @Test
    fun aLiveCallReportsItsAttachItsPreparationItsClockAnchorAndItsDelegatedLine() = runBlocking {
        val recorder = TelemetryRecorder()
        val host = host()
        Telemetry.installRecorder(recorder).use { callOnce(host) }

        val events = recorder.snapshot().reversed()
        val callId = events.single { it.name == "live.seed" }.let { (it.attrs.getValue("callId") as TelemetryValue.Text).value }

        val attachedLine = events.single { it.name == "live.attached" }
        assertEquals(callId, (attachedLine.attrs.getValue("callId") as TelemetryValue.Text).value)
        assertTrue(number(attachedLine, "ageMs") in 0..IN_PROCESS_MS, "the attach follows live.start within an in-process call")

        val prepared = events.single { it.name == "live.context.prepared" }
        assertEquals(callId, (prepared.attrs.getValue("callId") as TelemetryValue.Text).value)
        assertTrue(number(prepared, "prepareMs") in 0..IN_PROCESS_MS, "the preparation reports its own time, bounded for fakes")

        val anchor = events.single { it.name == "live.clock" }
        assertEquals("test", (anchor.attrs.getValue("backend") as TelemetryValue.Text).value)
        assertEquals(callId, (anchor.attrs.getValue("callId") as TelemetryValue.Text).value)
        assertEquals("session.ready", (anchor.attrs.getValue("event") as TelemetryValue.Text).value)
        assertEquals(42L, number(anchor, "tMs"), "the plugin's own stamp of the event that anchored the clock")
        assertTrue(number(anchor, "atMs") in 0..IN_PROCESS_MS, "the host's clock reading at that same event")

        val rows = events.filter { it.name == "live.delegation" }
        assertEquals(listOf("started", "done"), rows.map { (it.attrs.getValue("phase") as TelemetryValue.Text).value })
        val started = rows.first()
        val done = rows.last()
        listOf(started, done).forEach {
            assertEquals(callId, (it.attrs.getValue("callId") as TelemetryValue.Text).value)
            assertEquals("delegate_1", (it.attrs.getValue("toolCallId") as TelemetryValue.Text).value)
            assertEquals("model", (it.attrs.getValue("origin") as TelemetryValue.Text).value)
        }
        assertEquals("ready", (done.attrs.getValue("outcome") as TelemetryValue.Text).value)
        assertTrue(number(started, "atMs") in 0..number(done, "atMs"), "the line started before it was done")
        assertEquals(number(done, "atMs") - number(started, "atMs"), number(done, "latencyMs"), "latency is done minus started")
        assertTrue(number(done, "latencyMs") in 0..IN_PROCESS_MS, "an in-process fake agent answers within the bound")
    }

    /** The plugin's script: ready, one user line, one reply, one delegated tool call, then the reply that answers it. */
    private fun speak(backend: FakeBackendCall) {
        backend.push(BackendEvent(type = BackendEventType.SESSION_READY, tMs = 42))
        backend.push(BackendEvent(type = BackendEventType.USER_SPEECH_STARTED, tMs = 50, itemId = "item-u1"))
        backend.push(BackendEvent(type = BackendEventType.USER_TRANSCRIPT_FINAL, tMs = 52, itemId = "item-u1", text = "What's on?"))
        backend.push(BackendEvent(type = BackendEventType.REPLY_STARTED, tMs = 60, responseId = "resp-1", itemId = "item-a1"))
        backend.push(
            BackendEvent(
                type = BackendEventType.TOOL_CALL, tMs = 61, callId = "delegate_1", name = "delegate_to_chat",
                arguments = JsonObject(mapOf("request" to JsonPrimitive("what's on tonight"))),
            ),
        )
        backend.push(
            BackendEvent(
                type = BackendEventType.REPLY_DONE, tMs = 70, responseId = "resp-2", itemId = "item-a2",
                status = ResponseStatus.COMPLETED, text = LAST_WORDS, audioSamples = CallSample(0),
            ),
        )
    }

    private fun number(event: Telemetry.Event, attr: String): Long =
        assertNotNull((event.attrs.getValue(attr) as? TelemetryValue.Numeric)?.value, "$attr on ${event.name}").toLong()

    private companion object {
        /** Real time on an in-process fake: generous, but a stall or a wrong unit (seconds vs ms, ns) still fails. */
        const val IN_PROCESS_MS = 5_000L
        const val PEER = "peer"
        const val AGENT = "agent"
        const val CHAT = "chat"
        const val WAIT_MS = 10_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 300L
        const val LAST_WORDS = "Jazz festival downtown, right?"
    }
}
