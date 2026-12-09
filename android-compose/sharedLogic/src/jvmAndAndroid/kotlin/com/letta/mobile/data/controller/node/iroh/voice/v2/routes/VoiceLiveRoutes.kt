package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohNodeProtocolHandler
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.adminError
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.DeviceStand
import com.letta.mobile.data.controller.node.iroh.voice.v2.live.LiveVoiceDelegation
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.voiceWire
import com.letta.mobile.data.controller.node.iroh.voice.VoiceGrantsReader
import com.letta.mobile.data.controller.node.iroh.voice.v2.core.voicePeer
import com.letta.mobile.data.transport.identity.TransportPeerId
import com.letta.mobile.data.transport.iroh.IrohFrameCodec
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceCallId
import com.letta.mobile.data.voice.host.v2.live.CallStateKind
import com.letta.mobile.data.voice.host.v2.live.LiveAudioFormat
import com.letta.mobile.data.voice.host.v2.live.LiveEndRequest
import com.letta.mobile.data.voice.host.v2.live.LiveStartRequest
import com.letta.mobile.data.voice.host.v2.live.LiveStartResult
import com.letta.mobile.data.voice.host.v2.live.LiveStateResult
import com.letta.mobile.data.voice.host.v2.live.LiveTransport
import com.letta.mobile.data.voice.host.v2.turn.TurnTarget
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.SendStream
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.attr
import java.util.UUID
import kotlin.time.TimeSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.transport.http.platformCioHttpClient
import com.letta.mobile.data.voice.host.v2.base.VoiceTurnId
import com.letta.mobile.data.voice.host.v2.turn.VoiceDecisionModel

internal class VoiceLiveAppServer(
    val conversations: VoiceConversations,
    val turns: VoiceTurns? = null,
    val excerptDecision: VoiceDecisionModel? = null,
)

/** The sidecar speaks Realtime JSON with Opus; the host forwards it without touching audio bytes. */
internal class VoiceLiveRoutes(
    private val url: String,
    private val scope: CoroutineScope,
    /** How much chat handoff this voice engine takes; the live-voice backend's `context.max_tokens`. */
    private val contextBudget: ContextBudget = ContextBudget.DEFAULT,
) : IrohNodeProtocolHandler {
    private class Call(val peer: String, val epoch: Long, val id: VoiceCallId, val seed: String?, val agent: AgentId) {
        val conversation = CompletableDeferred<ConversationId>()
        val attached = AtomicBoolean(false)
        @Volatile var context: LiveContextSlot? = null
        val job = Job()
    }

    private class CallDestination(val target: TurnTarget, val seededConversation: ConversationId?)

    private val client = platformCioHttpClient(url) { install(WebSockets) }
    private val current = AtomicReference<Call?>()
    private lateinit var devices: ActiveVoiceDevices
    private var turns: VoiceTurns? = null
    private lateinit var arbiter: AtomicBoolean
    override val alpn = HostVoiceV2Wire.LIVE_ALPN.encodeToByteArray()

    init { scope.coroutineContext[Job]?.invokeOnCompletion { client.close() } }

    fun register(
        router: AdminRpcRouter,
        registry: ActiveVoiceDevices,
        busy: AtomicBoolean,
        appServer: VoiceLiveAppServer,
        liveSeed: (String, VoiceTurnId) -> Triple<AgentId, ConversationId, String>? = { _, _ -> null },
        settings: suspend () -> HostVoiceV2Settings,
        grants: VoiceGrantsReader,
    ) {
        turns = appServer.turns
        devices = registry
        arbiter = busy
        devices.onStopped { peer, epoch -> current.get()?.takeIf { it.peer == peer && it.epoch == epoch }?.let(::end) }
        registerStart(router, appServer, liveSeed, settings, grants)
        router.registerScoped(HostVoiceV2Wire.LIVE_END) { params, context ->
            val peer = context.voicePeer()
            val request = voiceParams(LiveEndRequest.serializer(), params)
            current.get()?.takeIf { it.peer == peer && it.id == request.callId }?.let(::end)
            JsonObject(emptyMap())
        }
        router.registerScoped(HostVoiceV2Wire.LIVE_STATE) { _, context ->
            val peer = context.voicePeer(IrohPeerCapabilities.CHAT_READ)
            val call = current.get()?.takeIf { it.peer == peer }
            val state = when {
                call == null -> CallStateKind.NONE
                call.attached.get() -> CallStateKind.LIVE
                else -> CallStateKind.CONNECTING
            }
            voiceWire(LiveStateResult.serializer(), LiveStateResult(call?.id, state))
        }
    }

    private fun registerStart(
        router: AdminRpcRouter,
        appServer: VoiceLiveAppServer,
        liveSeed: (String, VoiceTurnId) -> Triple<AgentId, ConversationId, String>?,
        settings: suspend () -> HostVoiceV2Settings,
        grants: VoiceGrantsReader,
    ) {
        router.registerScoped(HostVoiceV2Wire.LIVE_START) { params, context ->
            val peer = context.voicePeer()
            val epoch = (devices.stand(peer) as? DeviceStand.Active)?.epoch ?: adminError("voice.v2.standby")
            val request = voiceParams(LiveStartRequest.serializer(), params)
            val configured = settings()
            if (!grants.get().audioForTranscription) adminError("voice.consent_required")
            val seed = request.turnId?.let { turn ->
                liveSeed(peer, turn) ?: run {
                    Telemetry.event(TAG, "live.seed", "state" attr "unknown_turn", "turnId" attr turn.value)
                    adminError("voice.v2.unknown_turn")
                }
            }
            if (seed != null && context.authorizedAgentIds?.contains(seed.first.value) == false) adminError("forbidden")
            if (request.seedAudio != null) adminError("voice.invalid_request")
            val target = request.target ?: TurnTarget()
            val agent = seed?.first ?: voiceTarget(configured, target, context.authorizedAgentIds).toAgentId()
            if (!arbiter.compareAndSet(false, true)) adminError("voice.busy")
            val call = Call(peer, epoch, VoiceCallId("call-${UUID.randomUUID()}"), seed?.third, agent)
            Telemetry.event(
                TAG, "live.seed", "callId" attr call.id.value, "turnId" attr request.turnId?.value,
                "state" attr if (seed == null) "absent" else "accepted", "seedChars" attr seed?.third?.length,
            )
            current.set(call)
            startCall(call, CallDestination(target, seed?.second), context, appServer)
        }
    }

    private suspend fun startCall(
        call: Call,
        destination: CallDestination,
        context: AdminRpcRequestContext,
        appServer: VoiceLiveAppServer,
    ): JsonElement {
        var started = false
        return try {
            val focused = destination.target.focus
                ?.takeIf { it.agentId.toAgentId() == call.agent }?.conversationId?.toConversationId()
            val seededConversation = destination.seededConversation
            val conversation = seededConversation ?: appServer.conversations.conversationFor(call.agent, focused)
            // The chat handoff goes with every call that has a chat to read: the focused conversation, or the one a
            // seeded call escalated from. The seed is the words that opened the call, the handoff is what came before
            // them, so a seeded call (a client retries as one when a call fails to start) must not lose it.
            val chat = seededConversation != null || focused == conversation
            prepareHandoff(call, conversation, chat, context, appServer)
            if (!devices.isActive(call.peer, call.epoch)) adminError("voice.v2.standby")
            call.conversation.complete(conversation)
            scope.launch { delay(10_000); if (!call.attached.get()) end(call) }
            voiceWire(
                LiveStartResult.serializer(),
                LiveStartResult(
                    call.id, call.agent.toVoiceAgentId(), conversation.toVoiceConversationId(),
                    LiveTransport(audioFormat = LiveAudioFormat.OPUS),
                ),
            ).also { started = true }
        } finally {
            if (!started) end(call)
        }
    }

    private fun prepareHandoff(
        call: Call,
        conversation: ConversationId,
        chat: Boolean,
        context: AdminRpcRequestContext,
        appServer: VoiceLiveAppServer,
    ) {
        val slot = LiveContextSlot()
        call.context = slot
        call.job.invokeOnCompletion { slot.cancel() }
        val conversations = appServer.conversations as? AppServerVoiceConversations ?: return slot.fail()
        val refresh = context.refreshFromConnection ?: return slot.fail()
        val readsChat = chat && LiveContextRequest(call.id, call.agent, conversation).mayRead(context)
        val request = LiveContextRequest(call.id, call.agent, conversation, readsChat)
        if (!request.mayRead(context)) return slot.fail()
        val preparation = LiveContextPreparation(
            request, contextReadPermission(call, request, refresh), budget = contextBudget,
        )
        val sources = LiveSources(
            rows = { currentAccess -> conversations.contextRows(call.agent, conversation, currentAccess) },
            meta = { mayRead -> conversations.liveMeta(call.agent, conversation, mayRead) },
            selection = appServer.excerptDecision.evidenceSelection(call.agent),
        )
        val prepare = scope.launch {
            val releasable = preparation.prepare(sources, seedFollows = call.seed != null)?.takeIf { it.canRelease() }
            if (slot.publish(releasable)) releasable?.observe("prepared")
        }
        call.job.invokeOnCompletion { prepare.cancel() }
    }

    private fun contextReadPermission(
        call: Call,
        request: LiveContextRequest,
        refresh: () -> AdminRpcRequestContext?,
    ): () -> Boolean = permission@{
        val live = runCatching(refresh).getOrNull() ?: return@permission false
        if (live.authenticatedEndpointId != call.peer || !request.mayRead(live)) return@permission false
        current.get() === call && call.job.isActive && devices.isActive(call.peer, call.epoch)
    }

    private fun end(call: Call) {
        if (current.compareAndSet(call, null)) {
            call.job.cancel()
            arbiter.set(false)
        }
    }

    override fun authorize(remoteEndpointId: TransportPeerId): Boolean = current.get()?.let {
        it.peer == remoteEndpointId.value && devices.isActive(it.peer, it.epoch)
    } == true

    override suspend fun accept(connection: Connection, remoteEndpointId: TransportPeerId) {
        val call = current.get()?.takeIf { it.peer == remoteEndpointId.value && devices.isActive(it.peer, it.epoch) } ?: return
        if (!call.attached.compareAndSet(false, true)) return
        try {
            coroutineScope {
                val relay = launch { relay(connection, call) }
                val ended = call.job.invokeOnCompletion { relay.cancel() }
                try { relay.join() } finally { ended.dispose() }
            }
        } finally {
            end(call)
        }
    }

    private suspend fun openRelaySession(context: LiveContext?) = withTimeout(10_000) {
        client.webSocketSession(url) {
            if (context != null) header("X-Baken-Live-Context", context.binding)
        }
    }

    private suspend fun openPreparedSession(call: Call, stream: SendStream): DefaultClientWebSocketSession? {
        val result = call.context?.take()
        if (result is LiveContextResult.Unavailable) {
            if (!result.degradable) {
                reportContextFailure(stream, call.id, result.reason)
                return null
            }
            // Nothing prepared in time: the call starts as before, and the voice falls back to its neutral self.
            Telemetry.event(
                TAG, "live.context.degraded", "callId" attr call.id.value,
                "reason" attr result.reason, level = Telemetry.Level.WARN,
            )
        }
        val context = (result as? LiveContextResult.Ready)?.context
        val session = openRelaySession(context)
        if (context != null && !context.enqueue(session.outgoing)) {
            try { reportContextFailure(stream, call.id, "expired_revoked_or_enqueue_failed") }
            finally { session.cancel() }
            return null
        }
        return session
    }

    private suspend fun uploadAudio(
        call: Call,
        stream: BiStream,
        session: DefaultClientWebSocketSession,
        started: kotlin.time.TimeMark,
    ) {
        try {
            call.seed?.let { seed ->
                session.send(Frame.Text(realtimeSeed(seed)))
                Telemetry.event(
                    TAG, "live.seedSent", "callId" attr call.id.value,
                    "atMs" attr started.elapsedNow().inWholeMilliseconds, "seedChars" attr seed.length,
                )
            }
            IrohFrameCodec.readAll(stream.recv()) {
                if (LiveVoiceDelegation.acceptsDeviceEvent(it)) session.send(Frame.Text(it))
            }
        } finally {
            session.cancel()
        }
    }

    private class IncomingRelay(
        private val call: Call,
        private val delegation: LiveVoiceDelegation,
        private val started: kotlin.time.TimeMark,
        private val toDevice: suspend (String) -> Unit,
    ) {
        val opening = LiveOpeningFilter(seeded = call.seed != null)
        private var answered = false

        suspend fun receive(session: DefaultClientWebSocketSession) {
            for (frame in session.incoming) {
                if (frame is Frame.Text) accept(frame.readText())
            }
        }

        private suspend fun accept(raw: String) {
            if (opening.drops(raw)) return
            observeFirstResponse(raw)
            if (!delegation.consume(raw)) toDevice(raw)
        }

        private fun observeFirstResponse(raw: String) {
            if (answered) return
            if (FIRST_RESPONSE.none { it in raw }) return
            answered = true
            Telemetry.event(
                TAG, "live.firstResponse", "callId" attr call.id.value, "seeded" attr (call.seed != null),
                "atMs" attr started.elapsedNow().inWholeMilliseconds,
            )
        }
    }

    private fun observeDroppedOpening(call: Call, opening: LiveOpeningFilter) {
        if (opening.droppedFrames == 0) return
        Telemetry.event(TAG, "live.greetingSuppressed", "callId" attr call.id.value, "droppedFrames" attr opening.droppedFrames)
    }

    private suspend fun relay(connection: Connection, call: Call) = coroutineScope {
        val started = TimeSource.Monotonic.markNow()
        val conversation = call.conversation.await()
        withTimeout(10_000) { connection.acceptBi() }.use { stream ->
            val session = openPreparedSession(call, stream.send()) ?: return@use
            val sendLock = Mutex()
            suspend fun toDevice(raw: String) = sendLock.withLock { IrohFrameCodec.write(stream.send(), raw) }
            val delegation = LiveVoiceDelegation(
                this, call.agent, conversation, turns, { session.send(Frame.Text(it)) }, ::toDevice,
            )
            val upload = launch { uploadAudio(call, stream, session, started) }
            val incoming = IncomingRelay(call, delegation, started, ::toDevice)
            try {
                incoming.receive(session)
            } finally {
                observeDroppedOpening(call, incoming.opening)
                delegation.cancel()
                upload.cancel()
                session.cancel()
            }
        }
    }
}

private fun LiveContextSlot.fail() { publish(null) }

private suspend fun reportContextFailure(stream: SendStream, call: VoiceCallId, reason: String) {
    Telemetry.event(
        TAG, "live.context.unavailable", "callId" attr call.value,
        "reason" attr reason, level = Telemetry.Level.WARN,
    )
    IrohFrameCodec.write(stream, liveContextFailureFrame())
}

internal fun liveContextFailureFrame(): String = buildJsonObject {
    put("type", "error")
    putJsonObject("error") { put("code", com.letta.mobile.data.voice.host.HostVoiceErrorCode.CONTEXT_UNAVAILABLE.wire) }
}.toString()

/** Sends the handoff; a chat excerpt that went stale before the call attached is withheld, not the identity. */
internal fun LiveContext.enqueue(outgoing: SendChannel<Frame>): Boolean {
    val withChat = canRelease()
    if (!withChat && !stillAuthorized()) return false
    if (!withChat && !hasIdentity) return true
    if (!outgoing.trySend(Frame.Text(frame(withChat))).isSuccess) return false
    observe(if (withChat) "sent" else "sent_identity_only")
    return true
}

private const val TAG = "VoiceLive"

/** The event types that mean the model began answering; matched on the raw frame, which is never logged. */
private val FIRST_RESPONSE = listOf("\"response.created\"", "\"response.audio.delta\"")

private fun realtimeSeed(text: String): String = buildJsonObject {
    put("type", "conversation.item.create")
    putJsonObject("item") {
        put("type", "message")
        put("role", "user")
        putJsonArray("content") {
            addJsonObject { put("type", "input_text"); put("text", text) }
        }
    }
}.toString()
