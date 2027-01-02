package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.TurnReleaseReason
import ca.oculair.baken.data.turn.TurnOutcome
import ca.oculair.baken.data.turn.releaseReason

import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.delivery.placementForOperation
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.serialization.json.JsonObject

internal class TurnShell(private val engine: AppServerTurnEngine) {
    fun run(command: TurnCommand): Flow<RuntimeEventDraft> = with(engine) { channelFlow {
        val acquiredAtMs = engine.nowMs()
        val ownerProcessRole = runCatching { engine.permissionModeProvider(command)?.name }.getOrNull()
        val leaseToken = leaseTokenSeq.incrementAndGet()
        val slot = slotFor(command)
        val queuedInput = QueuedInputTracker((command.input as? TurnInput.UserMessage)?.localMessageId)
        val leaseRef = LeaseRef(slot, leaseToken, queuedInput)
        val lease = TurnLease(
            token = leaseToken,
            runtimeId = command.runtimeId.value,
            agentId = command.agentId.value,
            conversationId = command.conversationId.value,
            acquiredAtMs = acquiredAtMs,
            phase = TurnLeasePhase.Preparing,
            ownerJob = coroutineContext[Job],
            processRole = ownerProcessRole,
            connectionGeneration = engine.connectionGenerationProvider(),
            settleDeadlineMs = engine.terminalSettleQuietMs,
            watchdogDeadlineMs = engine.turnIdleTimeoutMs,
        )
        busyOwnerReconciler.acquireOrReject(slot, lease)
        attachRelay(leaseToken)
        logAcquisition(command, lease, slot.key)
        noteConcurrentLeases(slot)
        val run = TurnRun(command, leaseRef, TurnReleaseRecord(leaseRef)) { draft -> send(draft) }
        var collector: Job? = null
        try {
            val scope = startRuntimeOrFail(run) ?: return@channelFlow
            send(command.startedDraft())
            val collectorReady = CompletableDeferred<Unit>()
            collector = launchCollector(run, scope, collectorReady)
            collectorReady.await()
            val inputFailure = sendInputOrFailure(run, scope, collector)
            Telemetry.event("IrohTurn", "input.sent")
            joinCollectorOrHandleFailure(collector, inputFailure, run.release) { failureText ->
                engine.noteOwnerTerminal(OwnerTerminalNote(RuntimeRunStatus.Failed, source = "input_rejected"), leaseRef)
                send(command.failedDraft(failureText))
            }
        } catch (cancellation: CancellationException) {
            run.release.record(TurnReleaseReason.CANCELLATION, cancellation)
            throw cancellation
        } finally {
            withContext(NonCancellable) {
                collector?.cancelAndJoin()
                releaseLease(run)
            }
        }
    }
    }
    private fun CoroutineScope.launchCollector(
        run: TurnRun,
        scope: AppServerRuntimeScope,
        collectorReady: CompletableDeferred<Unit>,
    ): Job = launch {
        try {
            run.lease.slot.apply(Event.PhaseChanged(run.lease.token, TurnLeasePhase.Streaming))
            val outcome = engine.collectFrames(run, scope, collectorReady)
            finishCollectedTurn(run, outcome)
        } catch (cancellation: CancellationException) {
            run.release.record(TurnReleaseReason.CANCELLATION, cancellation)
            throw cancellation
        } catch (error: Throwable) {
            run.release.record(TurnReleaseReason.STREAM_ERROR, error)
            throw error
        }
    }
    private suspend fun finishCollectedTurn(run: TurnRun, outcome: TurnOutcome) {
        run.release.record(outcome.releaseReason())
        if (outcome == TurnOutcome.IdleTimedOut) {
            Telemetry.event(
                "IrohTurn", "turn.idle_timeout", "agent" attr run.command.agentId.value, "idleMs" attr engine.turnIdleTimeoutMs,
            )
            engine.noteOwnerTerminal(OwnerTerminalNote(RuntimeRunStatus.Failed, source = "idle_timeout"), run.lease)
            run.emit(run.command.failedDraft("App Server turn idle for ${engine.turnIdleTimeoutMs}ms (no terminal stop_reason)"))
        }
    }
    private suspend fun CoroutineScope.startRuntimeOrFail(run: TurnRun): AppServerRuntimeScope? {
        val command = run.command
        return try {
            val refusal = checkPlacement(command)
            if (refusal == null) {
                startRuntime(command, run.lease)
            } else {
                run.release.record(TurnReleaseReason.INPUT_REJECTED)
                engine.noteOwnerTerminal(OwnerTerminalNote(RuntimeRunStatus.Failed, source = "placement_refused"), run.lease)
                run.emit(command.failedDraft(refusal.toString()))
                null
            }
        } catch (error: Throwable) {
            if (error is CancellationException && !isActive) throw error
            failStart(run, error)
            null
        }
    }
    private suspend fun checkPlacement(command: TurnCommand): JsonObject? {
        val operation = when (command.input) {
            is TurnInput.UserMessage -> "create_message"
            is TurnInput.ToolApprovalResponse -> "approval_response"
        }
        return placementForOperation(operation) {
            engine.beforeRuntimeStart(command.agentId.value)
            engine.placementRefusal(command.agentId.value)
        }
    }
    private suspend fun startRuntime(command: TurnCommand, lease: LeaseRef): AppServerRuntimeScope {
        val turnPermissionMode = engine.permissionModeProvider(command)
        lease.slot.apply(Event.PhaseChanged(lease.token, TurnLeasePhase.Starting))
        Telemetry.event("IrohTurn", "ensureRuntime.begin", "agent" attr command.agentId.value)
        return ensureRuntime(command, turnPermissionMode, lease.slot).also { scope ->
            Telemetry.event("IrohTurn", "ensureRuntime.ok", "scopeAgent" attr scope.agentId, "scopeConv" attr scope.conversationId)
        }
    }
    private suspend fun failStart(run: TurnRun, error: Throwable) {
        run.release.record(TurnReleaseReason.START_FAILED, error)
        Telemetry.event(
            "AppServerTurnEngine", "turn.start_failed",
            "key" attr run.lease.key.toString(),
            "error" attr (error::class.simpleName ?: "Throwable"),
            "message" attr (error.message ?: ""),
            level = Telemetry.Level.WARN,
        )
        engine.noteOwnerTerminal(OwnerTerminalNote(RuntimeRunStatus.Failed, source = "start_failed"), run.lease)
        run.emit(run.command.startFailedDraft(error))
    }
    private suspend fun CoroutineScope.sendInputOrFailure(
        run: TurnRun,
        scope: AppServerRuntimeScope,
        collector: Job,
    ): InputAcceptance.Failure? {
        return try {
            untilCollectorEnds(collector) { engine.inputSender.sendInput(run.command, scope, run.lease, run.emit) }
        } catch (error: Throwable) {
            if (error is CancellationException && !isActive) throw error
            InputAcceptance.SendFailed(error.message ?: error::class.simpleName ?: "unknown error")
        }
    }
    private suspend fun ensureRuntime(
        command: TurnCommand,
        turnPermissionMode: AppServerPermissionMode?,
        slot: TurnLeaseSlot,
    ): AppServerRuntimeScope {
        engine.runtimeScopeResolver(command)?.let { resolved ->
            slot.runtimeScope = resolved
            return resolved
        }
        slot.runtimeScope?.let { cached ->
            if (cached.matches(command)) return cached
        }
        val generationAtStart = engine.connectionGenerationProvider()
        val response = engine.client.runtimeStart(
            command.runtimeStart(
                RuntimeStartExtras(
                    engine.requestIdFactory(),
                    engine.agentDefaults?.newConversationCwd(command, engine.client, engine.requestIdFactory),
                    turnPermissionMode,
                    engine.clientInfo,
                ),
                engine.externalToolRegistry,
            ),
        )
        response.recordRuntimeStartTelemetry()
        if (!response.success) {
            error(response.error ?: "App Server runtime_start failed.")
        }
        val returnedRuntime = response.runtime ?: error("App Server runtime_start returned no runtime.")
        if (engine.connectionGenerationProvider() != generationAtStart) {
            slot.runtimeScope = null
            error("Connection generation superseded during runtime_start")
        }
        slot.runtimeScope = returnedRuntime
        turnPermissionMode?.let { engine.onPermissionModeInForce(returnedRuntime, it) }
            ?.let { engine.deviceState.changePermissionMode(returnedRuntime, it, report = engine.onPermissionModeInForce) }
        engine.onRuntimeEnsured(command, response, generationAtStart)
        return returnedRuntime
    }
    private fun AppServerRuntimeScope.matches(command: TurnCommand): Boolean =
        agentId == command.agentId.value && conversationId == command.conversationId.value
    private fun CoroutineScope.attachRelay(leaseToken: Long) {
        coroutineContext[TurnInputAcknowledgementListener]?.takeIf { it.relaysInput }?.let { relay ->
            engine.relayListeners.update { it + (leaseToken to relay) }
            coroutineContext.job.invokeOnCompletion { engine.relayListeners.update { it - leaseToken } }
        }
    }
    private fun logAcquisition(command: TurnCommand, lease: TurnLease, key: TurnRuntimeKey) {
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.acquired",
            "runtimeId" attr command.runtimeId.value,
            "agentId" attr command.agentId.value,
            "conversationId" attr command.conversationId.value,
            "key" attr key.toString(),
            "acquiredAtMs" attr lease.acquiredAtMs,
            "processRole" attr lease.processRole,
            "leaseToken" attr lease.token,
            "settleDeadlineMs" attr engine.terminalSettleQuietMs,
            "watchdogDeadlineMs" attr engine.turnIdleTimeoutMs,
        )
    }
}
