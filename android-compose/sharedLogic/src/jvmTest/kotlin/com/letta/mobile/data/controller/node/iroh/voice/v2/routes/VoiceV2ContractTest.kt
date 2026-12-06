package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.voice.FileVoiceSetupPersistence
import com.letta.mobile.data.controller.node.iroh.voice.StoredVoiceSetup
import com.letta.mobile.data.controller.node.iroh.voice.VoiceEndpointRoutes
import com.letta.mobile.data.controller.node.iroh.voice.VoiceSetupState
import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.AppServerReceivedFrame
import com.letta.mobile.data.voice.VoiceText
import com.letta.mobile.data.voice.audio.AudioFrameFormat
import com.letta.mobile.data.voice.audio.AudioFrameSource
import com.letta.mobile.data.voice.consent.EndpointOrigin
import com.letta.mobile.data.voice.host.HostVoiceGrants
import com.letta.mobile.data.voice.host.client.HostVoiceLink
import com.letta.mobile.data.voice.host.client.HostVoiceReply
import com.letta.mobile.data.voice.host.client.SharedVoiceSetup
import com.letta.mobile.data.voice.host.client.reply
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.live.FakeOpusCodec
import com.letta.mobile.data.voice.live.FakeTrackingPlayer
import com.letta.mobile.data.voice.live.call.HostLiveVoiceCalls
import com.letta.mobile.data.voice.loop.VoiceLoopRuntime
import com.letta.mobile.data.voice.responder.VoiceChatSession
import com.letta.mobile.data.voice.responder.VoiceChatState
import com.letta.mobile.data.voice.responder.VoiceConversationKey
import com.letta.mobile.data.voice.session.MicrophoneAccess
import com.letta.mobile.data.voice.audio.port.VoiceAudio
import com.letta.mobile.data.voice.session.VoiceChatSessions
import com.letta.mobile.data.voice.session.VoiceEngineFactory
import com.letta.mobile.data.voice.session.VoiceEngineRequest
import com.letta.mobile.data.voice.session.VoiceModeController
import com.letta.mobile.data.voice.session.VoiceSetupStore
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceV2ContractTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun freshSessionNamesOpenChatAgent() = runTest {
        val link = host(directory, backgroundScope)
        link.call(HostVoiceV2Wire.DEVICE_SELECT, EMPTY)
        val controller = controller(link, VoiceLoopRuntime(backgroundScope, StandardTestDispatcher(testScheduler)))
        try {
            controller.escalate() // The dedicated live-call button, before any chat reply.
            runCurrent()
            val start = link.starts.single()
            assertTrue(start.reply.success, start.reply.toString())
            assertEquals(fixture, start.params)
            assertEquals(AGENT, start.reply.result?.jsonObject?.get("agent_id")?.jsonPrimitive?.content)
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun v1AudioGrantControlsLiveStart() = runTest {
        val link = host(directory, backgroundScope)
        assertTrue(link.call(HostVoiceV2Wire.DEVICE_SELECT, EMPTY).success)
        val allowed = link.call(HostVoiceV2Wire.LIVE_START, fixture)
        assertTrue(allowed.success, allowed.toString())
        assertTrue(link.call(HostVoiceV2Wire.LIVE_END, buildJsonObject {
            put("call_id", allowed.result?.jsonObject?.getValue("call_id")?.jsonPrimitive?.content)
        }).success)
        writeGrants(directory, audio = false)
        assertEquals("voice.consent_required", link.call(HostVoiceV2Wire.LIVE_START, fixture).error)
    }

    @Test
    fun bootstrapAdminAllowedButUnauthenticatedDenied() = runTest {
        val link = host(directory, backgroundScope)
        link.authenticated = false
        assertEquals("forbidden", link.call(HostVoiceV2Wire.LIVE_START, fixture).error)
        link.authenticated = true
        assertEquals("voice.v2.standby", link.call(HostVoiceV2Wire.LIVE_START, fixture).error)
    }

    @Test
    fun standbySelectsDeviceAndRetries() = runTest {
        val link = host(directory, backgroundScope)
        val controller = controller(link, VoiceLoopRuntime(backgroundScope, StandardTestDispatcher(testScheduler)))
        try {
            controller.escalate()
            runCurrent()
            assertEquals(
                listOf(HostVoiceV2Wire.LIVE_START, HostVoiceV2Wire.DEVICE_SELECT, HostVoiceV2Wire.LIVE_START),
                link.methods.filter { it == HostVoiceV2Wire.LIVE_START || it == HostVoiceV2Wire.DEVICE_SELECT },
            )
            assertEquals("voice.v2.standby", link.starts.first().reply.error)
            assertTrue(link.starts.last().reply.success, link.starts.last().reply.toString())
            assertEquals(link.starts.first().params, link.starts.last().params)
        } finally {
            controller.shutdown()
        }
    }
}

private const val AGENT = "agent-open-chat"
private const val CONVERSATION = "conversation-open-chat"
private const val ENDPOINT = "https://speech.example.invalid"
private val EMPTY = JsonObject(emptyMap())
private val fixture: JsonObject get() = LettaJson.wire.parseToJsonElement(
    checkNotNull(VoiceV2ContractTest::class.java.getResource("/voice-v2-fresh-live-start.json")).readText(),
).jsonObject

private fun writeGrants(directory: Path, audio: Boolean) {
    FileVoiceSetupPersistence(directory.resolve("voice-setup.json")).write(
        VoiceSetupState(revision = 1, setup = StoredVoiceSetup(
            ENDPOINT, transcriptionModel = "stt", speechModel = "tts", voice = "voice",
            grants = HostVoiceGrants(audioForTranscription = audio, textForSynthesis = true), grantedAtMs = 1,
        )),
    )
}

private fun host(directory: Path, scope: CoroutineScope): RouterLink {
    writeGrants(directory, audio = true)
    val router = AdminRpcRouter()
    VoiceEndpointRoutes.forHost(directory).register(router)
    VoiceV2Routes.forHost(
        directory, scope, { _, _ -> false }, {}, OpenChatAppServer,
        VoiceLiveRoutes("ws://127.0.0.1:1", scope),
    ).register(router)
    return RouterLink(router)
}

private object OpenChatAppServer : AppServerClient {
    override val events: Flow<AppServerReceivedFrame> = emptyFlow()

    override suspend fun runtimeStart(command: AppServerCommand.RuntimeStart): Nothing = error("Unexpected runtimeStart")
    override suspend fun input(command: AppServerCommand.Input): Nothing = error("Unexpected input")
    override suspend fun sync(command: AppServerCommand.Sync): Nothing = error("Unexpected sync")
    override suspend fun abort(command: AppServerCommand.AbortMessage): Nothing = error("Unexpected abort")
    override suspend fun adminRpc(command: AppServerCommand.AdminRpc): Nothing = error("Unexpected adminRpc")
    override suspend fun sendExternalToolResponse(command: AppServerCommand.ExternalToolCallResponse): Nothing =
        error("Unexpected sendExternalToolResponse")

    override suspend fun conversationRetrieve(command: AppServerCommand.ConversationRetrieve) =
        AppServerInboundFrame.ConversationRetrieveResponse(
            requestId = command.requestId, success = command.conversationId == CONVERSATION,
            conversation = buildJsonObject { put("id", CONVERSATION); put("agent_id", AGENT) },
        )
}

/** In-process admin transport. The contract ends at the live ALPN dial, before streaming media. */
private class RouterLink(private val router: AdminRpcRouter) : HostVoiceLink {
    data class Start(val params: JsonObject, val reply: HostVoiceReply)

    var authenticated = true
    val methods = mutableListOf<String>()
    val starts = mutableListOf<Start>()
    override val hostCapabilities: Set<String> get() = router.featureCapabilities

    override suspend fun call(method: String, params: JsonObject): HostVoiceReply {
        methods += method
        val context = AdminRpcRequestContext(
            authenticated = authenticated, authenticatedEndpointId = "bootstrap", pairedDevice = false,
            grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
        )
        val response = router.dispatch(AdminRpcInvocation("contract-${methods.size}", method, params, context))
        return reply(LettaJson.wire.parseToJsonElement(response).jsonObject).also {
            if (method == HostVoiceV2Wire.LIVE_START) starts += Start(params, it)
        }
    }

    override fun stream(method: String, params: JsonObject): Flow<JsonObject> = error("Unexpected stream: $method")
}

private fun controller(link: HostVoiceLink, runtime: VoiceLoopRuntime): VoiceModeController {
    val chat = object : VoiceChatSession {
        override val state = MutableStateFlow(VoiceChatState(conversation = VoiceConversationKey(CONVERSATION)))
        override val focusedAgentId = AGENT
        override suspend fun send(text: VoiceText): Nothing = error("Fresh chat must not send a message")
        override fun stopRun() = Unit
    }
    val audio = object : VoiceAudio {
        override fun microphone(format: AudioFrameFormat): AudioFrameSource = error("No media stream in this contract")
        override fun deviceChanges(): Flow<Unit> = emptyFlow()
        override fun speaker() = FakeTrackingPlayer()
    }
    val store = VoiceSetupStore(InMemorySecureSettingsStore(), InMemorySecureSettingsStore()).apply {
        acknowledgeHostAudio(EndpointOrigin("$ENDPOINT:443"))
    }
    return VoiceModeController(
        sessions = VoiceChatSessions { chat }, store = store, microphone = MicrophoneAccess.Granted,
        runtime = runtime, shared = SharedVoiceSetup(link),
        engines = object : VoiceEngineFactory {
            override val liveCalls = HostLiveVoiceCalls(link, audio, FakeOpusCodec())
            override fun create(request: VoiceEngineRequest): Nothing = error("No turn-based engines in this contract")
        },
    )
}
