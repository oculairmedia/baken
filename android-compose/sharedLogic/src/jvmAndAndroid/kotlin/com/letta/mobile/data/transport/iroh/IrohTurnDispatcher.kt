package com.letta.mobile.data.transport.iroh


import com.letta.mobile.util.attr
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.runtime.ActiveTurnInputSubmission
import com.letta.mobile.data.runtime.AppServerTurnEngine
import com.letta.mobile.data.runtime.TurnRuntimeKey
import com.letta.mobile.data.transport.ServerFrame
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId as RuntimeConversationId
import com.letta.mobile.runtime.RuntimeEventDraft
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import com.letta.mobile.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Executes the engine-owned portion of an Iroh turn after [IrohTurnRegistry] has
 * atomically admitted it. Keeping dispatch outside the transport preserves the
 * registry as the lifecycle authority while preventing connection and stream
 * failure branches from accumulating in the transport facade.
 */
internal class IrohTurnDispatcher(
    private val dependencies: IrohTurnDispatcherDependencies,
) {
    private val scope get() = dependencies.scope
    private val registry get() = dependencies.registry
    private val ready get() = dependencies.ready
    private val emitTurnFrame get() = dependencies.emitTurnFrame
    private val emitDraft get() = dependencies.emitDraft
    private val currentGeneration get() = dependencies.currentGeneration

    /** Busy admission remains a coordinator-owned queue decision. */
    fun submit(submission: IrohTurnSubmission): Boolean {
        val turn = admit(submission) ?: return false
        reportConcurrentTurns(turn)
        track(launch(IrohTurnDispatch(turn, submission.input)), turn)
        return true
    }

    fun launch(request: IrohTurnDispatch): Job = scope.launch { dispatch(request) }

    private fun admit(submission: IrohTurnSubmission): IrohActiveTurn? {
        val turnId = IrohTurnId("iroh-turn-${java.util.UUID.randomUUID()}")
        val request = IrohTurnRequest(
            token = IrohTurnToken(IrohConversationId(submission.conversationId), currentGeneration(), turnId),
            runId = IrohRunId("iroh-run-${java.util.UUID.randomUUID()}"),
            agentId = IrohAgentId(submission.agentId),
            localMessageId = com.letta.mobile.data.model.MessageId(submission.input.localMessageId),
        )
        return when (val result = registry.tryStart(request)) {
            is IrohTryStartResult.Started -> result.turn
            is IrohTryStartResult.Busy -> {
                reportBusyAdmission(submission.conversationId, request, result)
                null
            }
        }
    }

    /**
     * Offers plain user text to an existing local turn without registering another Iroh turn.
     * This is intentionally separate from [submit]: callers retain the explicit outcome and decide
     * whether they may queue, surface an error, or wait for lifecycle evidence.
     */
    internal suspend fun steerActiveTurn(
        agentId: AgentId,
        conversationId: ConversationId,
        input: TurnInput.UserMessage,
    ): IrohTurnSteeringOutcome = steerActiveTurn(
        IrohTurnSubmission(
            agentId = agentId.value,
            conversationId = conversationId.value,
            input = input,
        ),
    )

    private suspend fun steerActiveTurn(submission: IrohTurnSubmission): IrohTurnSteeringOutcome =
        when (val preparation = prepareSteering(submission)) {
            is IrohSteeringPreparation.Refused -> preparation.outcome
            is IrohSteeringPreparation.Captured -> steerCaptured(preparation, submission)
        }

    private fun prepareSteering(submission: IrohTurnSubmission): IrohSteeringPreparation {
        val activeTurn = registry.getActiveTurn(IrohConversationId(submission.conversationId))
        return when {
            submission.input.contentPartsJson != null ->
                IrohSteeringPreparation.Refused(IrohTurnSteeringOutcome.UnsupportedAttachment)
            activeTurn == null -> IrohSteeringPreparation.Refused(IrohTurnSteeringOutcome.NotActive("no_active_turn"))
            activeTurn.agentId != submission.agentId -> IrohSteeringPreparation.Refused(IrohTurnSteeringOutcome.WrongAgent)
            activeTurn.stopRequested -> IrohSteeringPreparation.Refused(IrohTurnSteeringOutcome.Cancelling)
            else -> IrohSteeringPreparation.Captured(activeTurn, activeTurn.token, currentGeneration())
        }
    }

    private suspend fun steerCaptured(
        captured: IrohSteeringPreparation.Captured,
        submission: IrohTurnSubmission,
    ): IrohTurnSteeringOutcome = when (val connection = readyForSteering()) {
        is IrohSteeringConnection.Failed -> IrohTurnSteeringOutcome.ReadyFailed(connection.reason)
        is IrohSteeringConnection.Ready -> submitToCapturedTurn(captured, submission, connection.handle)
    }

    private suspend fun readyForSteering(): IrohSteeringConnection = try {
        IrohSteeringConnection.Ready(ready())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        IrohSteeringConnection.Failed(failure.message ?: failure.toString())
    }

    private suspend fun submitToCapturedTurn(
        captured: IrohSteeringPreparation.Captured,
        submission: IrohTurnSubmission,
        handle: IrohConnectionHandle,
    ): IrohTurnSteeringOutcome {
        val owner = AgentId(submission.agentId)
        if (!isCurrentSteeringOwner(captured, owner)) {
            return IrohTurnSteeringOutcome.NotActive("active_turn_is_stale")
        }
        val engine = handle.turnEngine ?: return IrohTurnSteeringOutcome.EngineUnavailable
        val command = IrohTurnDispatch(captured.turn, submission.input).command(handle.sessionId)
        val target = engine.captureActiveTurnInputTarget(command)
            ?: return IrohTurnSteeringOutcome.NotActive("engine_has_no_active_turn")
        return submitToCurrentCapture(engine, command, target, captured, owner)
    }

    private suspend fun submitToCurrentCapture(
        engine: AppServerTurnEngine,
        command: TurnCommand,
        target: com.letta.mobile.data.runtime.ActiveTurnInputTarget,
        captured: IrohSteeringPreparation.Captured,
        agentId: AgentId,
    ): IrohTurnSteeringOutcome = when {
        !isCurrentSteeringOwner(captured, agentId) -> IrohTurnSteeringOutcome.NotActive("active_turn_is_stale")
        captured.turn.stopRequested -> IrohTurnSteeringOutcome.Cancelling
        else -> when (val result = engine.submitInputToActiveTurn(command, target)) {
            is ActiveTurnInputSubmission.Accepted -> IrohTurnSteeringOutcome.Accepted
            is ActiveTurnInputSubmission.Unacknowledged -> IrohTurnSteeringOutcome.Unacknowledged(result.reason)
            is ActiveTurnInputSubmission.NotActive -> IrohTurnSteeringOutcome.NotActive(result.reason)
            is ActiveTurnInputSubmission.Rejected -> IrohTurnSteeringOutcome.Rejected(result.failure.failureReason)
        }
    }

    private fun isCurrentSteeringOwner(
        captured: IrohSteeringPreparation.Captured,
        agentId: AgentId,
    ): Boolean = currentGeneration() == captured.generation &&
        captured.turn.token == captured.token &&
        captured.turn.agentId == agentId.value &&
        registry.getActiveTurn(captured.token.conversationId) === captured.turn

    private fun reportBusyAdmission(
        conversationId: String,
        request: IrohTurnRequest,
        result: IrohTryStartResult.Busy,
    ) {
        Telemetry.event(
            "IrohTransport", "send.rejected_same_conversation_busy",
            "conversationId" attr conversationId,
            "activeTurnId" attr result.activeTurn.turnId,
            "rejectedTurnId" attr request.token.turnId.value,
        )
    }

    private fun reportConcurrentTurns(turn: IrohActiveTurn) {
        val concurrent = registry.concurrentTurns(turn.token.conversationId)
        if (concurrent.isEmpty()) return
        Telemetry.event(
            "IrohTransport", "turn.concurrent_start", "conversationId" attr turn.conversationId,
            "turnId" attr turn.turnId,
            "concurrentConversations" attr concurrent.joinToString(",") { it.conversationId },
            "concurrentTurnIds" attr concurrent.joinToString(",") { it.turnId },
        )
    }

    private fun track(job: Job, turn: IrohActiveTurn) {
        turn.job = job
        registry.registerSendJob(IrohSendJobRegistration(turn.token.conversationId, job))
        job.invokeOnCompletion {
            val removed = registry.finish(turn.token)
            if (removed && !turn.hasTerminal) {
                Telemetry.event(
                    "IrohTransport",
                    "turn.abandoned_nonterminal",
                    "conversationId" attr turn.conversationId,
                    "turnId" attr turn.turnId,
                    "runId" attr turn.runId,
                )
            } else if (!removed) {
                Telemetry.event(
                    "IrohTransport",
                    "turn.completion_after_eviction",
                    "conversationId" attr turn.conversationId,
                    "turnId" attr turn.turnId,
                    "hasTerminal" attr turn.hasTerminal,
                    "currentTurnId" attr (registry.getActiveTurn(turn.token.conversationId)?.turnId ?: ""),
                )
            }
            registry.unregisterSendJob(IrohSendJobRegistration(turn.token.conversationId, job))
        }
    }

    private suspend fun dispatch(request: IrohTurnDispatch) {
        Telemetry.event("IrohTrace", "transport.send.job_start", "turnId" attr request.turn.turnId, "runId" attr request.turn.runId)
        val handle = readyHandle(request) ?: return
        val engine = handle.turnEngine ?: error("Iroh send requested without turn engine")
        // letta-mobile-1n5py: the registry retires a turn as its terminal is published, a moment
        // before the engine releases that turn's lease. A queued send drained on that terminal
        // must wait out the release, not fail as busy.
        if (!awaitEngineRelease(engine, request)) {
            reportBusyTurn(request, engine)
            return
        }
        emitStarted(request)
        collectTurn(request, handle, engine)
    }

    private suspend fun awaitEngineRelease(engine: AppServerTurnEngine, request: IrohTurnDispatch): Boolean =
        withTimeoutOrNull(ENGINE_RELEASE_GRACE_MS.milliseconds) {
            while (engine.isBusy(request.agentId, request.conversationId)) delay(ENGINE_RELEASE_POLL_MS.milliseconds)
            true
        } ?: false

    private suspend fun readyHandle(request: IrohTurnDispatch): IrohConnectionHandle? =
        runCatching { ready() }.getOrElse { error ->
            Telemetry.event(
                "IrohTransport", "turn.ready_failed",
                "error" attr (error.message ?: error.toString()),
                "class" attr error::class.simpleName,
            )
            emitFailure(request, "iroh_connection_not_ready", error.message ?: error.toString())
            null
        }

    private suspend fun reportBusyTurn(request: IrohTurnDispatch, engine: AppServerTurnEngine) {
        val owner = engine.activeTurnOwnerFor(TurnRuntimeKey(request.agentId, request.conversationId))
        val ownerAcquiredAtMs = owner?.acquiredAtMs
        Telemetry.event(
            "IrohTransport", "turn.busy",
            "turnId" attr request.turn.turnId,
            "runId" attr request.turn.runId,
            "sendAgentId" attr request.agentId,
            "sendConversationId" attr request.conversationId,
            "sendOtid" attr request.input.localMessageId,
            "ownerRunId" attr owner?.runId,
            "ownerRuntimeId" attr owner?.runtimeId,
            "ownerAgentId" attr owner?.agentId,
            "ownerConversationId" attr owner?.conversationId,
            "ownerAcquiredAtMs" attr ownerAcquiredAtMs,
            "ownerHeldForMs" attr ownerAcquiredAtMs?.let { System.currentTimeMillis() - it },
            "ownerLastTerminal" attr owner?.lastTerminal,
            "ownerLastTerminalSource" attr owner?.lastTerminalSource,
            "ownerLastTerminalAtMs" attr owner?.lastTerminalAtMs,
            "ownerLastTerminalSeq" attr owner?.lastTerminalSeq,
            "ownerLastTerminalScopeMatched" attr owner?.lastTerminalScopeMatched,
            "ownerSettleDeadlineMs" attr owner?.settleDeadlineMs,
            "ownerWatchdogDeadlineMs" attr owner?.watchdogDeadlineMs,
            "ownerProcessRole" attr owner?.processRole,
            "ownerReleaseReason" attr owner?.releaseReason,
            "otherBusyKeys" attr engine.busyRuntimeKeys()
                .filter { it.conversationId != request.conversationId || it.agentId != request.agentId }
                .joinToString(",") { it.toString() },
        )
        emitFailure(request, "iroh_turn_engine_busy", "Iroh App Server turn engine is already busy.")
    }

    private suspend fun emitStarted(request: IrohTurnDispatch) {
        emitTurnFrame(request.turn, turnStarted(request, request.turn.runId))
    }

    private suspend fun collectTurn(
        request: IrohTurnDispatch,
        handle: IrohConnectionHandle,
        engine: AppServerTurnEngine,
    ) {
        runCatching {
            engine.runTurn(request.command(handle.sessionId)).collect { draft ->
                draft.runId?.value?.let { realRunId -> publishRunPromotion(request, realRunId) }
                emitDraft(draft, request.turn).forEach { emitTurnFrame(request.turn, it) }
            }
        }.onFailure { error -> reportCollectionFailure(request, error) }
    }

    private suspend fun publishRunPromotion(request: IrohTurnDispatch, realRunId: String) {
        if (!registry.promoteRunId(IrohRunPromotion(request.turn.token, IrohRunId(realRunId)))) return
        emitTurnFrame(request.turn, turnStarted(request, realRunId))
    }

    private fun turnStarted(request: IrohTurnDispatch, runId: String) = ServerFrame.TurnStarted(
        id = IrohTransportSupport.frameId("turn_started"),
        ts = IrohTransportSupport.nowIso(),
        agentId = request.agentId,
        conversationId = request.conversationId,
        turnId = request.turn.turnId,
        runId = runId,
    )

    private suspend fun reportCollectionFailure(request: IrohTurnDispatch, error: Throwable) {
        if (error is CancellationException) {
            Telemetry.event("IrohTransport", "turn.cancelled", "turnId" attr request.turn.turnId, "runId" attr request.turn.runId)
            return
        }
        Telemetry.event(
            "IrohTransport", "turn.failed",
            "error" attr (error.message ?: error.toString()),
            "class" attr error::class.simpleName,
        )
        emitFailure(request, "iroh_app_server_error", error.message ?: error.toString())
    }

    private suspend fun emitFailure(request: IrohTurnDispatch, code: String, message: String) {
        emitTurnFrame(
            request.turn,
            ServerFrame.Error(
                id = IrohTransportSupport.frameId("error"),
                ts = IrohTransportSupport.nowIso(),
                code = code,
                message = message,
                conversationId = request.conversationId,
                turnId = request.turn.turnId,
                runId = request.turn.runId,
            ),
        )
        emitTurnFrame(
            request.turn,
            ServerFrame.TurnDone(
                id = IrohTransportSupport.frameId("turn_done"),
                ts = IrohTransportSupport.nowIso(),
                turnId = request.turn.turnId,
                runId = request.turn.runId,
                status = "failed",
            ),
        )
    }
}

private const val ENGINE_RELEASE_GRACE_MS = 2_000L
private const val ENGINE_RELEASE_POLL_MS = 20L

private sealed interface IrohSteeringPreparation {
    data class Refused(val outcome: IrohTurnSteeringOutcome) : IrohSteeringPreparation
    data class Captured(
        val turn: IrohActiveTurn,
        val token: IrohTurnToken,
        val generation: Long,
    ) : IrohSteeringPreparation
}

private sealed interface IrohSteeringConnection {
    data class Ready(val handle: IrohConnectionHandle) : IrohSteeringConnection
    data class Failed(val reason: String) : IrohSteeringConnection
}

internal sealed interface IrohTurnSteeringOutcome {
    data object Accepted : IrohTurnSteeringOutcome
    data class Unacknowledged(val reason: String) : IrohTurnSteeringOutcome
    data class Rejected(val reason: String) : IrohTurnSteeringOutcome
    data class NotActive(val reason: String) : IrohTurnSteeringOutcome
    data class ReadyFailed(val reason: String) : IrohTurnSteeringOutcome
    data object EngineUnavailable : IrohTurnSteeringOutcome
    data object WrongAgent : IrohTurnSteeringOutcome
    data object UnsupportedAttachment : IrohTurnSteeringOutcome
    data object Cancelling : IrohTurnSteeringOutcome
}

internal data class IrohTurnDispatcherDependencies(
    val scope: CoroutineScope,
    val registry: IrohTurnRegistry,
    val ready: suspend () -> IrohConnectionHandle,
    val emitTurnFrame: suspend (IrohActiveTurn, ServerFrame) -> Unit,
    val emitDraft: (RuntimeEventDraft, IrohActiveTurn) -> List<ServerFrame>,
    val emitBoth: suspend (ServerFrame) -> Unit,
    val currentGeneration: () -> Long,
)

internal data class IrohTurnSubmission(
    val agentId: String,
    val conversationId: String,
    val input: TurnInput.UserMessage,
)

/** Immutable input for one already-admitted Iroh engine turn. */
internal data class IrohTurnDispatch(
    val turn: IrohActiveTurn,
    val input: TurnInput.UserMessage,
) {
    val agentId: String get() = turn.agentId
    val conversationId: String get() = turn.conversationId

    fun command(sessionId: String): TurnCommand = TurnCommand(
        backendId = BackendId("iroh-app-server"),
        runtimeId = RuntimeId("iroh:$sessionId"),
        agentId = AgentId(agentId),
        conversationId = RuntimeConversationId(conversationId),
        input = input,
    )
}
