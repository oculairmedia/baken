package ca.oculair.baken.data.transport.iroh

import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.pins.wire.AgentPinsWire
import ca.oculair.baken.data.shellstate.wire.ShellStateWire
import ca.oculair.baken.data.voice.host.v2.base.HostVoiceV2Wire
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId as ModelConversationId
import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.repository.subagent.ParentContext
import ca.oculair.baken.data.repository.subagent.SubagentCorrelator
import ca.oculair.baken.data.runtime.AppServerRuntimeEventMapper
import ca.oculair.baken.data.runtime.LoopPhase
import ca.oculair.baken.data.runtime.observer.ObservedTurn
import ca.oculair.baken.data.runtime.observer.ObservedTurnTracker
import ca.oculair.baken.data.runtime.TurnBoundaryGate
import ca.oculair.baken.data.subagents.SubagentParentProjection
import ca.oculair.baken.data.transport.ServerFrame
import ca.oculair.baken.data.transport.api.HostTurnRecord
import ca.oculair.baken.data.transport.api.HostTurnState
import ca.oculair.baken.data.transport.api.ReplayedHostTurns
import ca.oculair.baken.data.transport.api.matches
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerLoopStatus
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.data.transport.appserver.AppServerTurnBoundary
import ca.oculair.baken.runtime.BackendId
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeId
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Generation-bound observer ingestion collaborator for [IrohChannelTransport].
 *
 * Encapsulates:
 * - Observer stream frame collection bound to a connection generation
 * - Mapping received StreamDelta events to ServerFrame projections via [AppServerRuntimeEventMapper] and [RuntimeEventServerFrameMapper]
 * - Dual-ingest and terminal deduplication via [IrohTurnRegistry]
 * - Parent `Agent` tool_call subagent correlation via [SubagentCorrelator]
 * - Tracked message list view path and re-subscription on reconnect
 */
internal class IrohObserverIngestor(
    private val scope: CoroutineScope,
    private val turnRegistry: IrohTurnRegistry,
    private val connectionGeneration: () -> Long,
    private val emitBoth: suspend (ServerFrame) -> Unit,
    private val adminRpc: suspend (method: String, path: String, body: String?) -> AppServerInboundFrame.AdminRpcResponse,
    private val recordFrameOwnership: (conversationId: String, localTurn: IrohActiveTurn?) -> Unit,
    private val observerMapper: AppServerRuntimeEventMapper = AppServerRuntimeEventMapper(),
    internal val subagentCorrelator: SubagentCorrelator = SubagentCorrelator(),
    // letta-mobile-p0gc: per-turn aggregated skip telemetry + cheap engine-owned
    // terminal gating; injectable sink keeps the aggregation deterministic under test.
    internal val engineOwnedSkipTelemetry: EngineOwnedSkipTelemetry = EngineOwnedSkipTelemetry(),
    /** How long the engine has to publish its own terminal before the observer's copy stands in. */
    private val observerTerminalGraceMs: Long = OBSERVER_TERMINAL_GRACE_MS,
) {
    var replayedTurns: ReplayedHostTurns? = null
    var onDraft: (ca.oculair.baken.runtime.RuntimeEventDraft, ca.oculair.baken.runtime.RunId) -> Unit = { _, _ -> }

    /** Observer terminal fallbacks waiting out their grace window, one per engine-owned turn. */
    private val pendingObserverTerminals = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val observedTurns = ObservedTurnTracker<ConversationId>()

    private val observerGeneration = atomic(0)

    @Volatile
    private var observerJob: Job? = null

    @Volatile
    internal var viewedConversationId: String? = null
        private set

    @Volatile
    internal var viewedMessageListPath: String? = null
        private set

    @Volatile
    private var resubscribeJob: Job? = null

    val isIngesting: Boolean get() = observerJob?.isActive == true
    val currentObserverGeneration: Int get() = observerGeneration.value

    fun start(request: ObserverStartRequest) {
        val handle = request.handle
        val generation = request.generation
        val streamFrames = handle.effectiveObserverStreamFrames
        if (streamFrames == null) {
            stop(ObserverStopRequest("no_observer_stream"))
            Telemetry.event("IrohObserver", "ingest.unavailable", "sessionId" attr handle.sessionId)
            return
        }
        observerJob?.cancel()
        Telemetry.event(
            "IrohObserver", "ingest.start",
            "sessionId" attr handle.sessionId,
            "generation" attr generation.toString(),
        )
        observerJob = scope.launch {
            runCatching {
                streamFrames.collect { received ->
                    if (connectionGeneration() != generation) return@collect
                    ingestObserverFrame(ObserverFrameRequest(received, generation))
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                Telemetry.event(
                    "IrohObserver", "ingest.failed",
                    "error" attr (error.message ?: error.toString()),
                    "class" attr error::class.simpleName,
                )
            }
        }
    }

    fun stop(request: ObserverStopRequest) {
        val job = observerJob ?: return
        observerJob = null
        observerGeneration.incrementAndGet()
        job.cancel()
        pendingObserverTerminals.values.forEach { it.cancel() }
        pendingObserverTerminals.clear()
        observedTurns.reset()
        Telemetry.event("IrohObserver", "ingest.stop", "reason" attr request.reason)
    }

    fun recordViewedConversationFrom(request: ViewedConversationRequest) {
        if (request.method != "message.list") return
        val conversationId = conversationIdFromMessageListPath(request.path) ?: return
        viewedConversationId = conversationId
        viewedMessageListPath = request.path
    }

    fun reSubscribeViewedConversation(request: ObserverResubscribeRequest) {
        val subscription = viewedMessageListPath?.let { path ->
            ObserverSubscription(path = path, conversationId = viewedConversationId, generation = request.generation)
        } ?: return
        resubscribeJob?.cancel()
        resubscribeJob = scope.launch { resubscribe(subscription) }
    }

    /**
     * Meridian's device-wide `agent_updated` / `conversation_updated` pushes (not App Server
     * messages, so they decode as [AppServerInboundFrame.Unknown]) are republished as
     * [ServerFrame.AgentUpdated] / [ServerFrame.ConversationUpdated], the frames the agent and
     * conversation repositories react to. The host registry's `subagents_updated`
     *  takes the same path to `SubagentRepository`.
     * Returns true when [received] was one of them.
     */
    private suspend fun republishDevicePush(received: AppServerReceivedFrame): Boolean {
        val unknown = received.frame as? AppServerInboundFrame.Unknown ?: return false
        if (unknown.type !in HOST_PUSH_TYPES) return false
        val frame = runCatching {
            DEVICE_PUSH_JSON.decodeFromJsonElement(ca.oculair.baken.data.transport.ServerFrameSerializer, received.raw)
        }.getOrNull()?.takeIf(::isDevicePushFrame)
        if (frame == null) {
            Telemetry.event("IrohObserver", "${unknown.type}.undecodable", level = Telemetry.Level.WARN)
            return true
        }
        emitBoth(frame)
        return true
    }

    private fun isDevicePushFrame(frame: ServerFrame): Boolean =
        frame is ServerFrame.ConversationActivity || frame is ServerFrame.AgentUpdated ||
            frame is ServerFrame.ConversationUpdated || frame is ServerFrame.SubagentsUpdated ||
            frame is ServerFrame.PendingApprovalsUpdated || frame is ServerFrame.PermissionModeUpdated ||
            (frame is ServerFrame.Unknown && frame.type in UNTYPED_HOST_PUSH_TYPES)

    suspend fun ingestObserverFrame(request: ObserverFrameRequest) {
        val generation = connectionGeneration()
        if (request.expectedGeneration != null && generation != request.expectedGeneration) return
        val received = request.received.forObserverGeneration(generation) ?: return
        if (!observedTurns.beginGeneration(generation)) return
        if (republishDevicePush(received)) return
        when (val frame = received.frame) {
            is AppServerInboundFrame.StreamDelta -> ingestStreamDelta(frame, received)
            is AppServerInboundFrame.TurnFinished -> ingestTurnFinished(frame, received)
            is AppServerInboundFrame.UpdateLoopStatus -> ingestLoopStatus(frame, generation)
            else -> Unit
        }
    }

    private suspend fun ingestStreamDelta(streamDelta: AppServerInboundFrame.StreamDelta, received: AppServerReceivedFrame) {
        if (!streamDelta.subagentId.isNullOrBlank()) {
            observeChildActivity(streamDelta)
            return
        }
        val scope = streamDelta.runtime
        val localTurn = turnRegistry.getActiveTurn(IrohConversationId(scope.conversationId))
        recordFrameOwnership(scope.conversationId, localTurn)
        if (localTurn != null) {
            observedTurns.clearConversation(ConversationId(scope.conversationId))
            // letta-mobile-p0gc: ONE aggregated skip event per turn (delta types +
            // counts) instead of one log line per frame.
            engineOwnedSkipTelemetry.record(
                conversationId = scope.conversationId,
                turnId = localTurn.turnId,
                deltaType = engineOwnedDeltaType(streamDelta),
            )
            projectEngineOwnedObserverDeltaIfTerminalCandidate(scope, localTurn, streamDelta, received)
            return
        }
        if (isRetiredObserverRun(streamDelta, scope.conversationId)) return
        if (isRetiredLocalTurnTail(streamDelta, received, IrohConversationId(scope.conversationId))) return
        correlateAgentFrame(streamDelta)
        projectPassiveObserverDelta(scope, sanitizeAgentReturn(streamDelta, received))
    }

    private suspend fun ingestTurnFinished(
        turnFinished: AppServerInboundFrame.TurnFinished,
        received: AppServerReceivedFrame,
    ) {
        if (!received.raw.string("subagent_id").isNullOrBlank()) return
        val scope = turnFinished.runtime
        val localTurn = turnRegistry.getActiveTurn(IrohConversationId(scope.conversationId))
        if (isRetiredObserverTurnFinished(turnFinished, scope)) return
        recordFrameOwnership(scope.conversationId, localTurn)
        if (localTurn != null) {
            // The observer fallback must obey the engine's run ownership fence.
            val matches = turnFinished.runId?.takeIf { it.isNotBlank() }?.let { it == localTurn.runId }
                ?: (turnFinished.turnId?.value == localTurn.turnId)
            if (!matches) return
            observedTurns.clearConversation(ConversationId(scope.conversationId))
            engineOwnedSkipTelemetry.record(
                conversationId = scope.conversationId,
                turnId = localTurn.turnId,
                deltaType = "turn_finished",
            )
            projectEngineOwnedObserverDelta(scope, localTurn, received)
            engineOwnedSkipTelemetry.endTurn()
            return
        }
        projectPassiveObserverTurnFinished(scope, turnFinished, received)
    }

    private suspend fun ingestLoopStatus(loopStatusFrame: AppServerInboundFrame.UpdateLoopStatus, generation: Long) {
        val scope = loopStatusFrame.runtime
        val localTurn = turnRegistry.getActiveTurn(IrohConversationId(scope.conversationId))
        recordFrameOwnership(scope.conversationId, localTurn)
        val status = loopStatusFrame.loopStatus
        if (localTurn != null) {
            observedTurns.clearConversation(ConversationId(scope.conversationId))
            return
        }
        if (status.status == "UNKNOWN") {
            observeUnknown(scope, generation)
            return
        }
        if (replayedTurns?.accepts(generation, scope, status) == false) return
        val replay = replayedTurns?.current(generation, scope.conversationId)
        val activeRun = status.activeRunIds.firstOrNull { it.isNotBlank() }
        val idle = status.status == TurnBoundaryGate.LOOP_WAITING_ON_INPUT
        when {
            !idle -> activeRun?.let { observeRunningTurn(scope, it, status, generation) }
            activeRun == null -> observeIdleLoop(scope, status, generation, replay)
        }
    }

    private fun observeUnknown(scope: AppServerRuntimeScope, generation: Long) {
        observedTurns.markUncertain(ConversationId(scope.conversationId), scope.agentId)
        val replays = replayedTurns ?: return
        val replay = replays.current(generation, scope.conversationId) ?: return
        if (replay.agentId.value == scope.agentId) replays.finish(generation, replay, HostTurnState.Unobserved)
    }

    private suspend fun observeIdleLoop(
        scope: AppServerRuntimeScope,
        status: AppServerLoopStatus,
        generation: Long,
        replay: HostTurnRecord?,
    ) {
        val current = observedTurns.completeOnIdleLoop(ConversationId(scope.conversationId))
        if (current == null) {
            // A second viewer can miss the wake. Report idle without inventing a turn identity.
            publishLoopPhase(scope, status, observed = null)
            return
        }
        if (replay != null) replayedTurns?.finish(generation, replay, HostTurnState.Finished)
        RuntimeEventServerFrameMapper.map(
            payload = RuntimeEventPayload.RunLifecycleChanged(status = RuntimeRunStatus.Completed),
            context = RuntimeEventServerFrameMapper.Context(
                agentId = current.agentId, conversationId = current.conversationId.value,
                turnId = current.turnId, runId = current.runId,
            ),
        ).forEach { emitBoth(it) }
    }

    /**
     * Another device's turn is running here. The node replays its
     * `update_loop_status` to a viewer that opens the conversation mid-turn, so this device knows a
     * turn runs before (or without) any of its deltas: the run becomes the observed turn (its idle
     * loop status completes it) and its phase reaches the status line.
     */
    private suspend fun observeRunningTurn(
        scope: AppServerRuntimeScope,
        activeRun: String,
        status: AppServerLoopStatus,
        generation: Long,
    ) {
        val turnId = status.clientMessageIdsByRunId[activeRun]?.firstOrNull { it.isNotBlank() }
        val observed = ObservedTurn(scope.agentId, ConversationId(scope.conversationId), turnId, activeRun)
        if (observedTurns.isCompleted(observed) || turnRegistry.isRetiredRun(IrohRunId(activeRun))) return
        openReplay(scope, status, generation)
        rememberRunningTurn(observed, generation)
        publishLoopPhase(scope, status, observed)
    }

    private fun openReplay(scope: AppServerRuntimeScope, status: AppServerLoopStatus, generation: Long) {
        val record = status.runningTurn(scope) ?: return
        if (turnRegistry.isRetiredTurn(IrohTurnId(record.logicalRunId.value))) return
        replayedTurns?.open(generation, record)
    }

    private fun rememberRunningTurn(observed: ObservedTurn<ConversationId>, generation: Long) {
        val previous = observedTurns.active(observed.conversationId)
        val replay = replayedTurns?.current(generation, observed.conversationId.value)
        // Joining the same replay during approval must preserve the continuing round.
        val continuing = previous?.roundContinues == true && previous.runId == observed.runId
        if (replay == null || !continuing) observedTurns.recordDelta(observed, LOOP_STATUS_FRAME_TYPE)
    }

    private suspend fun publishLoopPhase(
        scope: AppServerRuntimeScope,
        status: AppServerLoopStatus,
        observed: ObservedTurn<ConversationId>?,
    ) {
        RuntimeEventServerFrameMapper.map(
            payload = RuntimeEventPayload.LoopPhaseChanged(status.status),
            context = RuntimeEventServerFrameMapper.Context(
                agentId = scope.agentId,
                conversationId = scope.conversationId,
                turnId = observed?.turnId.orEmpty(),
                runId = observed?.runId.orEmpty(),
            ),
        ).forEach { emitBoth(it) }
    }

    /**
     *  (causal slice C): the ONLY thing the observer does with
     * an engine-owned delta is look for the local turn's [ServerFrame.TurnDone]
     * terminal fallback. Full mapping is therefore worth running ONLY for delta
     * shapes that can ever produce a TurnDone through
     * [AppServerRuntimeEventMapper] + [RuntimeEventServerFrameMapper]:
     * `stop_reason` (terminal stop reasons → Completed/Cancelled/Failed),
     * `loop_error` / `error_message` (→ Failed). Everything else maps to
     * RemoteStreamFrame / ToolCallObserved / ToolReturnObserved payloads —
     * never a TurnDone — so we skip the mapping entirely instead of
     * project-mapping every streaming token only to discard the result.
     *
     * Safety: an UNCLASSIFIABLE shape (non-object delta or missing
     * `message_type`) conservatively falls back to FULL mapping, preserving
     * exactly the pre-change behavior for anything this cheap predicate cannot
     * prove non-terminal. The observer terminal fallback itself is untouched:
     * candidates still run the full mapper pipeline and claim/emit path.
     */
    private suspend fun projectEngineOwnedObserverDeltaIfTerminalCandidate(
        scope: AppServerRuntimeScope,
        localTurn: IrohActiveTurn,
        streamDelta: AppServerInboundFrame.StreamDelta,
        received: AppServerReceivedFrame,
    ) {
        if (!isTerminalCandidate(streamDelta)) return
        projectEngineOwnedObserverDelta(scope, localTurn, received)
        // A terminal candidate ends the observer's interest in this turn —
        // flush the per-turn skip aggregate now rather than at some later turn.
        engineOwnedSkipTelemetry.endTurn()
    }

    private suspend fun resubscribe(subscription: ObserverSubscription) {
        if (connectionGeneration() != subscription.generation) return
        Telemetry.event(
            "IrohObserver", "resubscribe.begin",
            "conversationId" attr (subscription.conversationId ?: ""),
            "generation" attr subscription.generation.toString(),
        )
        runCatching {
            if (connectionGeneration() != subscription.generation) return
            adminRpc("message.list", subscription.path, null)
        }.onFailure { error ->
            if (error is CancellationException) throw error
            Telemetry.event(
                "IrohObserver", "resubscribe.failed",
                "conversationId" attr (subscription.conversationId ?: ""),
                "error" attr (error.message ?: error.toString()),
                "class" attr error::class.simpleName,
            )
        }
    }

    private fun isRetiredObserverRun(
        streamDelta: AppServerInboundFrame.StreamDelta,
        conversationId: String,
    ): Boolean {
        val delta = streamDelta.delta as? JsonObject
        val runId = delta?.string("run_id") ?: delta?.string("runId") ?: return false
        if (!turnRegistry.isRetiredRun(IrohRunId(runId))) return false
        Telemetry.event("IrohObserver", "ingest.skip_already_retired", "conversationId" attr conversationId, "runId" attr runId)
        return true
    }

    /**
     * The observer stream's copy of a local turn's frames can arrive after the
     * engine already published that turn's terminal and retired it. Projected as passive traffic, its
     * unstamped stop_reason became a second TurnDone (empty turn id) for a turn that had ended, and a
     * client counting terminals took it for the NEXT turn's. A late frame stamped with the retired
     * turn's id, or the first unstamped terminal after it, is that turn's tail and is dropped; any
     * other frame means new traffic in the conversation.
     */
    private fun isRetiredLocalTurnTail(
        streamDelta: AppServerInboundFrame.StreamDelta,
        received: AppServerReceivedFrame,
        conversation: IrohConversationId,
    ): Boolean {
        val delta = streamDelta.delta as? JsonObject
        val wireTurn = streamDeltaTurnId(received.raw, delta)
        val unstampedTerminal = wireTurn == null && isTerminalDeltaObject(delta) &&
            streamDeltaRunId(received.raw, delta) == null &&
            observedTurns.active(ConversationId(conversation.value)) == null
        val tail = when {
            wireTurn != null -> turnRegistry.claimRetiredLocalTurnTail(conversation, IrohTurnId(wireTurn))
            unstampedTerminal -> turnRegistry.claimRetiredLocalTurnTail(conversation, null)
            else -> false
        }
        if (!tail) {
            if (!isUsageOnly(delta)) turnRegistry.forgetRetiredLocalTurn(conversation)
            return false
        }
        Telemetry.event(
            "IrohObserver", "ingest.skip_retired_local_tail",
            "conversationId" attr conversation.value,
            "messageType" attr (delta?.string("message_type") ?: ""),
        )
        return true
    }

    private fun isRetiredObserverTurnFinished(
        turnFinished: AppServerInboundFrame.TurnFinished,
        scope: AppServerRuntimeScope,
    ): Boolean {
        val run = turnFinished.runId?.takeIf { it.isNotBlank() }
        val turn = turnFinished.turnId?.value?.takeIf { it.isNotBlank() }
        val retiredRun = run != null && turnRegistry.isRetiredRun(IrohRunId(run))
        val retiredTurn = turn != null && turnRegistry.isRetiredTurn(IrohTurnId(turn))
        if (!retiredRun && !retiredTurn) return false
        Telemetry.event(
            "IrohObserver", "ingest.skip_already_retired",
            "conversationId" attr scope.conversationId,
            "runId" attr (run ?: ""),
        )
        return true
    }

    private suspend fun projectPassiveObserverDelta(scope: AppServerRuntimeScope, received: AppServerReceivedFrame) {
        val delta = (received.frame as? AppServerInboundFrame.StreamDelta)?.delta as? JsonObject
        val stamp = ObservedTurn(
            scope.agentId, ConversationId(scope.conversationId),
            streamDeltaTurnId(received.raw, delta), streamDeltaRunId(received.raw, delta),
        )
        val generation = checkNotNull(received.connectionGeneration)
        val replay = replayedTurns?.current(generation, scope.conversationId)
        if (replay != null && !replay.matches(scope, stamp.turnId, stamp.runId)) {
            return publishUnrelatedDelta(scope, received, stamp, delta)
        }
        val wire = if (replay == null) stamp else stamp.copy(turnId = replay.logicalRunId.value)
        val effective = wire.withActiveIds()
        if (isTerminalDeltaObject(delta) && observedTurns.isCompleted(effective)) return
        if (publishPassiveFrames(scope, received, effective, replay)) return
        recordProjectedDelta(wire, delta, generation)
    }

    /** Preserve unrelated timeline rows without changing the exact Stop binding. */
    private suspend fun publishUnrelatedDelta(
        scope: AppServerRuntimeScope,
        received: AppServerReceivedFrame,
        stamp: ObservedTurn<ConversationId>,
        delta: JsonObject?,
    ) {
        if (isTerminalDeltaObject(delta)) return
        projectObserverFrames(scope, received, stamp, publishDraft = false).forEach { emitBoth(it) }
    }

    private fun recordProjectedDelta(wire: ObservedTurn<ConversationId>, delta: JsonObject?, generation: Long) {
        if (delta == null || connectionGeneration() != generation) return
        observedTurns.recordDelta(wire.copy(roundContinues = isContinuingStopReason(delta)), delta.string("message_type"))
    }

    /** Fill missing lifecycle stamps only for projection. The tracker records what arrived on the wire. */
    private fun ObservedTurn<ConversationId>.withActiveIds(): ObservedTurn<ConversationId> {
        val active = observedTurns.active(conversationId)
        return copy(turnId = turnId ?: active?.turnId, runId = runId ?: active?.runId)
    }

    private suspend fun projectPassiveObserverTurnFinished(
        scope: AppServerRuntimeScope,
        turnFinished: AppServerInboundFrame.TurnFinished,
        received: AppServerReceivedFrame,
    ) {
        val generation = checkNotNull(received.connectionGeneration)
        val replay = replayedTurns?.current(generation, scope.conversationId)
        val turn = turnFinished.turnId?.value?.takeIf { it.isNotBlank() }
        val run = turnFinished.runId?.takeIf { it.isNotBlank() }
        if (replay != null && !replay.matches(scope, turn, run)) return
        // A relayed turn_finished can repeat the server run in both fields.
        val incoming = ObservedTurn(
            scope.agentId, ConversationId(scope.conversationId),
            replay?.logicalRunId?.value ?: turn, run,
        )
        val effective = observedTurns.resolveTerminal(incoming) ?: return
        publishPassiveFrames(scope, received, effective, replay)
    }

    private suspend fun publishPassiveFrames(
        scope: AppServerRuntimeScope,
        received: AppServerReceivedFrame,
        effective: ObservedTurn<ConversationId>,
        replay: HostTurnRecord?,
    ): Boolean {
        val generation = checkNotNull(received.connectionGeneration)
        val frames = projectObserverFrames(scope, received, effective)
        val done = frames.firstNotNullOfOrNull { it as? ServerFrame.TurnDone }
        if (done != null && replay != null) replayedTurns?.finish(generation, replay, done.hostState())
        frames.forEach { emitBoth(it) }
        if (done != null && connectionGeneration() == generation) observedTurns.markCompleted(effective)
        return done != null
    }

    private fun projectObserverFrames(
        scope: AppServerRuntimeScope,
        received: AppServerReceivedFrame,
        observed: ObservedTurn<ConversationId>,
        publishDraft: Boolean = true,
    ): List<ServerFrame> =
        observerMapper.map(observerTurnCommand(scope.agentId, scope.conversationId), received).flatMap { draft ->
            if (received.connectionGeneration != connectionGeneration()) return@flatMap emptyList<ServerFrame>()
            val turn = observed.turnId
            if (publishDraft && turn != null) onDraft(draft, RunId(turn))
            RuntimeEventServerFrameMapper.map(
                payload = draft.payload,
                context = RuntimeEventServerFrameMapper.Context(
                    agentId = draft.agentId?.value ?: scope.agentId,
                    conversationId = draft.conversationId?.value ?: scope.conversationId,
                    turnId = turn,
                    runId = draft.runId?.value ?: observed.runId,
                ),
            )
        }

    private suspend fun projectEngineOwnedObserverDelta(
        scope: AppServerRuntimeScope,
        localTurn: IrohActiveTurn,
        received: AppServerReceivedFrame,
    ) {
        val command = observerTurnCommand(scope.agentId, scope.conversationId)
        val projectedFrames = observerMapper.map(command, received).flatMap { draft ->
            if (received.connectionGeneration != connectionGeneration()) return@flatMap emptyList<ServerFrame>()
            onDraft(draft, RunId(localTurn.logicalRunId))
            RuntimeEventServerFrameMapper.map(
                payload = draft.payload,
                context = RuntimeEventServerFrameMapper.Context(
                    agentId = draft.agentId?.value ?: scope.agentId,
                    conversationId = draft.conversationId?.value ?: scope.conversationId,
                    turnId = localTurn.turnId,
                    runId = draft.runId?.value ?: localTurn.runId,
                ),
            )
        }
        claimObserverTerminal(localTurn, projectedFrames)
    }

    /**
     * The observer's copy of an engine-owned turn's terminal is a safety net, not a race entry.
     *
     * The wrapper completes a turn on the idle loop status, and its fanned-out stop_reason reaches
     * this path before the engine has projected the reply it streamed. Claiming here at once retired
     * the turn ahead of its own deltas (device capture 2026-09-24, local-run-55: StopReason and
     * TurnDone at 20:48:03.573, every assistant delta after them), so the whole reply reached the
     * coordinator as a retired turn's tail and the timeline's turn-end repair was refused.
     *
     * The engine publishes its own terminal (turn_finished, or its settle window), so the observer
     * waits [observerTerminalGraceMs] and stands in only if the engine still has not. The claim is
     * exactly-once, so an engine terminal inside the window simply wins it. Assistant/reasoning
     * deltas stay engine-owned and are never re-emitted here.
     */
    private fun claimObserverTerminal(localTurn: IrohActiveTurn, projectedFrames: List<ServerFrame>) {
        val terminal = projectedFrames.firstOrNull { it is ServerFrame.TurnDone } as? ServerFrame.TurnDone ?: return
        if (localTurn.hasTerminal) return
        val endingFrames = projectedFrames.filter { it is ServerFrame.StopReason || it is ServerFrame.UsageStatistics }
        val key = localTurn.turnId
        if (pendingObserverTerminals[key]?.isActive == true) return
        Telemetry.event(
            "IrohObserver", "terminal.fallback_scheduled",
            "conversationId" attr localTurn.conversationId,
            "turnId" attr key,
            "graceMs" attr observerTerminalGraceMs,
        )
        val job = scope.launch {
            kotlinx.coroutines.delay(observerTerminalGraceMs)
            publishObserverTerminal(localTurn, terminal, endingFrames)
        }
        pendingObserverTerminals[key] = job
        job.invokeOnCompletion { pendingObserverTerminals.remove(key, job) }
    }

    private suspend fun publishObserverTerminal(
        localTurn: IrohActiveTurn,
        terminal: ServerFrame.TurnDone,
        endingFrames: List<ServerFrame>,
    ) {
        val publication = IrohTerminalPublication(
            turn = localTurn,
            status = IrohTerminalStatus(terminal.status),
            source = IrohTerminalSource.Observer,
        )
        if (!turnRegistry.claimTerminal(publication)) {
            Telemetry.event(
                "IrohObserver", "terminal.fallback_superseded",
                "conversationId" attr localTurn.conversationId,
                "turnId" attr localTurn.turnId,
                "terminalSource" attr (localTurn.terminalSource?.toString() ?: ""),
            )
            return
        }
        Telemetry.event(
            "IrohObserver", "terminal.fallback_claimed",
            "conversationId" attr localTurn.conversationId,
            "turnId" attr localTurn.turnId,
            level = Telemetry.Level.WARN,
        )
        // The turn's ending (stop reason / usage) goes ahead of the TurnDone, or the coordinator
        // retires the turn with an empty stop reason.
        withContext(NonCancellable) {
            endingFrames.forEach { emitBoth(it) }
            emitBoth(terminal)
            turnRegistry.retireClaimed(publication)
        }
    }

    /**
     * Tracks `Agent` dispatches and returns so [sanitizeAgentReturn] can recognise a subagent's
     * return. The host's `subagents_updated` push is the only registry
     * writer; the client correlator emits nothing.
     */
    private fun correlateAgentFrame(streamDelta: AppServerInboundFrame.StreamDelta) {
        runCatching { correlateAgentDelta(streamDelta) }
    }

    private fun correlateAgentDelta(streamDelta: AppServerInboundFrame.StreamDelta) {
        val delta = streamDelta.delta as? JsonObject ?: return
        val messageType = delta.string("message_type") ?: return
        val toolCall = delta["tool_call"]?.jsonObject
        val parent = ParentContext(
            agentId = streamDelta.runtime.agentId,
            conversationId = streamDelta.runtime.conversationId,
            runId = delta.string("run_id"),
        )
        when (messageType) {
            "tool_call_message", "approval_request_message" -> processAgentDispatch(delta, toolCall, parent)
            "tool_return_message" -> processAgentReturn(delta, toolCall, parent)
        }
    }

    private fun processAgentDispatch(
        delta: JsonObject,
        toolCall: JsonObject?,
        parent: ParentContext,
    ) {
        val name = toolCall?.string("name") ?: return
        if (name != "Agent") return
        val toolCallId = toolCall.string("tool_call_id") ?: delta.string("tool_call_id") ?: return
        val arguments = toolCall["arguments"]?.toString() ?: delta["arguments"]?.toString()
        subagentCorrelator.onAgentDispatch(toolCallId, arguments, parent)
    }

    private fun processAgentReturn(
        delta: JsonObject,
        toolCall: JsonObject?,
        parent: ParentContext,
    ) {
        val toolCallId = toolCall?.string("tool_call_id") ?: delta.string("tool_call_id") ?: return
        subagentCorrelator.onDispatchReturn(toolCallId, parent)
    }

    private fun observeChildActivity(streamDelta: AppServerInboundFrame.StreamDelta) {
        val line = SubagentParentProjection.activityLine(streamDelta.delta) ?: return
        Telemetry.event(
            "IrohObserver",
            "subagent.activity_suppressed",
            "subagentId" attr streamDelta.subagentId.orEmpty(),
            "conversationId" attr streamDelta.runtime.conversationId,
            "activityBytes" attr line.encodeToByteArray().size,
        )
    }

    private fun sanitizeAgentReturn(
        streamDelta: AppServerInboundFrame.StreamDelta,
        received: AppServerReceivedFrame,
    ): AppServerReceivedFrame {
        val delta = streamDelta.delta as? JsonObject ?: return received
        if (delta.string("message_type") != "tool_return_message") return received
        val toolCallId = delta.string("tool_call_id") ?: return received
        val body = listOf("tool_return", "output", "result")
            .firstNotNullOfOrNull { key -> delta[key]?.toString() }
            .orEmpty()
        val explicitlySubagent = body.contains("<task-notification", ignoreCase = true) ||
            delta["subagent_id"] != null || delta["task_id"] != null
        if (!explicitlySubagent && subagentCorrelator.snapshot().none { it.toolCallId == toolCallId }) return received
        val sanitized = SubagentParentProjection.sanitizedAgentReturn(
            delta = delta,
            conversationId = streamDelta.runtime.conversationId,
            messageId = delta.string("id"),
        )
        val frame = streamDelta.copy(delta = sanitized)
        val raw = JsonObject(received.raw.toMutableMap().apply { this["delta"] = sanitized })
        return received.copy(frame = frame, raw = raw)
    }

    fun currentSubagentScope(): SubagentRpcScope? {
        val conversationId = viewedConversationId ?: return null
        val agentId = turnRegistry.getActiveTurn(IrohConversationId(conversationId))?.agentId
        return SubagentRpcScope(conversationId, agentId)
    }

    fun reset() {
        resubscribeJob?.cancel()
        resubscribeJob = null
        subagentCorrelator.reset()
        observedTurns.reset()
        engineOwnedSkipTelemetry.endTurn()
    }

    private fun conversationIdFromMessageListPath(path: String): String? {
        val marker = "/v1/conversations/"
        val start = path.indexOf(marker)
        if (start < 0) return null
        val after = path.substring(start + marker.length)
        val id = after.substringBefore('/').substringBefore('?')
        return id.takeIf { it.isNotBlank() }
    }

    private data class ObserverSubscription(
        val path: String,
        val conversationId: String?,
        val generation: Long,
    )

    companion object {
        /** Meridian's device-wide agent change push; see AgentChangeNotifier on the host. */
        private const val AGENT_UPDATED_TYPE = "agent_updated"

        /** Meridian's device-wide conversation change push; see ConversationChangeNotifier on the host. */
        private const val CONVERSATION_UPDATED_TYPE = "conversation_updated"

        /** The host registry's push; see SubagentRegistryPublisher on the host. */
        private const val SUBAGENTS_UPDATED_TYPE = "subagents_updated"

        /** The frame type an observed turn records when it is learned from a loop status. */
        private const val LOOP_STATUS_FRAME_TYPE = "update_loop_status"

        private val HOST_PUSH_TYPES = setOf(
            "conversation_activity", AGENT_UPDATED_TYPE, CONVERSATION_UPDATED_TYPE, SUBAGENTS_UPDATED_TYPE,
            // letta-mobile-bzvro.40: the host's parked-approval snapshots.
            ca.oculair.baken.data.runtime.ApprovalRelay.FRAME_TYPE,
            // letta-mobile-a4tm7: another client changed a conversation's permission mode.
            ca.oculair.baken.data.runtime.PermissionModeRpc.FRAME_TYPE,
            // The host's pinned-agents and shell-state pushes: no typed frame, they stay ServerFrame.Unknown for
            // the shared pins and the shared shell state.
            NearbyJoinAdminWire.PUSH_FRAME,
            AgentPinsWire.FRAME_TYPE, ShellStateWire.FRAME_TYPE, ConversationFeedWire.FRAME_TYPE,
            // The host's voice device push: this device is no longer the active voice device (voice mode ends calmly).
            HostVoiceV2Wire.DEVICE_FRAME_TYPE,
        )

        /** The pushes that stay [ServerFrame.Unknown] for the shared clients that decode their own raw body. */
        private val UNTYPED_HOST_PUSH_TYPES = setOf(
            NearbyJoinAdminWire.PUSH_FRAME,
            AgentPinsWire.FRAME_TYPE, ShellStateWire.FRAME_TYPE, ConversationFeedWire.FRAME_TYPE, HostVoiceV2Wire.DEVICE_FRAME_TYPE,
        )

        /** Longer than the engine's settle window (1.5 s), so a healthy engine always wins. */
        internal const val OBSERVER_TERMINAL_GRACE_MS = 3_000L
        private val DEVICE_PUSH_JSON = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }


        private fun observerTurnCommand(agentId: String, conversationId: String): TurnCommand =
            TurnCommand(
                backendId = BackendId("iroh-app-server"),
                runtimeId = RuntimeId("iroh-observer"),
                agentId = AgentId(agentId),
                conversationId = ConversationId(conversationId),
                input = TurnInput.UserMessage(
                    localMessageId = "iroh-observer-$conversationId",
                    text = "",
                ),
            )
    }
}

/** Only the host's one-to-one prompt mapping can give the session a stable identity across a reconnect. */
private fun AppServerLoopStatus.runningTurn(scope: AppServerRuntimeScope): HostTurnRecord? {
    if (!scope.isReplayScope() || status != LoopPhase.ProcessingResponse.wire) return null
    val run = activeRunIds.singleOrNull()?.takeIf { it.isReplayRun() } ?: return null
    val logical = clientMessageIdsByRunId[run]?.singleOrNull()?.takeIf(String::isNotBlank) ?: return null
    return HostTurnRecord(
        AgentId(scope.agentId), ModelConversationId(scope.conversationId), RunId(logical), RunId(run), HostTurnState.Open,
    )
}

private fun AppServerRuntimeScope.isReplayScope(): Boolean {
    if (agentId.isBlank() || conversationId.isBlank()) return false
    return conversationId != IdFormats.DEFAULT_CONVERSATION_ID
}

private fun String.isReplayRun(): Boolean {
    if (isBlank() || isIrohSyntheticRunId()) return false
    return !startsWith("iroh-observer-run-")
}

private fun ServerFrame.TurnDone.hostState(): HostTurnState = when (status) {
    "completed" -> HostTurnState.Finished
    "cancelled" -> HostTurnState.Cancelled
    "failed" -> HostTurnState.Failed
    else -> HostTurnState.Unobserved
}

internal data class ObserverStartRequest(val handle: IrohConnectionHandle, val generation: Long)
internal data class ObserverStopRequest(val reason: String)
internal data class ViewedConversationRequest(val method: String, val path: String)
internal data class ObserverResubscribeRequest(val generation: Long)
internal data class ObserverFrameRequest(val received: AppServerReceivedFrame, val expectedGeneration: Long? = null)
internal data class SubagentRpcScope(val conversationId: String, val agentId: String?)

private fun JsonObject.string(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull

private fun isTerminalCandidate(streamDelta: AppServerInboundFrame.StreamDelta): Boolean {
    val delta = streamDelta.delta as? JsonObject ?: return true
    return delta.string("message_type") == null || isTerminalDeltaObject(delta)
}

private fun engineOwnedDeltaType(streamDelta: AppServerInboundFrame.StreamDelta): String {
    val delta = streamDelta.delta as? JsonObject ?: return "<non-object>"
    return delta.string("message_type") ?: "<untyped>"
}

private fun isUsageOnly(delta: JsonObject?): Boolean = when (delta?.string("message_type")) {
    "usage_statistics", "ping", "heartbeat" -> true
    else -> false
}

private fun isContinuingStopReason(delta: JsonObject): Boolean {
    if (delta.string("message_type") != "stop_reason") return false
    val reason = delta["stop_reason"]?.jsonPrimitive?.contentOrNull
        ?: delta["reason"]?.jsonPrimitive?.contentOrNull
    val boundary = AppServerStopReason.boundaryOf(reason)
    return boundary == AppServerTurnBoundary.AwaitingApproval ||
        boundary == AppServerTurnBoundary.Continuing
}

private fun isTerminalDeltaObject(delta: JsonObject?): Boolean = when (delta?.string("message_type")) {
    "stop_reason", "loop_error", "error_message" -> true
    else -> false
}
