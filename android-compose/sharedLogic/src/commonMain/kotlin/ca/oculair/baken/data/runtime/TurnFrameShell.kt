package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.TurnMachine.Effect
import ca.oculair.baken.data.runtime.TurnMachine.Event
import ca.oculair.baken.data.runtime.TurnMachine.Kind
import ca.oculair.baken.data.runtime.TurnMachine.Timer
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.util.Telemetry
import ca.oculair.baken.util.attr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
        finished != null -> Kind.TurnFinished
        external != null -> Kind.ExternalTool
        frame is AppServerInboundFrame.ControlRequest -> Kind.ApprovalRequest
        terminalMessageTypeOrNull() == "stop_reason" -> Kind.StopReason
        terminalMessageTypeOrNull() == "error_message" -> Kind.Error
        else -> Kind.Delta
    }
    return TurnMachine.Received(
        kind, connectionGeneration ?: generation, frame.runtime?.let { TurnRuntimeKey(it.agentId, it.conversationId) },
        boundRunIdOrNull(), external?.toolCallId, frame.requestId, delta?.subagentId,
        finished?.stopReason ?: stopReasonOrNull(), eventSeqOrNull(),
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
    var quietFrame: AppServerReceivedFrame? = null
    val timers = mutableMapOf<Timer, Job>()
    val policy = TurnMachine.Policy(lease.key, quietMs = terminalSettleQuietMs, idleMs = turnIdleTimeoutMs)
    var state = TurnMachine.State()
    val budget = FrameProjectionErrorBudget()
    queue.send(Delivery(Event.Start(token, generation, policy, nowMs())))
    val reader = launch(start = CoroutineStart.UNDISPATCHED) {
        frames.collect { queue.send(Delivery(Event.Frame(token, it.facts(generation), nowMs()), it)) }
        queue.send(Delivery(Event.StreamClosed(token)))
    }
    try {
        ready.complete(Unit)
        while (state.outcome == null) {
            val delivery = queue.receive()
            val step = TurnMachine.reduce(state, delivery.event)
            state = step.state
            for (effect in step.effects) when (effect) {
                is Effect.StartTimer -> {
                    timers.remove(effect.kind)?.cancel()
                    if (effect.kind == Timer.Quiet) quietFrame = delivery.wire
                    timers[effect.kind] = launch {
                        delay((effect.at - nowMs()).coerceAtLeast(0))
                        queue.send(Delivery(Event.TimerFired(token, effect.kind, maxOf(effect.at, nowMs()))))
                    }
                }
                is Effect.CancelTimer -> timers.remove(effect.kind)?.cancel()
                is Effect.Emit -> project(run, checkNotNull(delivery.wire ?: quietFrame), budget)
                is Effect.RunExternalTool -> {
                    val wire = checkNotNull(delivery.wire)
                    if (claimInboundControlDelivery(wire.frame, token, generation)) answerExternalToolCallIfPresent(wire, lease, this)
                }
                is Effect.Skip -> Telemetry.event("TurnShell", "skip", "reason" attr effect.reason)
                is Effect.RecordTerminal -> engineTerminal(effect, lease)
                is Effect.SettleTool -> settleDanglingToolCalls(run.command, setOf(effect.id), mutableSetOf(), run.emit, effect.reason)
                Effect.StopCollection -> reader.cancel()
                Effect.ClearApprovals -> approvals.clearKey(lease.key)
                Effect.Acquire, Effect.Busy, Effect.Release, Effect.SettleAbort,
                is Effect.SubmitInput, is Effect.SendAbort, is Effect.AnswerApproval -> Unit
            }
            delivery.wire?.let { withContext(NonCancellable) { terminalAcks.acknowledge(it) } }
        }
        checkNotNull(state.outcome)
    } finally {
        reader.cancel()
        timers.values.forEach { it.cancel() }
        queue.cancel()
        approvals.clearKey(lease.key)
        inboundSource.unsubscribe(subscription)
    }
}

private fun AppServerTurnEngine.engineTerminal(effect: Effect.RecordTerminal, lease: LeaseRef) {
    val status = RuntimeRunStatus.entries.firstOrNull { it.name == effect.status } ?: RuntimeRunStatus.Completed
    noteOwnerTerminal(OwnerTerminalNote(status, source = effect.source), lease)
}

private suspend fun AppServerTurnEngine.project(run: TurnRun, wire: AppServerReceivedFrame, budget: FrameProjectionErrorBudget) {
    val drafts = try {
        mapper.map(run.command, wire).also { budget.recordSuccess() }
    } catch (error: Exception) {
        if (error is kotlinx.coroutines.CancellationException || budget.recordFailure() > FrameProjectionErrorBudget.MAX_CONSECUTIVE) throw error
        return
    }
    relayListeners.value[run.lease.token]?.observeMappedTerminal(wire.frame, drafts)
    drafts.forEach { draft ->
        draft.runId?.let { run.lease.slot.runIdGate.promote(it.value, run.lease.token) }
        (draft.payload as? RuntimeEventPayload.ApprovalRequested)?.request?.let { request ->
            approvals.park(run.lease.key, request)
            approvals.record(run.lease.key, ApprovalRegistry.Gate(request.callId.value, request.approvalId.value))
        }
        run.emit(draft)
    }
}
