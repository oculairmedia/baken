package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.effect.Received

import ca.oculair.baken.data.turn.effect.TurnScope
import ca.oculair.baken.data.turn.TurnMachine
import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.turn.TurnMachine.Event
import ca.oculair.baken.data.turn.effect.Kind
import ca.oculair.baken.data.turn.effect.Timer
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
import kotlinx.coroutines.job
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Delivery(val event: Event, val wire: AppServerReceivedFrame? = null)

private fun AppServerReceivedFrame.facts(generation: Long): Received {
    val delta = frame as? AppServerInboundFrame.StreamDelta
    val finished = frame as? AppServerInboundFrame.TurnFinished
    val external = frame as? AppServerInboundFrame.ExternalToolCallRequest
    val kind = when {
        external != null -> Kind.ExternalTool
        else -> Kind.Delta
    }
    return Received(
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
    coroutineContext.job.invokeOnCompletion { error ->
        if (error != null) ready.completeExceptionally(error) else ready.complete(Unit)
    }
    val lease = run.lease
    val token = lease.token
    if (lease.current == null) return@coroutineScope TurnOutcome.StreamEnded
    lease.slot.beginLease(token, lease.queuedInput.clientMessageId)
    val (subscription, frames) = inboundSource.subscribe(scope)
    val queue = Channel<Delivery>(Channel.BUFFERED)
    val completion = TurnCompletion(token, lease.slot) { queue.trySend(Delivery(Event.StreamClosed(token))) }
    val processor = newTurnDraftProcessor(TurnDraftWiring(scope, run.command, lease, completion), run.emit, this)
    val modeReading = relayModes?.run {
        learnFor(run.command, scope, { learn(scope, client, requestIdFactory) }, processor::releaseApprovals)
    }
    val context = TurnFrameContext(scope, run.command, lease, processor, this, run.emit, completion)
    val policy = TurnMachine.Policy(
        TurnScope(lease.key.agentId, lease.key.conversationId), quietMs = terminalSettleQuietMs, idleMs = turnIdleTimeoutMs,
    )
    val slot = lease.slot
    val budget = FrameProjectionErrorBudget()
    queue.send(Delivery(Event.Collect(token, policy, nowMs())))
    val reader = launch(start = CoroutineStart.UNDISPATCHED) {
        SessionLossCutOff(processor, run.command, lease, inboundSource.sessionLink).endOnDetach(frames).collect {
            queue.send(Delivery(Event.Frame(token, it.facts(slot.state.generation), nowMs()), it))
        }
        queue.send(Delivery(Event.StreamClosed(token)))
    }
    val loop = FrameLoop(context, queue, this, run, reader, budget)
    try {
        ready.complete(Unit)
        drain(loop)
        reader.cancel()
        reader.join()
        val outcome = completion.outcome ?: checkNotNull(slot.state.outcome)
        outcome.danglingReason()?.let { reason ->
            settleDanglingToolCalls(run.command, processor, run.emit, reason)
        }
        outcome
    } finally {
        reader.cancel()
        loop.timers.values.forEach { it.cancel() }
        modeReading?.cancel()
        processor.terminalSettleJob?.cancel()
        queue.cancel()
        approvals.clearKey(lease.key)
        inboundSource.unsubscribe(subscription)
    }
}

private class FrameLoop(
    val context: TurnFrameContext,
    val queue: Channel<Delivery>,
    val scope: CoroutineScope,
    val run: TurnRun,
    val reader: Job,
    val budget: FrameProjectionErrorBudget,
) {
    val timers = mutableMapOf<Timer, Job>()
    val lease get() = run.lease

    fun schedule(effect: Effect.StartTimer, clock: () -> Long, cause: Event) {
        timers.remove(effect.kind)?.cancel()
        timers[effect.kind] = scope.launch {
            val fired = (cause as? Event.TimerFired)?.now ?: 0L
            delay((effect.at - maxOf(clock(), fired)).coerceAtLeast(0))
            queue.send(Delivery(Event.TimerFired(lease.token, effect.kind, maxOf(effect.at, clock()))))
        }
    }
}

private fun AppServerTurnEngine.withFacts(delivery: Delivery, lease: LeaseRef): Event = when (val event = delivery.event) {
    is Event.Frame -> event.copy(
        liveGeneration = connectionGenerationProvider(),
        cachedReply = (delivery.wire?.frame as? AppServerInboundFrame.ControlRequest)?.let(approvalSender::cachedDecisionFor) != null,
    )
    is Event.TimerFired -> event.copy(
        approvals = approvals.hasOutstanding(lease.key),
        queued = lease.queuedInput.isQueued,
        generationLost = isConnectionGenerationSuperseded(lease),
    )
    else -> event
}

private suspend fun AppServerTurnEngine.drain(loop: FrameLoop) {
    val slot = loop.lease.slot
    while (slot.state.outcome == null) {
        val delivery = loop.queue.receive()
        val step = slot.apply(withFacts(delivery, loop.lease))
        step.effects.forEach { perform(loop, delivery, it) }
        delivery.wire?.let { withContext(NonCancellable) { terminalAcks.acknowledge(it) } }
    }
}

private suspend fun AppServerTurnEngine.perform(loop: FrameLoop, delivery: Delivery, effect: Effect) {
    val lease = loop.lease
    when (effect) {
        is Effect.StartTimer -> loop.schedule(effect, nowMs, delivery.event)
        is Effect.CancelTimer -> loop.timers.remove(effect.kind)?.cancel()
        is Effect.Emit -> project(loop, checkNotNull(delivery.wire), effect.frame.generation)
        is Effect.RunExternalTool -> dispatchExternal(loop, checkNotNull(delivery.wire))
        is Effect.Skip -> {
            if (effect.reason == "scope") completeScopeRejectedTurn(checkNotNull(delivery.wire), loop.context)
            Telemetry.event("TurnShell", "skip", "reason" attr effect.reason)
        }
        is Effect.RecordTerminal -> engineTerminal(effect, lease)
        is Effect.SettleTool -> publishSettlements(loop.run.command, setOf(effect.id), loop.run.emit, effect.reason)
        Effect.StopCollection -> loop.reader.cancel()
        Effect.ClearApprovals -> approvals.clearKey(lease.key)
        Effect.Superseded -> completeAbruptTurn(loop.context, AbruptTurnEnding.GenerationSuperseded)
        Effect.Retired, Effect.Acquire, Effect.Busy, Effect.Release, Effect.SettleAbort,
        is Effect.SubmitInput, is Effect.SendAbort, is Effect.AnswerApproval -> Unit
    }
}

private suspend fun AppServerTurnEngine.dispatchExternal(loop: FrameLoop, wire: AppServerReceivedFrame) {
    val lease = loop.lease
    if (!claimInboundControlDelivery(wire.frame, lease.token, lease.slot.state.generation)) return
    answerExternalToolCallIfPresent(wire, lease, toolHost ?: loop.scope)
    project(loop, wire, lease.slot.state.generation)
}

private fun AppServerTurnEngine.engineTerminal(effect: Effect.RecordTerminal, lease: LeaseRef) {
    val status = RuntimeRunStatus.entries.firstOrNull { it.name == effect.status } ?: RuntimeRunStatus.Completed
    noteOwnerTerminal(OwnerTerminalNote(status, source = effect.source), lease)
}

private suspend fun AppServerTurnEngine.project(loop: FrameLoop, wire: AppServerReceivedFrame, generation: Long) {
    val context = loop.context
    val run = loop.run
    val budget = loop.budget
    val scope = context.runtimeScope
    if (!acceptsProjection(context, wire, generation)) return
    reportMode(wire, scope)
    val ownership = run.lease.slot.bindRun(wire, run.lease.token)
    if (!observeOwned(wire, ownership)) return
    val removal = observeQueueProgress(wire, run.lease, ownership) {
        run.emit(run.command.startedDraft(dequeued = true))
    }
    if (context.held(wire, ownership)) return
    val boundary = boundaryFor(wire, context)
    if (boundary != null) {
        val slot = run.lease.slot
        val processor = context.draftProcessor
        val drafts = mapFrame(run, wire, budget) ?: return
        relayListeners.value[run.lease.token]?.observeMappedTerminal(wire.frame, drafts)
        slot.runIdGate.promoteAtBoundary(boundary, drafts, run.lease.token)
        boundary.withLoopIdleTerminal(drafts, run.command, run.lease.current?.runId).forEach { draft ->
            processor.process(draft, wire.eventSeqOrNull(), boundary.isAuthoritative)
        }
        if (removal.cancelsLeaseOnceProjected(true)) completeAbruptTurn(context, AbruptTurnEnding.QueuedInputCancelled)
    }
}

private fun AppServerTurnEngine.boundaryFor(wire: AppServerReceivedFrame, context: TurnFrameContext) =
    context.lease.slot.boundaryGate.decideOrDrop(
        TurnBoundaryInput(wire, context.lease.current?.runId, approvals.hasOutstanding(context.lease.key)), context.runtimeScope,
    )


private suspend fun AppServerTurnEngine.acceptsProjection(
    context: TurnFrameContext, wire: AppServerReceivedFrame, generation: Long,
): Boolean {
    val scope = context.runtimeScope
    if (!context.accepts(wire)) return false
    if (approvalSender.reanswerCachedReplay(wire.frame, scope, context.externalToolDispatchScope)) return false
    if (wire.frame is AppServerInboundFrame.ControlRequest &&
        !claimInboundControlDelivery(wire.frame, context.lease.token, generation)
    ) return false
    return true
}

private fun AppServerTurnEngine.mapFrame(run: TurnRun, wire: AppServerReceivedFrame, budget: FrameProjectionErrorBudget) =
    runCatching { mapper.map(run.command, wire) }.onSuccess { budget.recordSuccess() }.getOrElse { error ->
        if (error is kotlinx.coroutines.CancellationException) throw error
        if (budget.recordFailure() > FrameProjectionErrorBudget.MAX_CONSECUTIVE) throw error
        null
    }

private fun AppServerTurnEngine.reportMode(wire: AppServerReceivedFrame, scope: AppServerRuntimeScope) {
    val status = wire.frame as? AppServerInboundFrame.UpdateDeviceStatus ?: return
    status.snapshot?.currentPermissionMode?.let { onPermissionModeInForce(scope, it) }
}

private fun TurnFrameContext.held(wire: AppServerReceivedFrame, ownership: RunOwnership): Boolean {
    if (queuedFrames.skip(wire, lease.current?.runId, ownership)) return true
    return ownership != RunOwnership.Own && lease.holdsWhileQueued(wire)
}

private fun TurnFrameContext.accepts(wire: AppServerReceivedFrame): Boolean {
    if (completion.isSettled || !lease.slot.runIdGate.accepts(wire, lease.token)) return false
    val delta = (wire.frame as? AppServerInboundFrame.StreamDelta)?.delta as? JsonObject ?: return true
    return admitsParentStreamDelta(delta, runtimeScope)
}

private fun AppServerTurnEngine.observeOwned(wire: AppServerReceivedFrame, ownership: RunOwnership): Boolean {
    if (ownership == RunOwnership.Foreign) return false
    queueHygiene.observeTurnFrame(wire.frame)
    return true
}
