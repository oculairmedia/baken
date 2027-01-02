package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnScope
import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnOutcome
import ca.oculair.baken.data.turn.arm

import ca.oculair.baken.data.turn.TurnMachine.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.TurnMachine.Kind
import ca.oculair.baken.data.turn.TurnMachine.Timer
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.snapshot
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Delivery(val event: Event, val wire: AppServerReceivedFrame? = null)

private fun AppServerReceivedFrame.facts(generation: Long): TurnMachine.Received {
    val delta = frame as? AppServerInboundFrame.StreamDelta
    val finished = frame as? AppServerInboundFrame.TurnFinished
    val external = frame as? AppServerInboundFrame.ExternalToolCallRequest
    val kind = when {
        external != null -> Kind.ExternalTool
        else -> Kind.Delta
    }
    return TurnMachine.Received(
        kind, connectionGeneration ?: generation, frame.runtime?.let { TurnScope(it.agentId, it.conversationId) },
        frameRunIdOrNull(), external?.toolCallId, frame.requestId, delta?.subagentId,
        finished?.stopReason ?: stopReasonOrNull(), eventSeqOrNull(), syncReply = frame is AppServerInboundFrame.SyncResponse,
        streamDelta = delta != null,
    )
}

internal suspend fun AppServerTurnEngine.collectFrames(
    run: TurnRun,
    scope: AppServerRuntimeScope,
    ready: CompletableDeferred<Unit>,
): TurnOutcome = coroutineScope {
    val lease = run.lease
    val token = lease.token
    val generation = lease.current?.connectionGeneration ?: return@coroutineScope TurnOutcome.StreamEnded
    lease.slot.beginLease(token, lease.queuedInput.clientMessageId)
    val (subscription, frames) = inboundSource.subscribe(scope)
    val queue = Channel<Delivery>(Channel.BUFFERED)
    val completion = TurnCompletion(token) { queue.trySend(Delivery(Event.StreamClosed(token))) }
    val processor = newTurnDraftProcessor(TurnDraftWiring(scope, run.command, lease, completion), run.emit, this)
    val modeReading = relayModes?.run {
        learnFor(run.command, scope, { learn(scope, client, requestIdFactory) }, processor::releaseApprovals)
    }
    val external = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
    val context = TurnFrameContext(scope, run.command, lease, processor, external, run.emit, completion)
    val timers = mutableMapOf<Timer, Job>()
    val policy = TurnMachine.Policy(TurnScope(lease.key.agentId, lease.key.conversationId), quietMs = terminalSettleQuietMs, idleMs = turnIdleTimeoutMs)
    var state = TurnMachine.State()
    val budget = FrameProjectionErrorBudget()
    queue.send(Delivery(Event.Start(token, generation, policy, nowMs())))
    val reader = launch(start = CoroutineStart.UNDISPATCHED) {
        SessionLossCutOff(processor, run.command, lease, inboundSource.sessionLink).endOnDetach(frames).collect {
            queue.send(Delivery(Event.Frame(token, it.facts(generation), nowMs()), it))
        }
        queue.send(Delivery(Event.StreamClosed(token)))
    }
    try {
        ready.complete(Unit)
        while (state.outcome == null) {
            val delivery = queue.receive()
            if (delivery.wire != null && isConnectionGenerationSuperseded(lease)) {
                completeAbruptTurn(context, AbruptTurnEnding.GenerationSuperseded)
                withContext(NonCancellable) { terminalAcks.acknowledge(delivery.wire) }
                continue
            }
            val step = if (delivery.event is Event.TimerFired &&
                (approvals.hasOutstanding(lease.key) || lease.queuedInput.isWatchdogPaused(isConnectionGenerationSuperseded(lease)))
            ) {
                TurnMachine.Step(state).arm(Timer.Idle, nowMs() + turnIdleTimeoutMs)
            } else TurnMachine.reduce(state, delivery.event)
            val armed = state.deadlines
            state = step.state
            for (effect in step.effects) when (effect) {
                is Effect.StartTimer -> {
                    if (delivery.event !is Event.TimerFired && (armed[effect.kind] ?: Long.MAX_VALUE) <= effect.at &&
                        timers[effect.kind]?.isActive == true
                    ) continue
                    timers.remove(effect.kind)?.cancel()
                    timers[effect.kind] = launch {
                        val fired = (delivery.event as? Event.TimerFired)?.now ?: 0L
                        delay((effect.at - maxOf(nowMs(), fired)).coerceAtLeast(0))
                        queue.send(Delivery(Event.TimerFired(token, effect.kind, maxOf(effect.at, nowMs()))))
                    }
                }
                is Effect.CancelTimer -> timers.remove(effect.kind)?.cancel()
                is Effect.Emit -> project(run, checkNotNull(delivery.wire), budget, context)
                is Effect.RunExternalTool -> {
                    val wire = checkNotNull(delivery.wire)
                    if (claimInboundControlDelivery(wire.frame, token, generation)) {
                        answerExternalToolCallIfPresent(wire, lease, external)
                        project(run, wire, budget, context)
                    }
                }
                is Effect.Skip -> {
                    if (effect.reason == "scope") completeScopeRejectedTurn(checkNotNull(delivery.wire), context)
                    Telemetry.event("TurnShell", "skip", "reason" attr effect.reason)
                }
                is Effect.RecordTerminal -> engineTerminal(effect, lease)
                is Effect.SettleTool -> settleDanglingToolCalls(run.command, setOf(effect.id), mutableSetOf(), run.emit, effect.reason)
                Effect.StopCollection -> reader.cancel()
                Effect.ClearApprovals -> approvals.clearKey(lease.key)
                Effect.Acquire, Effect.Busy, Effect.Release, Effect.SettleAbort,
                is Effect.SubmitInput, is Effect.SendAbort, is Effect.AnswerApproval -> Unit
            }
            delivery.wire?.let { withContext(NonCancellable) { terminalAcks.acknowledge(it) } }
        }
        reader.join()
        val outcome = completion.outcome ?: checkNotNull(state.outcome)
        outcome.danglingReason()?.let { reason ->
            settleDanglingToolCalls(run.command, processor.emitted, processor.returned, run.emit, reason)
        }
        outcome
    } finally {
        reader.cancel()
        timers.values.forEach { it.cancel() }
        modeReading?.cancel()
        processor.terminalSettleJob?.cancel()
        queue.cancel()
        approvals.clearKey(lease.key)
        inboundSource.unsubscribe(subscription)
    }
}

private fun AppServerTurnEngine.engineTerminal(effect: Effect.RecordTerminal, lease: LeaseRef) {
    val status = RuntimeRunStatus.entries.firstOrNull { it.name == effect.status } ?: RuntimeRunStatus.Completed
    noteOwnerTerminal(OwnerTerminalNote(status, source = effect.source), lease)
}

private suspend fun AppServerTurnEngine.project(
    run: TurnRun,
    wire: AppServerReceivedFrame,
    budget: FrameProjectionErrorBudget,
    context: TurnFrameContext,
) {
    val scope = context.runtimeScope
    val processor = context.draftProcessor
    if (context.completion.isSettled) return
    if (!run.lease.slot.runIdGate.accepts(wire, run.lease.token)) return
    val childDelta = (wire.frame as? AppServerInboundFrame.StreamDelta)?.delta as? JsonObject
    if (childDelta != null && !admitsParentStreamDelta(childDelta, scope)) return
    if (approvalSender.reanswerCachedReplay(wire.frame, scope, context.externalToolDispatchScope)) return
    if (wire.frame is AppServerInboundFrame.ControlRequest &&
        !claimInboundControlDelivery(wire.frame, run.lease.token, connectionGenerationProvider())
    ) return
    (wire.frame as? AppServerInboundFrame.UpdateDeviceStatus)?.snapshot?.currentPermissionMode?.let { onPermissionModeInForce(scope, it) }
    val ownership = run.lease.slot.bindRun(wire, run.lease.token)
    if (ownership == RunOwnership.Foreign) return
    queueHygiene.observeTurnFrame(wire.frame)
    val removal = observeQueueProgress(wire, run.lease, ownership) {
        run.emit(run.command.startedDraft(dequeued = true))
    }
    if (context.queuedFrames.skip(wire, run.lease.current?.runId, ownership)) return
    if (ownership != RunOwnership.Own && run.lease.holdsWhileQueued(wire)) return
    val slot = run.lease.slot
    val boundary = slot.boundaryGate.decideOrDrop(
        TurnBoundaryInput(wire, run.lease.current?.runId, approvals.hasOutstanding(slot.key)), scope,
    ) ?: return
    val drafts = try {
        mapper.map(run.command, wire).also { budget.recordSuccess() }
    } catch (error: Exception) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        if (budget.recordFailure() > FrameProjectionErrorBudget.MAX_CONSECUTIVE) throw error
        return
    }
    relayListeners.value[run.lease.token]?.observeMappedTerminal(wire.frame, drafts)
    slot.runIdGate.promoteAtBoundary(boundary, drafts, run.lease.token)
    boundary.withLoopIdleTerminal(drafts, run.command, run.lease.current?.runId).forEach { draft ->
        processor.process(draft, wire.eventSeqOrNull(), boundary.isAuthoritative)
    }
    if (removal.cancelsLeaseOnceProjected(true)) completeAbruptTurn(context, AbruptTurnEnding.QueuedInputCancelled)
}
