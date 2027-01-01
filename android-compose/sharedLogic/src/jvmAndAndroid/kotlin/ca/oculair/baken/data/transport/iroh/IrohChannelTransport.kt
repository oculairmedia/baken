package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.transport.api.SteeringTarget
import ca.oculair.baken.data.transport.iroh.steering.IrohTurnSteeringOutcome





import ca.oculair.baken.runtime.RunId

import ca.oculair.baken.runtime.ToolCallId
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.canvas.NotebookLocalStore
import ca.oculair.baken.data.controller.SyncBudgetPolicy
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.transport.ChannelTransportState
import ca.oculair.baken.data.repository.DEBUG_FORCE_IROH_URL
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.repository.shouldUseIrohTransport
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.TransportFrameEvent
import ca.oculair.baken.data.transport.api.ActiveTurnSteeringOutcome
import ca.oculair.baken.data.transport.api.AttachedFeeds
import ca.oculair.baken.data.transport.api.FrameCollectorOverflowAwareChannelTransport
import ca.oculair.baken.data.transport.api.FrameCollectorOverflowIncident
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.data.transport.api.LivenessProbingChannelTransport
import ca.oculair.baken.data.transport.api.RedialAwareChannelTransport
import ca.oculair.baken.data.transport.api.RedialWhileTurnActive
import ca.oculair.baken.data.transport.ChannelTransportDefaults
import ca.oculair.baken.data.transport.api.SubagentScopeAwareChannelTransport
import ca.oculair.baken.data.transport.api.CronRpcChannel
import ca.oculair.baken.data.transport.api.CronControlTransport
import ca.oculair.baken.data.transport.api.CronPauseCommand
import ca.oculair.baken.data.transport.api.CronResumeCommand
import ca.oculair.baken.data.transport.api.TurnStopOutcome
import ca.oculair.baken.data.controller.node.iroh.EphemeralIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.IrohSecretKeyStore
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import ca.oculair.baken.runtime.RuntimeEventDraft
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.runtime.AgentDefaultsRepository
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import java.util.UUID

import kotlin.time.Duration.Companion.milliseconds
/**
 * Mobile-compatible [IChannelTransport] backed by the App Server controller path over Iroh.
 *
 * It is selected by using an active backend URL of the form `iroh://<EndpointTicket>`.
 * This keeps the existing mobile send coordinator and [WsChatBridge] path intact while
 * swapping only the transport underneath it. The embedded/local runtime path is not touched.
 */
@Suppress("LongParameterList")
class IrohChannelTransport(
    // letta-mobile-by4vm.10: optional parent context (dispatcher + lifetime bound). The transport
    // always runs its work in its OWN job ([transportJob]) and cancels it in [close]; a caller's
    // scope is never cancelled. Null = Dispatchers.IO and no outer bound.
    scope: CoroutineScope? = null,
    private val onConnect: () -> Unit = {},
    // Test/override hook: when non-blank, used instead of the compiled DEBUG_FORCE_IROH_URL.
    // Lets the on-host harness dial a live in-process node without rebuilding the constant.
    private val forcedIrohUrl: String = "",
    private val activeConfigProvider: () -> IrohConnectConfig? = { null },
    // d6e8g.9: persistent client identity. The default is ephemeral (a fresh
    // NodeId per dial, preserving prior behavior + tests); production apps pass
    // a persisted store so the device keeps ONE stable NodeId across reconnects
    // — a prerequisite for server-side pairing (a churning NodeId can never
    // bind to a paired peer).
    private val secretKeyStore: IrohSecretKeyStore = EphemeralIrohSecretKeyStore(),
    private val externalToolRegistry: ExternalToolRegistry? = null,
    // letta-mobile-k5nbq.12: the agent's saved default cwd opens a conversation that has none yet.
    private val agentDefaults: AgentDefaultsRepository? = null,
    private val notebookDirectory: java.nio.file.Path? = null,
    private val notebookPeers: (() -> Set<String>?)? = null,
    private val testDialer: (suspend (IrohConnectConfig) -> IrohConnectionHandle)? = null,
    // Bounded window (ms) to await the server's own terminal after an abort
    // before synthesizing a cancelled terminal. Overridable so tests need not
    // wait the full production window.
    private val serverTerminalWaitMs: Long = SERVER_TERMINAL_WAIT_MS,
    // letta-mobile-wxy4s: application-level liveness probe cadence. Overridable so
    // tests can compress the loop; production MUST keep non-zero defaults (an
    // interval of 0 disables the probe entirely — guarded by
    // IrohLivenessProbeWiringTest).
    internal val livenessProbeIntervalMs: Long = LIVENESS_PROBE_INTERVAL_MS,
    internal val livenessProbeTimeoutMs: Long = LIVENESS_PROBE_TIMEOUT_MS,
    internal val livenessProbeFailuresToDeclareDead: Int = LIVENESS_PROBE_FAILURES_TO_DECLARE_DEAD,
    // letta-mobile-parg0: congestion grace is overridable so compressed tests can
    // expire young-in-flight protection without waiting the production 45s window.
    private val livenessCongestionGraceMs: Long = IrohLivenessProbe.CONGESTION_GRACE_MS,
    livenessMaxDetectionMs: Long = IrohLivenessProbe.MAX_DETECTION_MS,
    // How long an engine-owned turn's own terminal has before the observer's copy stands in.
    // Overridable so real-time tests of the fallback need not wait the production window.
    private val observerTerminalGraceMs: Long = IrohObserverIngestor.OBSERVER_TERMINAL_GRACE_MS,
    // letta-mobile-qygvv.16: how long a turn whose session closed has to publish its own terminal.
    private val sessionLossTerminalGraceMs: Long = IrohSessionLossCutOff.SESSION_LOSS_TERMINAL_GRACE_MS,
    // Process-owned store shared with canvas/document APIs; transport never closes or polls it.
    private val notebookStore: NotebookLocalStore? = null,
    // letta-mobile-by4vm.50: when this device may run cadence syncs (phones: unmetered and charging
    // or screen on). Only used against hosts that advertise ordered event_seq.
    private val syncBudget: SyncBudgetPolicy = SyncBudgetPolicy.Unlimited,
    // letta-mobile-by4vm.110.6: dial a plain ws:// App Server instead of an Iroh host.
    private val directDialer: DirectAppServerDialer? = null,
    // Remote shells use the existing endpoint for the node session and side protocols.
    remoteSessions: RemoteNodeSessionOpener? = null,
) : IChannelTransport, RedialAwareChannelTransport, LivenessProbingChannelTransport,
    FrameCollectorOverflowAwareChannelTransport, SubagentScopeAwareChannelTransport,
    CronControlTransport {
    /**
     * Owned lifecycle, cancelled by [close]. It is NOT attached as a child of [scope]'s job (an
     * idle, never-completing child would hold the caller's structured join open, e.g. runTest);
     * instead the caller's job completing or cancelling cancels it, so the caller still bounds it.
     */
    internal val transportJob: Job = SupervisorJob()
    private val parentCompletionHandle =
        scope?.coroutineContext?.get(Job)?.invokeOnCompletion { transportJob.cancel() }

    @Suppress("NoDetachedCoroutineLifecycle") // Owned: transportJob is cancelled in close().
    private val transportScope: CoroutineScope =
        CoroutineScope((scope?.coroutineContext ?: Dispatchers.IO) + transportJob)

    private val turnEvents = ca.oculair.baken.data.transport.api.ChannelTurnEventTap(
        logicalRun = { frame -> RunId(turnRegistry.getActiveTurn(IrohConversationId(frame.conversationId))
            ?.takeIf { it.turnId == frame.turnId }?.logicalRunId ?: frame.turnId) },
        abort = { agent, conversation, run ->
            // The owner's exact Stop hides that run's output at once, as [cancel] does.
            turnRegistry.getActiveTurn(IrohConversationId(conversation.value))
                ?.takeIf { it.runId == run.value }
                ?.hideOutput()
            supervisor.ready().turnEngine?.let { engine ->
                ca.oculair.baken.data.controller.AppServerRunControls(engine)
                    .stop(agent, ca.oculair.baken.data.model.ConversationId(conversation.value), run)
            } ?: false
        },
    )
    override val activeTurnEvents: ca.oculair.baken.data.transport.api.RuntimeTurnEventSource = AttachedFeeds(this, turnEvents)

    private val _state = MutableStateFlow<ChannelTransportState>(ChannelTransportState.Idle)
    override val state: StateFlow<ChannelTransportState> = _state.asStateFlow()

    private val framePublisher = IrohFramePublisher(connectionGeneration = ::currentConnectionGeneration)
    internal suspend fun refreshDisplayedTurn(runtime: ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope) {
        checkNotNull(supervisor.ready().turnEngine).refreshDisplayedTurn(runtime)
    }

    internal val runningServerTurns get() = connectionSession.serverTurns.running
    override val deviceStatuses get() = connectionSession.deviceStatuses
    override val events: SharedFlow<ServerFrame> = framePublisher.events

    override val hostCapabilities: Set<String> get() = connectionSession.hostCapabilities()
    override val hostNodeId: String? get() = connectionSession.hostNodeId()
    override val frameEvents: SharedFlow<TransportFrameEvent> = framePublisher.frameEvents
    override val collectorOverflows: SharedFlow<FrameCollectorOverflowIncident> = framePublisher.collectorOverflows
    override val frameCollectorConnectionGeneration: Long
        get() = currentConnectionGeneration()
    override fun isFrameCollectorOverflowCancellation(
        subscriptionIdentity: String,
        cancellation: CancellationException,
    ): Boolean = cancellation is FrameCollectorDetachedCancellation &&
        cancellation.subscriptionIdentity == subscriptionIdentity

    private val _redialWhileTurnActive = MutableSharedFlow<RedialWhileTurnActive>(extraBufferCapacity = 8)
    override val redialWhileTurnActive: SharedFlow<RedialWhileTurnActive> = _redialWhileTurnActive.asSharedFlow()

    /** Emit to canonical frame publisher so both direct consumers and
     *  WsChatBridge (via frameEvents) see each frame exactly once without split histories.
     *  this is the single ingest point — the publisher drops exact
     *  duplicates here, before fan-out, so no subscriber pays for them. */
    private suspend fun emitBoth(frame: ServerFrame) {
        turnEvents.publish(frame)
        // letta-mobile-34xoj: record stream activity to prevent premature reconnect
        adminRpcExecutor.recordStreamActivity()
        Telemetry.event(
            "IrohGate", "gate1.emitBoth",
            "frame" attr (frame::class.simpleName ?: ""),
            "messageId" attr IrohTransportSupport.frameMessageId(frame),
            "conversationId" attr IrohTransportSupport.frameConversationId(frame),
        )
        IrohTransportSupport.frameFlowContent(frame)?.let { (key, type, content) ->
            IrohFrameFlowDiagnostics.record("gate1.emit", key, type, content)
        }
        framePublisher.publish(frame)
    }

    /**
     * Send jobs KEYED BY conversationId.
     *
     * Previously a single process-wide slot. Starting a turn on conversation B
     * overwrote the only reference to conversation A's job, so a later
     * `cancel(B)`/teardown cancelled A's job (or vice versa) and the victim
     * conversation never settled. Concurrent map: written from `send` (caller
     * thread) and read/removed from job-completion callbacks and cancel
     * coroutines on Dispatchers.IO.
     */
    private val turnRegistry = IrohTurnRegistry()

    override fun hasActiveChatTurn(conversationId: String): Boolean =
        turnRegistry.hasActiveTurn(IrohConversationId(conversationId))

    override val hasAnyActiveChatTurn: Boolean
        get() = turnRegistry.hasAnyActiveTurn

    internal data class ActiveTurnSnapshot(
        val turnId: String,
        val runId: String,
        val hasTerminal: Boolean,
        val isTerminalCompleted: Boolean,
    )

    internal fun activeTurnSnapshot(conversationId: String): ActiveTurnSnapshot? {
        val s = turnRegistry.snapshotForTest(IrohConversationId(conversationId)) ?: return null
        return ActiveTurnSnapshot(
            turnId = s.turnId.value,
            runId = s.runId.value,
            hasTerminal = s.hasTerminal,
            isTerminalCompleted = s.isTerminalCompleted,
        )
    }

    internal fun activeSendJob(conversationId: String): Job? = turnRegistry.getSendJob(IrohConversationId(conversationId))
    internal fun activeTurnsCount(): Int = turnRegistry.activeTurnsCount()
    internal fun activeSendJobsCount(): Int = turnRegistry.activeSendJobsCount()

    private var explicitConfig: IrohConnectConfig? = null

    private val notebookHandlerFactory =
        IrohTransportSupport.createNotebookHandlerFactory(notebookPeers?.invoke(), notebookStore, notebookDirectory)

    private var relayModes: ca.oculair.baken.data.runtime.PermissionModeRegistry? = null

    /** Bind the session's approval controls before the first dial. */
    fun bindPermissionModes(modes: ca.oculair.baken.data.runtime.PermissionModeRegistry) {
        relayModes = modes
    }

    private val irohDialer = IrohDialer(
        scope = transportScope,
        secretKeyStore = secretKeyStore,
        onConnectionLost = { reason, handle -> supervisor.onConnectionLostAsync(reason, handle) },
        engineFactory = { IrohTransportEngine(it, externalToolRegistry, agentDefaults, relayModes, directDialer != null) },
        notebookHandlerFactory = notebookHandlerFactory,
        syncBudget = syncBudget,
        remoteSessions = remoteSessions,
        onSessionDenied = { handle -> supervisor.onPeerRefused(handle) },
    )

    // Explicit type: this field and `livenessProbe` reference each other through
    // their lambdas, which defeats type inference.
    private val supervisor: IrohConnectionSupervisor = IrohConnectionSupervisor(
        scope = transportScope,
        configProvider = { explicitConfig ?: activeConfigProvider() },
        dialer = { config -> testDialer?.invoke(config) ?: dialConnection(config) },
        onStateChanged = ::handleSupervisorStateChange,
        readyTimeout = directDialer?.readyTimeout ?: DEFAULT_READY_TIMEOUT,
    )

    init {
        if (notebookHandlerFactory != null) {
            IrohTransportSupport.launchNotebook(transportScope) { irohDialer.startNotebook() }
        }
    }

    private val siblingSlot = kotlinx.coroutines.sync.Mutex()

    /** One read-only sibling at a time. A busy, detached or unpaired channel never initiates a dial. */
    internal suspend fun <T : Any> withPairedEndpoint(
        primary: String,
        agent: String,
        block: suspend (computer.iroh.Endpoint, () -> Boolean, JsonObject, suspend () -> Boolean) -> T?,
    ): T? {
        if (!siblingSlot.tryLock()) return null
        return try {
            borrowPairedEndpoint(supervisor.state, primary, agent, block)
        } finally {
            siblingSlot.unlock()
        }
    }

    /** Host may await notebook readiness without initiating an App Server dial. */
    suspend fun startNotebook() {
        irohDialer.startNotebook()
    }

    /**
     * The host connection while it is ready, else null: side protocols that share its endpoint
     * (shared canvases, see [IrohCanvasRelayClient]) connect and reconnect on this.
     */
    val readyHandle: kotlinx.coroutines.flow.Flow<IrohConnectionHandle?>
        get() = supervisor.state
            .map { (it as? IrohConnectionState.Ready)?.handle }
            .distinctUntilChanged { a, b -> a === b }

    /**
     * The session ended for good, so every turn it carried must
     * still end. The engine's turns end through the router, and the cut-off lets each publish its
     * own terminal before its job is cancelled, standing in with a synthetic one when none arrives
     * in time. A redial is not an end: the engine carries its turns across it.
     */
    private fun endSessionTurns(reason: String) {
        irohDialer.endSessionTurns()
        sessionLossCutOff.cutOff(reason)
    }

    private val sessionLossCutOff by lazy {
        IrohSessionLossCutOff(
            scope = transportScope,
            registry = turnRegistry,
            emitBoth = ::emitBoth,
            graceMs = sessionLossTerminalGraceMs,
        )
    }

    private suspend fun dialConnection(config: IrohConnectConfig): IrohConnectionHandle {
        directDialer?.let { return irohDialer.attachDirect(it.dial(config), config) }
        val forcedUrl = forcedIrohUrl.takeIf { it.isNotBlank() } ?: DEBUG_FORCE_IROH_URL.takeIf { it.isNotBlank() }
        return irohDialer.dial(
            config = config,
            effectiveUrlOverride = forcedUrl,
            onConnecting = {
                _state.value = ChannelTransportState.Connecting()
                onConnect()
            },
        )
    }

    override val toolsetStates get() = connectionSession.toolsetStates

    /** Counts this transport's connections: every Ready is a new one, even to the same endpoint and session id. */
    private val connectionEpochs = java.util.concurrent.atomic.AtomicLong()

    /**
     * A published `Connected` always has its host capabilities: on Ready the session installs them first and the
     * state is published after, so a collector that reads [hostCapabilities] the instant it sees the connection
     * never finds them empty. Any other state is published first and the session cleared after, so a collector
     * never reads capabilities as present on a connection that is already gone from the state.
     */
    private fun handleSupervisorStateChange(state: IrohConnectionState) {
        if (state is IrohConnectionState.Ready) connectionSession.onReady(state.handle)
        _state.value = state.toChannelTransportState(
            connectionEpoch = if (state is IrohConnectionState.Ready) connectionEpochs.incrementAndGet() else connectionEpochs.get(),
        )
        if (state is IrohConnectionState.Ready) {
            notifyRedialIfTurnActive()
            // A direct socket reports its own close; its admin_rpc is in process, so a probe proves nothing.
            if (directDialer == null) livenessProbe.start(state.handle)
        } else {
            connectionSession.onNotReady()
            updateInterruptedTurns(state)
            state.sessionEndReason()?.let(::endSessionTurns)
            livenessProbe.stop("state:${state::class.simpleName}")
        }
    }

    private fun updateInterruptedTurns(state: IrohConnectionState) {
        when (state) {
            is IrohConnectionState.Degraded -> {
                if (state.reason == IROH_CONFIG_CHANGED) turnRegistry.clearInterruptedTurns()
                else turnRegistry.rememberInterruptedTurns()
            }
            else -> Unit
        }
    }

    // letta-mobile-53k65.10: Generation-scoped Admin RPC executor and retry state.
    private val adminRpcExecutor = IrohAdminRpcExecutor(
        IrohAdminRpcExecutor.Dependencies(
            supervisor = supervisor,
            connectionGeneration = ::currentConnectionGeneration,
            onRequestObserved = { request ->
                if (request.method == "message.list") {
                    IrohViewedConversation.fromMessageListPath(request.path)
                        ?.let(connectionSession::recordViewedConversation)
                }
            },
        ),
    )

    private val cronRpcClient = CronRpcChannel(
        rpcCall = { method, path, body -> adminRpc(method, path, body) },
    )

    private val subagentRpcClient = IrohSubagentRpcClient(
        readyHandle = { supervisor.ready() },
        currentScope = { observerIngestor.currentSubagentScope() },
        adminRpc = { method, path, body -> adminRpc(method, path, body) },
    )

    /**
     * Application-level connection liveness. QUIC state alone
     * cannot detect a black-holed peer — the transport's unacked keepalive datagram
     * keeps resetting the idle timer — so [IrohLivenessProbe] periodically opens a
     * fresh bidi stream instead. See that class for the full root cause.
     */
    private val livenessProbe = IrohLivenessProbe(
        intervalMs = livenessProbeIntervalMs,
        timeoutMs = livenessProbeTimeoutMs,
        failuresToDeclareDead = livenessProbeFailuresToDeclareDead,
        maxDetectionMs = livenessMaxDetectionMs,
        millisSinceLastProofOfLife = { adminRpcExecutor.millisSinceLastProofOfLife() },
        adminRpcPathEvidence = { windowMs ->
            adminRpcExecutor.pathEvidence(windowMs = windowMs, graceMs = livenessCongestionGraceMs)
        },
        // Wall clock (IO, never a caller's test dispatcher), but bounded by [transportJob]: an owner
        // that ends without disconnect()/close() ends the loop too instead of leaving it probing forever.
        runtime = IrohLivenessProbe.Runtime(scope = transportScope + Dispatchers.IO),
        // Attribution is MANDATORY (r3i1z): an unattributed loss report landing
        // after a redial destroys the healthy NEW handle.
        reportConnectionLost = { reason, handle -> supervisor.onConnectionLostAsync(reason, handle) },
    )

    /** Test/wiring visibility: is the liveness probe currently armed? */
    internal val isLivenessProbeArmed: Boolean get() = livenessProbe.isArmed

    override fun probeNow() = livenessProbe.probeNow()


    // letta-mobile-r3i1z: OBSERVER INGESTION.
    //
    // Every fanned-out frame for a conversation this client is a registered viewer
    // of already ARRIVES on the transport's stream channel (IrohAppServerTransport
    // .streamFrames == streamFrameFlow). But nothing consumed that flow unless a
    // LOCAL turn's engine.runTurn was active — so frames for turns this client did
    // NOT initiate were dropped and a passive observer rendered nothing. This
    // long-lived collector fixes that: while connected it continuously ingests
    // stream_delta frames into the SAME _events/_frameEvents seam the initiator
    // uses, so observer frames reduce identically.

    // Own generation-bound observer and viewer re-subscription work in a typed
    // session so stale handles cannot mutate a successor connection.
    private val replayedTurns = ca.oculair.baken.data.transport.api.ReplayedHostTurns(turnEvents::reportHostTurns)
    private val connectionSession = IrohConnectionSession(
        replayedTurns = replayedTurns,
        scope = transportScope,
        ingestObserverFrame = { received ->
            observerIngestor.ingestObserverFrame(ObserverFrameRequest(received))
        },
        resubscribe = { conversation ->
            adminRpc(method = "message.list", path = conversation.messageListPath, body = null)
        },
    )

    private val observerIngestor: IrohObserverIngestor by lazy {
        IrohObserverIngestor(
            scope = transportScope,
            turnRegistry = turnRegistry,
            connectionGeneration = ::currentConnectionGeneration,
            emitBoth = ::emitBoth,
            adminRpc = { method, path, body -> adminRpc(method, path, body) },
            recordFrameOwnership = ::recordFrameOwnership,
            observerTerminalGraceMs = observerTerminalGraceMs,
        ).also {
            it.onDraft = turnEvents::publishDraft
            it.replayedTurns = replayedTurns
        }
    }

    private fun currentConnectionGeneration(): Long = connectionSession.currentGeneration()

    internal val turnDispatcher = IrohTurnDispatcher(
        IrohTurnDispatcherDependencies(
            scope = transportScope,
            registry = turnRegistry,
            ready = supervisor::ready,
            emitTurnFrame = ::emitTurnFrame,
            emitDraft = ::emitDraft,
            emitBoth = ::emitBoth,
            currentGeneration = connectionSession::currentGeneration,
        ),
    )

    /**
     * Recovery is announced PER CONVERSATION. Every
     * interrupted conversation, plus every still-nonterminal live turn that has
     * no interrupted snapshot, gets its own [RedialWhileTurnActive]. The
     * previous version could only ever announce ONE conversation because it
     * read single global slots.
     */
    private fun notifyRedialIfTurnActive() {
        val announced = mutableSetOf<String>()
        turnRegistry.interruptedTurnsSnapshot().forEach { recovery ->
            announced += recovery.conversationId
            if (_redialWhileTurnActive.tryEmit(recovery)) {
                turnRegistry.removeInterruptedTurn(IrohConversationId(recovery.conversationId), recovery)
            }
        }
        turnRegistry.activeTurnsSnapshot().forEach { turn ->
            if (turn.conversationId in announced || !turn.needsRedialRecovery) return@forEach
            _redialWhileTurnActive.tryEmit(
                RedialWhileTurnActive(
                    agentId = turn.agentId,
                    conversationId = turn.conversationId,
                    turnId = turn.turnId,
                    runId = turn.runId,
                ),
            )
        }
    }

    private fun recordFrameOwnership(conversationId: String, localTurn: IrohActiveTurn?) {
        val result = turnRegistry.recordFrameOwnership(IrohConversationId(conversationId), localTurn)
        if (result is IrohTurnRegistry.FrameOwnershipResult.Switched) {
            Telemetry.event(
                "IrohObserver", "ingest.ownership_switched",
                "conversationId" attr conversationId,
                "from" attr result.from.toString(),
                "to" attr result.to.toString(),
                "turnId" attr (localTurn?.turnId ?: ""),
                "otherActiveConversations" attr IrohTransportSupport.otherActiveConversationsLabel(turnRegistry, conversationId),
            )
        }
    }

    /**
     * Test seam: attaches a scripted, already-authenticated [client] as a
     * dial of this transport's one engine, for a [testDialer] that exercises redial survival.
     */
    internal suspend fun attachTestDial(config: IrohConnectConfig, client: AppServerClient): IrohConnectionHandle =
        irohDialer.attachDial(IrohDialAttachment(config, ticket = config.baseShimUrl, client = client, serverCapabilities = null))

    /** Test seam: [handle]'s connection died, as the QUIC loss watcher reports it. */
    internal fun reportConnectionLostForTest(reason: String, handle: IrohConnectionHandle) =
        supervisor.onConnectionLostAsync(reason, handle)

    /** Test/wiring visibility: current generation admin RPC retry state. */
    internal val adminRpcRetryState get() = adminRpcExecutor.currentRetryState()
    internal fun adminRpcRetryStateFor(generation: Long) = adminRpcExecutor.retryStateFor(generation)

    override suspend fun connect(baseShimUrl: String, token: String, deviceId: String, clientVersion: String) {
        explicitConfig = IrohConnectConfig(
            baseShimUrl = baseShimUrl,
            token = token,
            deviceId = deviceId,
            clientVersion = clientVersion,
        )
        Telemetry.event(
            "IrohTrace", "transport.connect.begin",
            "forced" attr DEBUG_FORCE_IROH_URL.isNotBlank(),
            "state" attr state.value::class.simpleName,
        )
        supervisor.refreshConfig()
        supervisor.ready()
        Telemetry.event("IrohTrace", "transport.connect.done", "state" attr "connected")
    }

    override fun send(
        agentId: String,
        conversationId: String,
        text: String,
        otid: String?,
        contentParts: JsonArray?,
        startNewConversation: Boolean,
    ): Boolean {
        Telemetry.event(
            "IrohTrace", "transport.send.called",
            "agentId" attr agentId,
            "conversationId" attr conversationId,
            "textLength" attr text.length,
            "state" attr state.value::class.simpleName,
        )
        val input = TurnInput.UserMessage(
            localMessageId = otid ?: IrohTransportSupport.frameId("local"),
            text = text,
            contentPartsJson = contentParts?.toString(),
        )
        return turnDispatcher.submit(IrohTurnSubmission(agentId, conversationId, input))
    }

    /** Delivers plain text to an already-owned local turn without replacing its identity. */
    override suspend fun steerActiveTurn(
        target: SteeringTarget,
        text: String,
        otid: String,
    ): ActiveTurnSteeringOutcome? = when (val outcome = turnDispatcher.steerActiveTurn(
        target = target,
        input = TurnInput.UserMessage(
            localMessageId = otid,
            text = text,
        ),
    )) {
        IrohTurnSteeringOutcome.Accepted -> ActiveTurnSteeringOutcome.Accepted
        is IrohTurnSteeringOutcome.Unacknowledged -> ActiveTurnSteeringOutcome.Unknown(outcome.reason)
        is IrohTurnSteeringOutcome.ReadyFailed -> ActiveTurnSteeringOutcome.Unknown(outcome.reason)
        is IrohTurnSteeringOutcome.NotActive -> when (outcome.reason) {
            "no_active_turn", "steering_unsupported", "engine_has_no_active_turn" -> null
            else -> ActiveTurnSteeringOutcome.Rejected
        }
        is IrohTurnSteeringOutcome.Rejected,
        IrohTurnSteeringOutcome.EngineUnavailable,
        IrohTurnSteeringOutcome.WrongAgent,
        IrohTurnSteeringOutcome.UnsupportedAttachment,
        IrohTurnSteeringOutcome.Cancelling,
        -> ActiveTurnSteeringOutcome.Rejected
    }

    /**
     * Emits a turn frame through the single exactly-one-terminal guard shared by
     * the streaming send job and [cancel]. Only the first [ServerFrame.TurnDone]
     * for a turn is forwarded; the loser is dropped. This holds no matter which
     * side (server terminal or synthetic cancel) reaches the terminal first.
     *
     * Once Stop was pressed for [turn], its content is dropped here, so the user sees output stop
     * at once instead of when the server's terminal arrives. Its lifecycle still flows, so the turn
     * settles exactly as before. The gate is keyed by [turn]; no other turn is affected.
     */
    private suspend fun emitTurnFrame(turn: IrohActiveTurn, frame: ServerFrame) {
        if (turn.stopRequested && !frame.isTurnLifecycle()) return
        if (frame is ServerFrame.TurnDone) {
            if (!emitTerminalFrame(turn, frame, IrohTerminalSource.Engine)) {
                Telemetry.event(
                    "IrohTrace", "transport.turn_done.duplicate_skipped",
                    "turnId" attr turn.turnId,
                    "runId" attr frame.runId,
                    "status" attr frame.status,
                )
            }
            return
        }
        emitBoth(frame)
    }

    /**
     * Claims terminal ownership first, then publishes and retires as one
     * non-cancellable operation. Registry inactivity therefore means the winner's
     * frame is already observable, rather than merely reserved for later emission.
     */
    private suspend fun emitTerminalFrame(
        turn: IrohActiveTurn,
        frame: ServerFrame.TurnDone,
        source: IrohTerminalSource,
    ): Boolean {
        val publication = IrohTerminalPublication(
            turn = turn,
            status = IrohTerminalStatus(frame.status),
            source = source,
        )
        if (!turnRegistry.claimTerminal(publication)) return false
        emitClaimedTerminal(publication, frame)
        return true
    }

    private suspend fun emitClaimedTerminal(
        publication: IrohTerminalPublication,
        frame: ServerFrame.TurnDone,
    ) = withContext(NonCancellable) {
        emitBoth(frame)
        turnRegistry.retireClaimed(publication)
    }

    private fun emitDraft(
        draft: RuntimeEventDraft,
        turn: IrohActiveTurn,
    ): List<ServerFrame> {
        turnEvents.publishDraft(draft, RunId(turn.logicalRunId))
        val agentId = turn.agentId
        val conversationId = turn.conversationId
        val turnId = turn.turnId
        // T5 canonical ids: the first server frame carrying the real run id
        // promotes the turn off its synthetic `iroh-run-*` placeholder. Once
        // promoted, TurnStarted is re-emitted with the real run id and EVERY
        // subsequent frame (including the terminal TurnDone) carries it, so the
        // reducer merges synthetic-live and letta-msg-* rows on run id alone —
        // no otid/semantic fallback required.
        val realRunId = draft.runId?.value?.takeIf { it.isNotBlank() }
        val promoted = realRunId != null && turnRegistry.promoteRunId(
            IrohRunPromotion(turn.token, IrohRunId(realRunId)),
        )
        val effectiveRunId = turn.runId
        Telemetry.event(
            "IrohTrace", "transport.emitDraft",
            "payload" attr (draft.payload::class.simpleName ?: ""),
            "runId" attr effectiveRunId,
            "promoted" attr promoted,
        )
        val promotionFrames: List<ServerFrame> = if (promoted) {
            Telemetry.event(
                "IrohTransport", "turn.run_id_promoted",
                "turnId" attr turnId,
                "runId" attr effectiveRunId,
            )
            listOf(
                ServerFrame.TurnStarted(
                    id = IrohTransportSupport.frameId("turn_started"),
                    ts = IrohTransportSupport.nowIso(),
                    agentId = agentId,
                    conversationId = conversationId,
                    turnId = turnId,
                    runId = effectiveRunId,
                ),
            )
        } else {
            emptyList()
        }
        return promotionFrames + payloadToServerFrames(
            payload = draft.payload,
            agentId = agentId,
            conversationId = conversationId,
            turnId = turnId,
            runId = effectiveRunId,
        )
    }

    /**
     * Shared payload -> [ServerFrame] projection used by BOTH the initiator send
     * path ([emitDraft]) and the passive OBSERVER ingestion loop
     * ([observeStreamFrames]).
     *
     * Extracting it guarantees the observer produces byte-identical frame shapes
     * to the initiator — the ONLY difference between the two paths is who supplies
     * the (agentId, conversationId, turnId, runId) context, and for
     * [RuntimeEventPayload.RemoteStreamFrame] even those are read from the wire
     * envelope first (context is only a fallback). This is the
     * "identical shape" contract: same mapper, same defaults, same output.
     */
    private fun payloadToServerFrames(
        payload: RuntimeEventPayload,
        agentId: String,
        conversationId: String,
        turnId: String,
        runId: String,
    ): List<ServerFrame> = RuntimeEventServerFrameMapper.map(
        payload = payload,
        context = RuntimeEventServerFrameMapper.Context(
            agentId = agentId,
            conversationId = conversationId,
            turnId = turnId,
            runId = runId,
        ),
    )

    /**
     * Cancel HONORS ITS ARGUMENT. Only [conversationId]'s own
     * turn and send job are touched. The previous implementation was keyed in
     * name only — it read the single global `activeTurn`/`activeSendJob` and so
     * aborted and cancelled whichever conversation happened to occupy the slot.
     * That is the reported "cancelling one conversation froze the other".
     *
     * The turn captured here is the only one this Stop ever acts on. Its output stops rendering at
     * once ([emitTurnFrame]); the abort waits for this turn's own server run id, never another's;
     * and the returned outcome is the server's answer, ready within [serverTerminalWaitMs].
     */
    override fun cancel(conversationId: String): Deferred<TurnStopOutcome>? {
        val turn = turnRegistry.getActiveTurn(IrohConversationId(conversationId))
            ?.takeUnless { it.terminalReached.isCompleted }
            ?: return cancelWithoutActiveTurn(conversationId)
        // A second press of the same turn joins the first Stop rather than aborting again.
        if (!turn.claimStop()) return turn.stopOutcome
        Telemetry.event(
            "IrohTransport", "cancel.begin",
            "conversationId" attr conversationId,
            "turnId" attr turn.turnId,
            "runId" attr turn.runId,
        )
        transportScope.launch {
            try {
                stopCapturedTurn(turn)
            } finally {
                turn.stopOutcome.complete(TurnStopOutcome.NotStopped(TurnStopOutcome.CLOSED))
            }
        }
        return turn.stopOutcome
    }

    /**
     * Asks the server to abort [turn]'s own run and reports the answer as soon as it is known, then
     * settles [turn] with exactly one terminal: the server's if it arrives within
     * [serverTerminalWaitMs] of the Stop, else a synthetic one.
     */
    private suspend fun stopCapturedTurn(turn: IrohActiveTurn) {
        val conversation = turn.token.conversationId
        // Guard against stale ActiveTurn race: if send(A) was called twice
        // quickly and this cancel captured the old ActiveTurn, aborting would
        // target the NEW turn. Only proceed if this is still the active turn.
        if (turnRegistry.getActiveTurn(conversation) !== turn) {
            turn.stopOutcome.complete(TurnStopOutcome.NotStopped(TurnStopOutcome.REPLACED))
            return
        }
        val startedAt = kotlin.time.TimeSource.Monotonic.markNow()
        // 1. Ask the server to abort this turn's run so it emits its own authoritative terminal
        //    (and closes open tool calls). Keyed by this conversation's runtime scope.
        val outcome = abortTurnWithin(turn, serverTerminalWaitMs, transportScope, turn::awaitEngineOrEnd)
        // Reported before the terminal wait: a Stop the server did not confirm must reach the
        // caller while the turn is still stopping, not after a synthetic terminal settled it.
        turn.stopOutcome.complete(outcome)
        if (outcome is TurnStopOutcome.NotStopped) {
            Telemetry.event(
                "IrohTransport", "cancel.abort_not_confirmed",
                "turnId" attr turn.turnId,
                "reason" attr outcome.reason,
                "error" attr outcome.error,
                level = Telemetry.Level.WARN,
            )
        }
        // 2. Bounded wait for the server terminal to flow through the normal
        //    streaming path (emitTurnFrame claims the single terminal).
        val remainingMs = (serverTerminalWaitMs - startedAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(0L)
        withTimeoutOrNull(remainingMs.milliseconds) { turn.terminalReached.await() }
        // 3. Fallback: only if the server never produced a terminal, synthesize
        //    a cancelled one — routed through the SAME guard so exactly one
        //    terminal is ever emitted for the turn.
        if (!turn.hasTerminal) {
            val cancelFrame = ServerFrame.TurnDone(
                id = IrohTransportSupport.frameId("cancelled"),
                ts = IrohTransportSupport.nowIso(),
                turnId = turn.turnId,
                runId = turn.runId,
                status = "cancelled",
            )
            emitTerminalFrame(turn, cancelFrame, IrohTerminalSource.CancelSynthetic)
        }
        reportStopTerminal(turn, outcome)
        // 4. Terminal settled — tear down THIS conversation's streaming job
        //    only. Keyed removal: another conversation's in-flight job is
        //    structurally unreachable from here.
        turn.job?.cancel()
        turn.job?.let { turnRegistry.unregisterSendJob(IrohSendJobRegistration(conversation, it)) }
        if (!turnRegistry.finish(turn.token)) {
            Telemetry.event(
                "IrohTransport", "cancel.turn_already_replaced",
                "conversationId" attr conversation.value,
                "turnId" attr turn.turnId,
                "currentTurnId" attr (turnRegistry.getActiveTurn(conversation)?.turnId ?: ""),
            )
        }
    }

    /** How the stopped turn ended: who emitted its terminal, and whether the server confirmed the stop. */
    private fun reportStopTerminal(turn: IrohActiveTurn, outcome: TurnStopOutcome) {
        val source = turn.terminalSource
        Telemetry.event(
            "IrohTransport", "cancel.terminal",
            "turnId" attr turn.turnId,
            "runId" attr turn.runId,
            "source" attr source?.name,
            "serverConfirmed" attr (outcome == TurnStopOutcome.Stopped),
            "outcome" attr ((outcome as? TurnStopOutcome.NotStopped)?.reason ?: outcome.toString()),
            level = if (source == IrohTerminalSource.CancelSynthetic) Telemetry.Level.WARN else Telemetry.Level.INFO,
        )
    }

    private fun cancelWithoutActiveTurn(conversationId: String): Deferred<TurnStopOutcome>? {
        turnRegistry.removeInterruptedTurn(IrohConversationId(conversationId))
        Telemetry.event(
            "IrohTransport", "cancel.no_active_turn",
            "conversationId" attr conversationId,
            "otherActiveConversations" attr IrohTransportSupport.otherActiveConversationsLabel(turnRegistry, conversationId),
        )
        turnRegistry.removeSendJob(IrohConversationId(conversationId))?.cancel()
        return null
    }

    override fun bye(): Boolean = true
    override fun subscribe(runId: String, cursor: Long): Boolean = false

    override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse =
        adminRpcExecutor.execute(AdminRpcRequest(method, path, body))

    /** Streamed requests are never retried: they go on the ready connection (its dial's own call, else its Iroh transport) once. */
    override suspend fun openLiveVoiceStream(alpn: String) = openIrohLiveVoiceStream(readyHandle, alpn)

    override fun adminRpcStream(method: String, params: JsonObject): Flow<JsonObject> =
        kotlinx.coroutines.flow.flow {
            val ready = supervisor.ready()
            val streamed = ready.adminRpcStreamCall?.invoke(method, params)
                ?: ready.transport?.adminRpcStream(method, params)
                ?: error("streamed admin_rpc requested without an active transport")
            emitAll(streamed)
        }

    override suspend fun disconnect() {
        connectionSession.stopAndJoin()
        // Claim terminal ownership before cancellation: a cancelled send job can
        // synchronously remove its turn from the registry in its completion handler.
        // Claiming first makes disconnect the deterministic terminal winner.
        val disconnectOwnedTurns = turnRegistry.claimDisconnectTerminals()
        turnRegistry.cancelSendJobs()
        disconnectOwnedTurns.forEach { turn ->
            val terminal = ServerFrame.TurnDone(
                id = IrohTransportSupport.frameId("cancelled"),
                ts = IrohTransportSupport.nowIso(),
                turnId = turn.turnId,
                runId = turn.runId,
                status = "cancelled",
            )
            emitClaimedTerminal(
                IrohTerminalPublication(
                    turn = turn,
                    status = IrohTerminalStatus(terminal.status),
                    source = IrohTerminalSource.Disconnect,
                ),
                terminal,
            )
        }
        turnRegistry.clear()
        adminRpcExecutor.clear()
        livenessProbe.stop("disconnect")
        supervisor.disconnect("disconnect")
        _state.value = ChannelTransportState.Disconnected(1000, "disconnected")
    }

    /**
     * Terminal teardown. [disconnect] keeps the instance reusable (a
     * later [connect] redials); [close] also cancels [transportJob] so every coroutine this
     * transport launched (cancel terminal waits, observers, liveness) ends with it. The
     * caller's scope, if any, stays active. The instance must not be reused after close.
     */
    suspend fun close() {
        try {
            disconnect()
        } finally {
            transportJob.cancel()
            parentCompletionHandle?.dispose()
        }
    }


    private fun IrohConnectionState.toChannelTransportState(connectionEpoch: Long): ChannelTransportState = when (this) {
        IrohConnectionState.Disconnected -> ChannelTransportState.Idle
        IrohConnectionState.Dialing,
        IrohConnectionState.Handshaking -> ChannelTransportState.Connecting()
        is IrohConnectionState.Ready -> ChannelTransportState.Connected(
            serverId = "iroh-app-server",
            sessionId = handle.sessionId,
            deviceId = handle.config.deviceId,
            a2uiEnabled = false,
            a2uiCatalog = null,
            canonicalLiveTransport = "iroh",
            connectionEpoch = connectionEpoch,
        )
        is IrohConnectionState.Degraded -> ChannelTransportState.Disconnected(0, reason, willReconnect = true)
        is IrohConnectionState.AuthFailed -> ChannelTransportState.Disconnected(4001, reason, isAuthFailure = true, willReconnect = false)
        // letta-mobile-by4vm.121.11: a terminal dial failure (the on-device runtime's one launch is over).
        is IrohConnectionState.Failed -> ChannelTransportState.Disconnected(TERMINAL_FAILURE_CODE, reason, willReconnect = false)
        IrohConnectionState.Closed -> ChannelTransportState.Disconnected(1000, "closed")
    }

    // lgns8: cron scheduling over admin_rpc. The native CronAdminHandlers already
    // serve cron.list/add/get/delete/delete_all against the live App Server; the
    // Iroh transport just bridges the IChannelTransport surface onto those methods
    // (dispatch is by method name — CRON_ADMIN_PATH is a stable cosmetic hint,
    // cron is native-only with no proxy fallback). Field mapping mirrors the native
    // AppServerCommand.CronAdd contract: a one-off `at` maps to `scheduled_for`;
    // there is no native interval (`every`) field, so an every-only add reaches the
    // handler without a `cron` and is rejected there with a clear error rather than
    // silently dropped.
    override suspend fun sendCronList(agentId: String?, conversationId: String?, timeoutMs: Long): ServerFrame.CronListResponse {
        val requestId = "iroh-cron-list-${UUID.randomUUID()}"
        return cronInvoke(
            op = "cron.list",
            requestId = requestId,
            timeoutMs = timeoutMs,
            body = buildJsonObject {
                agentId?.let { put("agent_id", it) }
                conversationId?.let { put("conversation_id", it) }
            },
            mapSuccess = { result ->
                val decoded = subagentJson.decodeFromJsonElement<CronListRpcResult>(result)
                ServerFrame.CronListResponse(id = IrohTransportSupport.frameId("cron_list"), ts = IrohTransportSupport.nowIso(),
                    requestId = requestId, success = true, tasks = decoded.tasks)
            },
            onFailure = IrohTransportSupport::cronListFailure,
        )
    }

    override suspend fun sendCronAdd(agentId: String, name: String, description: String, prompt: String,
        recurring: Boolean, cron: String?, every: String?, at: String?, timezone: String?,
        conversationId: String?, timeoutMs: Long): ServerFrame.CronAddResponse {
        val requestId = "iroh-cron-add-${UUID.randomUUID()}"
        return cronInvoke(
            op = "cron.add",
            requestId = requestId,
            timeoutMs = timeoutMs,
            body = buildJsonObject {
                put("agent_id", agentId)
                put("name", name)
                put("description", description)
                put("prompt", prompt)
                put("recurring", recurring)
                cron?.let { put("cron", it) }
                timezone?.let { put("timezone", it) }
                conversationId?.let { put("conversation_id", it) }
                // Native contract has no `every`; a one-off time is `scheduled_for`.
                at?.let { put("scheduled_for", it) }
            },
            mapSuccess = { result ->
                val decoded = subagentJson.decodeFromJsonElement<CronMutationRpcResult>(result)
                ServerFrame.CronAddResponse(id = IrohTransportSupport.frameId("cron_add"), ts = IrohTransportSupport.nowIso(),
                    requestId = requestId, success = true, task = decoded.task, warning = decoded.warning)
            },
            onFailure = IrohTransportSupport::cronAddFailure,
        )
    }

    override suspend fun sendCronGet(taskId: String, timeoutMs: Long): ServerFrame.CronGetResponse {
        val requestId = "iroh-cron-get-${UUID.randomUUID()}"
        return cronInvoke(
            op = "cron.get",
            requestId = requestId,
            timeoutMs = timeoutMs,
            body = buildJsonObject { put("task_id", taskId) },
            mapSuccess = { result ->
                val decoded = subagentJson.decodeFromJsonElement<CronMutationRpcResult>(result)
                ServerFrame.CronGetResponse(id = IrohTransportSupport.frameId("cron_get"), ts = IrohTransportSupport.nowIso(),
                    requestId = requestId, success = true, task = decoded.task)
            },
            onFailure = IrohTransportSupport::cronGetFailure,
        )
    }

    override suspend fun sendCronDelete(taskId: String, timeoutMs: Long): ServerFrame.CronDeleteResponse =
        cronTaskAction(
            op = "cron.delete",
            frameType = "cron_delete",
            timeoutMs = timeoutMs,
            body = buildJsonObject { put("task_id", taskId) },
            createSuccess = { id, ts, reqId -> ServerFrame.CronDeleteResponse(id = id, ts = ts, requestId = reqId, success = true) },
            onFailure = IrohTransportSupport::cronDeleteFailure,
        )

    override suspend fun sendCronDeleteAll(agentId: String, timeoutMs: Long): ServerFrame.CronDeleteAllResponse {
        val requestId = "iroh-cron-delete-all-${UUID.randomUUID()}"
        return cronInvoke(
            op = "cron.delete_all",
            requestId = requestId,
            timeoutMs = timeoutMs,
            body = buildJsonObject { put("agent_id", agentId) },
            mapSuccess = { result ->
                val decoded = subagentJson.decodeFromJsonElement<CronDeleteAllRpcResult>(result)
                ServerFrame.CronDeleteAllResponse(id = IrohTransportSupport.frameId("cron_delete_all"), ts = IrohTransportSupport.nowIso(),
                    requestId = requestId, success = true, count = decoded.deleted)
            },
            onFailure = IrohTransportSupport::cronDeleteAllFailure,
        )
    }

    override suspend fun sendCronPause(command: CronPauseCommand): ServerFrame.CronPauseResponse =
        cronRpcClient.sendCronPause(command)

    override suspend fun sendCronResume(command: CronResumeCommand): ServerFrame.CronResumeResponse =
        cronRpcClient.sendCronResume(command)

    internal suspend fun <T : ServerFrame> cronTaskAction(
        op: String,
        frameType: String,
        timeoutMs: Long,
        body: JsonObject,
        createSuccess: (id: String, ts: String, reqId: String) -> T,
        onFailure: (ScopedRpcFailure) -> T,
    ): T {
        val requestId = "iroh-$frameType-${UUID.randomUUID()}"
        return cronInvoke(
            op = op,
            requestId = requestId,
            timeoutMs = timeoutMs,
            body = body,
            mapSuccess = { _ ->
                createSuccess(IrohTransportSupport.frameId(frameType), IrohTransportSupport.nowIso(), requestId)
            },
            onFailure = onFailure,
        )
    }

    override suspend fun sendSubagentList(all: Boolean, timeoutMs: Long): ServerFrame.SubagentListResponse =
        invokeSubagentRpc(subagentListCall(all), currentSubagentScope(), timeoutMs)

    /** Target the caller's conversation, not the viewed one. */
    override suspend fun sendSubagentListForScope(
        scope: SubagentParentScope,
        all: Boolean,
        timeoutMs: Long,
    ): ServerFrame.SubagentListResponse = invokeSubagentRpc(
        subagentListCall(all),
        SubagentRpcScope(scope.parentConversationId, scope.parentAgentId),
        timeoutMs,
    )

    /** The host pushes a conversation's registry to its viewers; this connection views one. */
    override fun receivesSubagentPushes(scope: SubagentParentScope): Boolean =
        SUBAGENT_PUSH_CAPABILITY in hostCapabilities &&
            connectionSession.currentViewedConversationId()?.value == scope.parentConversationId

    override suspend fun dismissSubagent(
        scope: SubagentParentScope,
        toolCallId: ToolCallId,
    ): Result<List<ca.oculair.baken.data.model.SubagentEntry>> {
        if (!scope.hasDismissalIdentity()) {
            return Result.failure(IllegalArgumentException("subagent identity required"))
        }
        val requestId = "iroh-subagent-dismiss-${UUID.randomUUID()}"
        val rpcScope = SubagentRpcScope(scope.parentConversationId, scope.parentAgentId)
        val body = buildJsonObject { put("tool_call_id", toolCallId.value) }.toString()
        return invokeScopedRpc(
            requestId = requestId,
            timeoutMs = ChannelTransportDefaults.DEFAULT_CRON_TIMEOUT_MS,
            labels = ScopedRpcLabels("durable subagent dismissal unavailable", "subagent.dismiss timed out", "subagent.dismiss failed"),
            call = { subagentRpcClient.callScopedSubagentRpc("subagent.dismiss", rpcScope, body) },
            mapSuccess = { result -> Result.success(subagentJson.decodeFromJsonElement<SubagentListRpcResult>(result).subagents) },
            onFailure = { failure -> Result.failure(IllegalStateException(failure.error)) },
        )
    }

    override suspend fun sendSubagentTodos(toolCallId: String, timeoutMs: Long): ServerFrame.SubagentTodosResponse =
        invokeSubagentRpc(subagentTodosCall(toolCallId), currentSubagentScope(), timeoutMs)

    /** One `subagent.*` bridge call: its method, body, and response mapping. */
    private class SubagentRpcCall<T>(
        val method: String,
        val body: JsonObject,
        val mapSuccess: (requestId: String, result: JsonElement) -> T,
        val onFailure: (ScopedRpcFailure) -> T,
    )

    /** Shared scope check, labels and dispatch for every `subagent.*` call. */
    private suspend fun <T> invokeSubagentRpc(
        rpc: SubagentRpcCall<T>,
        rpcScope: SubagentRpcScope?,
        timeoutMs: Long,
    ): T {
        val requestId = "iroh-${rpc.method.replace('.', '-')}-${UUID.randomUUID()}"
        val scope = rpcScope
            ?: return rpc.onFailure(ScopedRpcFailure(requestId, "subagent scope unavailable; hydrate a conversation first"))
        return invokeScopedRpc(
            requestId = requestId,
            timeoutMs = timeoutMs,
            labels = ScopedRpcLabels(
                unsupported = SUBAGENT_RPC_UNSUPPORTED,
                timedOut = "${rpc.method} timed out",
                failed = "${rpc.method} failed",
            ),
            call = { subagentRpcClient.callScopedSubagentRpc(method = rpc.method, scope = scope, body = rpc.body.toString()) },
            mapSuccess = { result -> rpc.mapSuccess(requestId, result) },
            onFailure = rpc.onFailure,
        )
    }

    private fun subagentListCall(all: Boolean) = SubagentRpcCall(
        method = "subagent.list",
        body = buildJsonObject { put("all", all) },
        mapSuccess = { requestId, result ->
            val decoded = subagentJson.decodeFromJsonElement<SubagentListRpcResult>(result)
            ServerFrame.SubagentListResponse(
                id = IrohTransportSupport.frameId("subagent_list"),
                ts = IrohTransportSupport.nowIso(),
                requestId = requestId,
                success = true,
                subagents = decoded.subagents,
            )
        },
        onFailure = IrohTransportSupport::subagentListFailure,
    )

    private fun subagentTodosCall(toolCallId: String) = SubagentRpcCall(
        method = "subagent.todos",
        body = buildJsonObject { put("tool_call_id", toolCallId) },
        mapSuccess = { requestId, result ->
            val decoded = subagentJson.decodeFromJsonElement<SubagentTodosRpcResult>(result)
            ServerFrame.SubagentTodosResponse(
                id = IrohTransportSupport.frameId("subagent_todos"),
                ts = IrohTransportSupport.nowIso(),
                requestId = requestId,
                success = true,
                found = decoded.found,
                subagent = decoded.subagent,
                todos = decoded.todos,
                todosFound = decoded.todosFound,
            )
        },
        onFailure = IrohTransportSupport::subagentTodosFailure,
    )


    private data class ScopedRpcLabels(
        val unsupported: String,
        val timedOut: String,
        val failed: String,
    )

    private suspend fun <T> invokeScopedRpc(
        requestId: String,
        timeoutMs: Long,
        labels: ScopedRpcLabels,
        call: suspend () -> AppServerInboundFrame.AdminRpcResponse?,
        mapSuccess: (JsonElement) -> T,
        onFailure: (ScopedRpcFailure) -> T,
    ): T = try {
        withTimeoutOrNull(timeoutMs.milliseconds) {
            val response = call() ?: return@withTimeoutOrNull onFailure(ScopedRpcFailure(requestId, labels.unsupported))
            if (!response.success) return@withTimeoutOrNull onFailure(ScopedRpcFailure(requestId, response.error ?: labels.failed))
            val result = response.result ?: return@withTimeoutOrNull onFailure(ScopedRpcFailure(requestId, "${labels.failed}: no result"))
            mapSuccess(result)
        } ?: onFailure(ScopedRpcFailure(requestId, labels.timedOut))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        onFailure(ScopedRpcFailure(requestId, error.message ?: labels.failed))
    }

    private fun SubagentParentScope.hasDismissalIdentity(): Boolean =
        parentAgentId.isNotBlank() && parentConversationId.isNotBlank()

    private fun currentSubagentScope(): SubagentRpcScope? {
        val conversationId = connectionSession.currentViewedConversationId() ?: return null
        val agentId = turnRegistry.getActiveTurn(IrohConversationId(conversationId.value))?.agentId
        return SubagentRpcScope(conversationId.value, agentId)
    }

    /** Shared scoped-RPC labels for the cron.* bridge methods (op = the admin_rpc method). */
    private fun cronLabels(op: String) = ScopedRpcLabels(
        unsupported = CRON_RPC_UNSUPPORTED,
        timedOut = "$op timed out",
        failed = "$op failed",
    )

    /**
     * Shared cron.* bridge invocation: run [op] over admin_rpc with [body] and map
     * the result / typed failure. Collapses the per-method invokeScopedRpc + labels
     * + adminRpc boilerplate so each sendCron* is just its body + result mapping.
     */
    private suspend fun <T> cronInvoke(
        op: String,
        requestId: String,
        timeoutMs: Long,
        body: JsonObject,
        mapSuccess: (JsonElement) -> T,
        onFailure: (ScopedRpcFailure) -> T,
    ): T = invokeScopedRpc(
        requestId = requestId,
        timeoutMs = timeoutMs,
        labels = cronLabels(op),
        call = { adminRpc(method = op, path = CRON_ADMIN_PATH, body = body.toString()) },
        mapSuccess = mapSuccess,
        onFailure = onFailure,
    )

    private fun cronListFailure(failure: ScopedRpcFailure) = IrohTransportSupport.cronListFailure(failure)
    private fun cronAddFailure(failure: ScopedRpcFailure) = IrohTransportSupport.cronAddFailure(failure)
    private fun cronGetFailure(failure: ScopedRpcFailure) = IrohTransportSupport.cronGetFailure(failure)
    private fun cronDeleteFailure(failure: ScopedRpcFailure) = IrohTransportSupport.cronDeleteFailure(failure)
    private fun cronDeleteAllFailure(failure: ScopedRpcFailure) = IrohTransportSupport.cronDeleteAllFailure(failure)

    companion object {
        const val IROH_URL_PREFIX = "iroh://"
        // Bounded window to let the server's own terminal (from abort) arrive
        // before falling back to a synthetic cancelled TurnDone.
        internal const val SERVER_TERMINAL_WAIT_MS = 3_000L
        /** The close code of a terminal dial failure (WebSocket 1011, "server error"): no redial follows. */
        internal const val TERMINAL_FAILURE_CODE = 1011
        internal const val SUBAGENT_RPC_CAPABILITY = "subagent_registry_v1"

        /** A host that pushes its subagent registry to conversation viewers (host `PUSH_CAPABILITY`). */
        internal const val SUBAGENT_PUSH_CAPABILITY = "subagent_registry_push_v1"
        private const val SUBAGENT_RPC_UNSUPPORTED = "subagent registry is unavailable on this Iroh node"
        private const val CRON_RPC_UNSUPPORTED = "cron scheduling is unavailable on this Iroh node"
        private const val CRON_ADMIN_PATH = "/v1/cron"
        private val subagentJson = Json { ignoreUnknownKeys = true }
        // letta-mobile-wxy4s: liveness probe cadence lives on IrohLivenessProbe.
        internal const val LIVENESS_PROBE_INTERVAL_MS = IrohLivenessProbe.INTERVAL_MS
        internal const val LIVENESS_PROBE_TIMEOUT_MS = IrohLivenessProbe.TIMEOUT_MS
        internal const val LIVENESS_PROBE_FAILURES_TO_DECLARE_DEAD = IrohLivenessProbe.FAILURES_TO_DECLARE_DEAD
        // The debug force-Iroh override lives beside the commonMain predicate (letta-mobile-ckmub.17.1).
        fun shouldUseIroh(url: String?): Boolean = shouldUseIrohTransport(url)

        internal val READ_ONLY_ADMIN_RPC_METHODS = IrohTransportSupport.READ_ONLY_ADMIN_RPC_METHODS

        /**
         * Handles bare `iroh://`, `https://iroh://` (corrupted saved config), etc.
         *
         * delegates to the commonMain
         * [ca.oculair.baken.data.model.isIrohBackendUrl] so there is exactly ONE
         * implementation of this classification. Four independent copies used to
         * exist (here, ShimBackendDetector, ChatSendCoordinator,
         * AdminChatViewModel) and they were free to drift apart.
         */
        fun isIrohUrl(url: String?): Boolean =
            ca.oculair.baken.data.model.isIrohBackendUrl(url)

        /**
         * Strips transport-scheme noise off an iroh backend URL and returns the bare
         * dialable address/ticket. Accepts the same corrupted-config forms
         * [isIrohUrl] accepts (`https://iroh://…`, `http://iroh://…`, leading
         * whitespace) so classification and normalization can never disagree.
         */
        fun normalizeIrohAddress(url: String): String =
            url.trimStart()
                .removePrefix("https://")
                .removePrefix("http://")
                .removePrefix(IROH_URL_PREFIX)
                .trim()
    }
}

/**
 * A client-synthesized run id placeholder used before the server's real run id
 * has streamed. This TRANSPORT-LOCAL predicate governs abort/promote behavior
 * and is INTENTIONALLY kept narrow (`iroh-run-` only), separate from the shared
 * reconcile/stream-reduction classifier ([isIrohSyntheticRunId] in
 * TimelineStreamReducer.kt).
 *
 * The engine starts each send with this placeholder. A passive viewer also excludes it when
 * accepting a replay for Stop, alongside the separate observer placeholder used in timeline rows.
 */
internal fun String.isIrohSyntheticRunId(): Boolean = startsWith("iroh-run-")
