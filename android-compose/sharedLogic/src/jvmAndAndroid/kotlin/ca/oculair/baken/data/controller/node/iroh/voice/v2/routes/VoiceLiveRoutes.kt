package ca.oculair.baken.data.controller.node.iroh.voice.v2.routes

import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.IrohNodeProtocolHandler
import ca.oculair.baken.data.controller.node.iroh.IrohPeerCapabilities
import ca.oculair.baken.data.controller.node.iroh.adminError
import ca.oculair.baken.data.controller.node.iroh.voice.v2.decision.LiveLineJudge
import ca.oculair.baken.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import ca.oculair.baken.data.controller.node.iroh.voice.v2.device.DeviceStand
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import ca.oculair.baken.data.controller.node.iroh.voice.v2.live.LiveFollowUps
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.coroutines.flow.Flow
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.LiveMeta
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.NAME_CHARS
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.PERSONA_CHARS
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.AppServerVoiceConversations
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceConversations
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallJournal
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.VoiceCallJournalWriter
import ca.oculair.baken.data.controller.node.iroh.voice.v2.turn.fileVoiceCall
import ca.oculair.baken.data.controller.node.iroh.voice.voiceWire
import ca.oculair.baken.data.controller.node.iroh.voice.VoiceGrantsReader
import ca.oculair.baken.data.controller.node.iroh.voice.v2.core.voicePeer
import ca.oculair.baken.data.transport.identity.TransportPeerId
import ca.oculair.baken.data.transport.iroh.IrohFrameCodec
import ca.oculair.baken.data.voice.host.v2.HostVoiceV2Settings
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.data.voice.host.v2.base.VoiceCallId
import ca.oculair.baken.data.voice.host.v2.live.CallStateKind
import ca.oculair.baken.data.voice.host.v2.live.LiveAudioFormat
import ca.oculair.baken.data.voice.host.v2.live.LiveEndRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveStartRequest
import ca.oculair.baken.data.voice.host.v2.live.LiveStartResult
import ca.oculair.baken.data.voice.host.v2.live.LiveStateResult
import ca.oculair.baken.data.voice.host.v2.live.LiveTransport
import ca.oculair.baken.data.voice.host.v2.turn.TurnTarget
import computer.iroh.BiStream
import computer.iroh.Connection
import io.ktor.websocket.Frame
import ca.oculair.baken.data.voice.backend.manifest.PluginManifest
import ca.oculair.baken.data.voice.backend.port.BackendCall
import ca.oculair.baken.data.voice.backend.port.BackendErrors
import ca.oculair.baken.data.voice.backend.port.BackendFailure
import ca.oculair.baken.data.voice.backend.port.ChatHandoff
import ca.oculair.baken.data.voice.backend.port.ContextRelease
import ca.oculair.baken.data.voice.backend.port.ContractPrompt
import ca.oculair.baken.data.voice.backend.port.ContractPrompts
import ca.oculair.baken.data.voice.backend.port.VoiceIdentity
import ca.oculair.baken.data.voice.backend.port.chars
import ca.oculair.baken.data.voice.backend.port.LegacyPreamble
import ca.oculair.baken.data.voice.backend.port.PreambleRejected
import ca.oculair.baken.data.voice.backend.port.SessionOpen
import ca.oculair.baken.data.voice.backend.registry.ActiveVoiceBackend
import ca.oculair.baken.data.voice.backend.wire.AgentIdentity
import ca.oculair.baken.data.voice.backend.wire.BackendErrorCode
import ca.oculair.baken.data.voice.backend.wire.CallBinding
import ca.oculair.baken.data.voice.backend.wire.ContextTurn
import ca.oculair.baken.data.voice.backend.wire.TurnRole
import ca.oculair.baken.data.voice.backend.wire.ToolOffer
import ca.oculair.baken.data.voice.host.HostVoiceErrorCode
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import java.util.UUID
import kotlin.time.TimeSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.voice.host.v2.base.VoiceTurnId
import ca.oculair.baken.data.voice.host.v2.turn.VoiceDecisionModel

internal class VoiceLiveAppServer(
    val conversations: VoiceConversations,
    val turns: VoiceTurns? = null,
    val excerptDecision: VoiceDecisionModel? = null,
    /** The host's decision model (TypeSafe Jev), asked per final user line whether the host should delegate it itself. */
    val lineDecision: VoiceDecisionModel? = null,
    /** Where an ended call's record is filed: the call's own conversation, so the agent remembers it as its own. */
    val journal: VoiceCallJournalWriter? = null,
    /** The App Server's frames, where a call reads its own conversation for the agent's unprompted follow-ups; null reads none. */
    val frames: Flow<AppServerReceivedFrame>? = null,
)

/**
 * The live relay between a device and the host's one voice backend. The device speaks the Realtime-shaped live protocol;
 * everything behind it is a [VoiceBackendPlugin][ca.oculair.baken.data.voice.backend.port.VoiceBackendPlugin] speaking Voice
 * Backend Plugin v1, reached only through [backend]. The host never touches audio bytes.
 */
internal class VoiceLiveRoutes(
    private val backend: ActiveVoiceBackend,
    private val scope: CoroutineScope,
    /** How much chat handoff this voice engine takes; the live-voice backend's `context.max_tokens`. */
    private val contextBudget: HandoffBudget = HandoffBudget.DEFAULT,
) : IrohNodeProtocolHandler {
    /** The existing Realtime-shaped adapter at [url], behind the port by the legacy shim. */
    constructor(url: String, scope: CoroutineScope, contextBudget: HandoffBudget = HandoffBudget.DEFAULT) :
        this(ActiveVoiceBackend.legacy(url), scope, contextBudget)

    private class Call(val peer: String, val epoch: Long, val id: VoiceCallId, val seed: String?, val agent: AgentId) {
        /** When `live.start` accepted the call, so the device's attach and the backend's readiness are timed from it. */
        val born = TimeSource.Monotonic.markNow()
        val conversation = CompletableDeferred<ConversationId>()
        val attached = AtomicBoolean(false)
        @Volatile var context: LiveContextSlot? = null
        var missingChatContext: Boolean = false
        /** The manifest a contract backend's context was sized against; null for the legacy adapter or an unread manifest. */
        @Volatile var manifest: PluginManifest? = null
        /**
         * Whether the peer is still authorized for this call, asked live whether or not a context was prepared; null when the
         * request carried no way to ask again (nothing can be rechecked, as before).
         */
        @Volatile var authorized: (() -> Boolean)? = null
        /** Whether the peer may still read this call's conversation; null when it cannot be asked. Gates the line judge. */
        @Volatile var readsChat: (() -> Boolean)? = null
        /** Whether the call's record may be filed in its conversation, asked when the call ends. */
        @Volatile var mayFile: () -> Boolean = { false }
        val job = Job()
    }

    private class CallDestination(val target: TurnTarget, val seededConversation: ConversationId?)

    private val current = AtomicReference<Call?>()
    private lateinit var devices: ActiveVoiceDevices
    private var turns: VoiceTurns? = null
    private var lineDecision: VoiceDecisionModel? = null
    private var journal: VoiceCallJournalWriter? = null
    private var frames: Flow<AppServerReceivedFrame>? = null
    private lateinit var arbiter: AtomicBoolean
    override val alpn = HostVoiceV2Wire.LIVE_ALPN.encodeToByteArray()

    init { scope.coroutineContext[Job]?.invokeOnCompletion { backend.close() } }

    /** The active backend's capability manifest: what the plugin said about itself, for budgeting a call against it. */
    suspend fun backendManifest(): PluginManifest = backend.manifest()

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
        lineDecision = appServer.lineDecision
        journal = appServer.journal
        frames = appServer.frames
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
            call.mayFile = voiceCallFilingPermission(LiveContextRequest(call.id, call.agent, conversation), context)
            // The chat handoff goes with every call: the focused conversation, the one a seeded call escalated from, or, for a
            // call opened with no chat (a wake phrase, say), the agent's voice conversation with its earlier calls. The seed is
            // the words that opened the call, the handoff is what came before them, so a seeded call (a client retries as one
            // when a call fails to start) must not lose it.
            prepareHandoff(call, conversation, context, appServer)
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
        context: AdminRpcRequestContext,
        appServer: VoiceLiveAppServer,
    ) {
        val slot = LiveContextSlot()
        call.context = slot
        call.job.invokeOnCompletion { slot.cancel() }
        val conversations = appServer.conversations as? AppServerVoiceConversations ?: return slot.fail()
        val refresh = context.refreshFromConnection ?: return slot.fail()
        val readsChat = LiveContextRequest(call.id, call.agent, conversation).mayRead(context)
        val request = LiveContextRequest(call.id, call.agent, conversation, readsChat)
        // Whether the peer may still address the agent on this call: asked when the call opens, prepared context or not.
        call.authorized = contextReadPermission(call, LiveContextRequest(call.id, call.agent, conversation, chat = false), refresh)
        call.readsChat = contextReadPermission(call, LiveContextRequest(call.id, call.agent, conversation), refresh)
        if (!request.mayRead(context)) return slot.fail()
        val sources = LiveSources(
            rows = { currentAccess -> conversations.contextRows(call.agent, conversation, currentAccess) },
            meta = { mayRead -> conversations.liveMeta(call.agent, conversation, mayRead) },
            selection = appServer.excerptDecision.evidenceSelection(call.agent),
            // The small model behind the legacy adapter copies its own recent lines; a contract plugin's does not.
            voiceWords = !backend.isLegacyRealtime,
        )
        val prepare = scope.launch {
            // The preparation's own duration, from its start to its publication: what `live.context.prepared` reports.
            val began = TimeSource.Monotonic.markNow()
            // A contract plugin takes what its own manifest budgets; the legacy adapter what the host is configured for.
            val manifest = if (backend.isLegacyRealtime) null else readManifest(backend, call.id)
            call.manifest = manifest
            val budget = if (backend.isLegacyRealtime) contextBudget else manifest?.let(::contractBudget)
            // No budget (a manifest that cannot be read or leaves no room) costs the chat, never the identity.
            val sized = if (budget == null) LiveContextRequest(call.id, call.agent, conversation, chat = false) else request
            val preparation = LiveContextPreparation(
                sized, contextReadPermission(call, sized, refresh), budget = budget ?: contextBudget,
                callAuthorized = checkNotNull(call.authorized),
                budgetFor = { meta -> manifest?.let { contractBudget(it, meta) } ?: budget ?: contextBudget },
            )
            val releasable = preparation.prepare(sources, seedFollows = call.seed != null)?.takeIf { it.canRelease() }
            if (slot.publish(releasable)) releasable?.observe("prepared", began.elapsedNow().inWholeMilliseconds)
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
        // The device's stream arrived: how long after `live.start` accepted the call is the connect segment's first half.
        Telemetry.event(TAG, "live.attached", "callId" attr call.id.value, "ageMs" attr call.born.elapsedNow().inWholeMilliseconds)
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

    /**
     * Opens the backend call for the current call exactly as an attaching device does, telling a refusal through [refuse] as
     * the one `error` frame the device reads. Null when there is no current call or the open was refused.
     */
    internal suspend fun openCurrent(refuse: FrameSink): BackendCall? =
        current.get()?.let { openPreparedSession(it, it.conversation.await(), refuse) }

    private suspend fun openPreparedSession(call: Call, conversation: ConversationId, stream: FrameSink): BackendCall? {
        val waiting = TimeSource.Monotonic.markNow()
        val result = call.context?.take()
        val outcome = if (result is LiveContextResult.Ready) "ready" else (result as? LiveContextResult.Unavailable)?.reason ?: "absent"
        Telemetry.event(
            TAG, "live.context.waited", "callId" attr call.id.value, "backend" attr backend.name.value,
            "reason" attr outcome, "waitMs" attr waiting.elapsedNow().inWholeMilliseconds,
        )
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
        call.missingChatContext = context?.hasChatSnapshot != true
        return openBackendCall(call, conversation, context, stream)
    }

    /** Opens the call on the backend through the port; a refusal is told to the device as the host's own code. */
    private suspend fun openBackendCall(call: Call, conversation: ConversationId, context: LiveContext?, stream: FrameSink): BackendCall? {
        val revision = context?.binding?.substringAfterLast(':') ?: NO_REVISION
        // A contract plugin is told what may go out when its session.open is sent, after its handshake; asked once here too,
        // so a peer that is no longer authorized costs no handshake.
        val release = if (backend.isLegacyRealtime) null else contractRelease(call.authorized, context)
        val mayOpen = release?.invoke()?.let { it != ContextRelease.NOTHING } ?: (call.authorized?.invoke() != false)
        if (!mayOpen) {
            reportContextFailure(stream, call.id, "expired_revoked_or_enqueue_failed")
            return null
        }
        val prompt = if (backend.isLegacyRealtime) null else contractPrompt(context, call.manifest)
        val request = SessionOpen(
            binding = CallBinding(call.id.value, call.agent.value, conversation.value, revision),
            agent = AgentIdentity(call.agent.value, prompt?.agentName),
            persona = prompt?.persona,
            context = prompt?.context,
            opening = call.seed,
            tools = listOf(DELEGATE_TOOL),
            budgetedRevision = call.manifest?.revision.takeIf { prompt != null },
            // The legacy adapter is told who the voice is by this preamble alone; a contract plugin by persona and context.
            legacyPreamble = context?.takeIf { prompt == null }
                ?.let { ready -> LegacyPreamble(ready.binding) { outgoing -> ready.enqueue(outgoing) } },
            release = release,
        )
        val refused: BackendErrorCode = try {
            openTimed(call, request)?.let { return it }
            BackendErrorCode.SETUP_TIMEOUT
        } catch (_: PreambleRejected) {
            reportContextFailure(stream, call.id, "expired_revoked_or_enqueue_failed")
            return null
        } catch (failure: BackendFailure) {
            failure.code
        }
        return reportBackendFailure(stream, call.id, backend.name.value, refused)
    }

    private suspend fun openTimed(call: Call, request: SessionOpen): BackendCall? {
        val opening = TimeSource.Monotonic.markNow()
        val opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { backend.open(request) } ?: return null
        Telemetry.event(
            TAG, "live.backend.opened", "callId" attr call.id.value, "backend" attr backend.name.value,
            "openMs" attr opening.elapsedNow().inWholeMilliseconds, "seeded" attr (call.seed != null),
        )
        return opened
    }

    private suspend fun uploadAudio(stream: BiStream, relay: BackendCallRelay, backendCall: BackendCall) {
        try {
            IrohFrameCodec.readAll(stream.recv()) { relay.fromDevice(it) }
        } finally {
            backendCall.close()
        }
    }

    /** What the device is shown: the opening is hidden from an unseeded call, and the first answer is timed. */
    private class OutgoingFrames(private val call: Call, private val started: kotlin.time.TimeMark) {
        val opening = LiveOpeningFilter(seeded = call.seed != null)
        private var answered = false

        fun admit(raw: String): Boolean {
            if (opening.drops(raw)) return false
            observeFirstResponse(raw)
            return true
        }

        fun observeDropped() {
            if (opening.droppedFrames == 0) return
            Telemetry.event(TAG, "live.greetingSuppressed", "callId" attr call.id.value, "droppedFrames" attr opening.droppedFrames)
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

    private suspend fun relay(connection: Connection, call: Call) = coroutineScope {
        val started = TimeSource.Monotonic.markNow()
        val conversation = call.conversation.await()
        withTimeout(OPEN_TIMEOUT_MS) { connection.acceptBi() }.use { stream ->
            val backendCall = openPreparedSession(call, conversation) { IrohFrameCodec.write(stream.send(), it) } ?: return@use
            call.seed?.let { seed ->
                Telemetry.event(
                    TAG, "live.seedSent", "callId" attr call.id.value,
                    "atMs" attr started.elapsedNow().inWholeMilliseconds, "seedChars" attr seed.length,
                )
            }
            val sendLock = Mutex()
            suspend fun toDevice(raw: String) = sendLock.withLock { IrohFrameCodec.write(stream.send(), raw) }
            val outgoing = OutgoingFrames(call, started)
            val target = RelayedCallTarget(call.id, call.agent, conversation, backend.name.value)
            val judge = LiveLineJudge.forCall(
                lineDecision, call.agent.toVoiceAgentId(), call.id.value, call.readsChat, backendCall.extensions, call.manifest,
            )
            val heard = VoiceCallJournal(call.id)
            val followUps = followUpsFor(frames, call.readsChat) { feed, mayRead ->
                LiveFollowUps(backendCall, call.agent, conversation, feed, mayRead)
            }
            val relay = BackendCallRelay(
                backendCall, target, this, turns, ::toDevice, outgoing::admit, judge, heard, followUps,
                missingChatContext = { call.missingChatContext && call.readsChat?.invoke() == true },
                hostMs = { started.elapsedNow().inWholeMilliseconds },
            )
            val upload = launch { uploadAudio(stream, relay, backendCall) }
            try {
                backendCall.events.collect { relay.fromBackend(it) }
            } finally {
                outgoing.observeDropped()
                relay.cancel()
                upload.cancel()
                backendCall.close()
                // Ended or dropped, what was said goes into the call's conversation once, as the agent's own history.
                fileVoiceCall(scope, journal, call.agent, conversation, heard.record(), call.mayFile)
            }
        }
    }
}

private fun LiveContextSlot.fail() {
    Telemetry.event(TAG, "live.context.slot_failed")
    publish(null)
}

/** A call's follow-ups: only with the App Server's [frames] and a peer that may read the chat ([mayRead], asked per follow-up). */
private fun followUpsFor(
    frames: Flow<AppServerReceivedFrame>?,
    mayRead: (() -> Boolean)?,
    build: (Flow<AppServerReceivedFrame>, () -> Boolean) -> LiveFollowUps,
): LiveFollowUps? = if (frames == null || mayRead == null) null else build(frames, mayRead)

/**
 * Whether a call's record may be filed in [request]'s conversation: the chat-context rule (the peer may read that conversation)
 * held when the call started and, asked again when it ends, still holds on the peer's connection. A connection that is gone
 * (the call dropped with it) keeps the grant it had: it was not withdrawn.
 */
internal fun voiceCallFilingPermission(request: LiveContextRequest, context: AdminRpcRequestContext): () -> Boolean {
    val granted = request.mayRead(context)
    val peer = context.authenticatedEndpointId
    val refresh = context.refreshFromConnection
    return permission@{
        if (!granted) return@permission false
        val live = refresh?.let { runCatching(it).getOrNull() } ?: return@permission true
        live.authenticatedEndpointId == peer && request.mayRead(live)
    }
}

/** The active contract plugin's manifest, to size [call]'s handoff by; null (logged) when the plugin cannot be reached. */
private suspend fun readManifest(backend: ActiveVoiceBackend, call: VoiceCallId): PluginManifest? = try {
    backend.manifest()
} catch (failure: BackendFailure) {
    Telemetry.event(
        TAG, "live.context.manifestUnavailable", "callId" attr call.value, "code" attr failure.code.wire,
        level = Telemetry.Level.WARN,
    )
    null
}

/** The longest one-line persona the host can write: what decides, before the agent has been read, whether a chat fits at all. */
private val LONGEST_PERSONA = ContractPrompts.persona("x".repeat(NAME_CHARS), "x".repeat(PERSONA_CHARS)).text

/**
 * The handoff budget a contract plugin's [manifest] leaves after the longest one-line persona: its `context.max_tokens` less the
 * persona by the manifest's own tokenizer hint (section 8), capped at the largest handoff the composer sizes. Null when it leaves
 * none (a configuration error); the call then keeps its identity and loses the chat. [ContractPrompts] holds the result to both
 * bounds. Once the agent has been read, the handoff is sized by the persona actually sent instead (the other [contractBudget]).
 */
private fun contractBudget(manifest: PluginManifest): HandoffBudget? = netOfPersona(manifest, LONGEST_PERSONA.length)

/**
 * The handoff budget [manifest] leaves after the persona [meta] will really be sent as: its identity (the identity block or
 * rules) and closing, reserved first, and the agent's own persona block, all within [ContractPrompts.PERSONA_SHARE_PERCENT] of
 * the budget, or its one line. Null when that persona leaves no room.
 */
private fun contractBudget(manifest: PluginManifest, meta: LiveMeta): HandoffBudget? =
    netOfPersona(manifest, ContractPrompts.persona(meta.voiceIdentity(), manifest).chars())

/** Who [this] says the voice is, as the contract prompts take it. */
private fun LiveMeta.voiceIdentity() = VoiceIdentity(agentName, persona, identity, identityBlock)

private fun netOfPersona(manifest: PluginManifest, personaChars: Int): HandoffBudget? {
    val reserve = manifest.context.tokenizer.estimateTokens(personaChars)
    val ceiling = HandoffBudget.RANGE.endInclusive.count + reserve
    return HandoffBudget.netOfPersona(minOf(manifest.context.maxTokens, ceiling), reserve)
}

/**
 * What a contract plugin may be told, asked each time it is invoked: nothing once the peer is no longer [authorized] for the call
 * (whether or not a context was prepared) or the prepared [context] was revoked; the identity alone once the chat's release
 * lapsed (identity does not go stale, the legacy preamble's rule); otherwise all of it.
 */
private fun contractRelease(authorized: (() -> Boolean)?, context: LiveContext?): () -> ContextRelease = {
    when {
        authorized?.invoke() == false -> ContextRelease.NOTHING
        context == null || context.canRelease() -> ContextRelease.ALL
        context.stillAuthorized() -> ContextRelease.IDENTITY_ONLY
        else -> ContextRelease.NOTHING
    }
}

/**
 * What a contract plugin is told for [context]: the agent's identity and the prepared chat, fitted to [manifest]; without a
 * prepared context, the neutral persona. Whether the chat still goes out is decided when `session.open` is sent
 * ([contractRelease]).
 */
private fun contractPrompt(context: LiveContext?, manifest: PluginManifest?): ContractPrompt {
    val meta = context?.content?.meta
    val chat = context?.content?.handoff?.let(::chatHandoff)
    return ContractPrompts.assemble(meta?.voiceIdentity() ?: VoiceIdentity(null, null), chat, manifest)
}

/** The prepared handoff as the contract carries it: roles as fields, not `User:` / `Assistant:` text. */
private fun chatHandoff(handoff: LiveHandoff) =
    ChatHandoff(handoff.summary, handoff.evidence?.lines().orEmpty().mapNotNull(::contextTurn))

private fun contextTurn(line: String): ContextTurn? = TURN_ROLES.firstNotNullOfOrNull { (role, label) ->
    line.takeIf { it.startsWith("$label: ") }?.let { ContextTurn(role, it.removePrefix("$label: ")) }
}

private val TURN_ROLES = listOf(TurnRole.USER to TranscriptRole.User.label, TurnRole.ASSISTANT to TranscriptRole.Assistant.label)

/** Where the one `error` frame that tells a device its call was refused goes. */
internal fun interface FrameSink {
    suspend operator fun invoke(frame: String)
}

/** Tells the device the backend refused or could not open its call, as the host's own code, and logs the typed code. */
private suspend fun reportBackendFailure(stream: FrameSink, call: VoiceCallId, backend: String, code: BackendErrorCode): BackendCall? {
    Telemetry.event(
        TAG, "live.backend.unavailable", "callId" attr call.value, "backend" attr backend, "code" attr code.wire,
        level = Telemetry.Level.WARN,
    )
    stream(liveFailureFrame(BackendErrors.hostWire(code) ?: HostVoiceErrorCode.INTERNAL.wire))
    return null
}

private suspend fun reportContextFailure(stream: FrameSink, call: VoiceCallId, reason: String) {
    Telemetry.event(
        TAG, "live.context.unavailable", "callId" attr call.value,
        "reason" attr reason, level = Telemetry.Level.WARN,
    )
    stream(liveContextFailureFrame())
}

internal fun liveContextFailureFrame(): String = buildJsonObject {
    put("type", "error")
    putJsonObject("error") { put("code", ca.oculair.baken.data.voice.host.HostVoiceErrorCode.CONTEXT_UNAVAILABLE.wire) }
}.toString()

/** An `error` frame carrying only the host wire [code]: what a device is told when the backend could not open its call. */
internal fun liveFailureFrame(code: String): String = buildJsonObject {
    put("type", "error")
    putJsonObject("error") { put("code", code) }
}.toString()

/** Sends the handoff; a chat excerpt that went stale before the call attached is withheld, not the identity. */
internal fun LiveContext.enqueue(outgoing: SendChannel<Frame>): Boolean {
    val withChat = canRelease()
    if (!withChat && !stillAuthorized()) return false
    if (!withChat && !hasIdentity) {
        Telemetry.event(TAG, "live.context.withheld_no_identity")
        return true
    }
    if (!outgoing.trySend(Frame.Text(frame(withChat))).isSuccess) return false
    observe(if (withChat) "sent" else "sent_identity_only")
    return true
}

private const val TAG = "VoiceLive"

private const val OPEN_TIMEOUT_MS = 10_000L

/** The revision of a call that has no prepared context (a binding still names the call, agent and conversation). */
private const val NO_REVISION = "none"

/** The one tool every call offers a backend that takes tools: the hand-off to the real agent. */
private val DELEGATE_TOOL = ToolOffer(
    name = "delegate_to_chat",
    description = "Hand a request that needs outside information or action to the user's chat agent, and wait for its answer.",
    parameters = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { putJsonObject("request") { put("type", "string") } }
        putJsonArray("required") { add(JsonPrimitive("request")) }
    },
)

/** The event types that mean the model began answering; matched on the raw frame, which is never logged. */
private val FIRST_RESPONSE = listOf("\"response.created\"", "\"response.audio.delta\"")
