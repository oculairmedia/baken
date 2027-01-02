package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase
import ca.oculair.baken.data.turn.TurnReleaseReason

import ca.oculair.baken.data.model.IdFormats
import ca.oculair.baken.data.runtime.delivery.DELIVERY_GATE_CLOSED_REASON
import ca.oculair.baken.data.runtime.delivery.INPUT_DELIVERY_GATE_MS
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.delivery.InputPlacementRefusal
import ca.oculair.baken.data.runtime.delivery.PlacementRetryDenied
import ca.oculair.baken.data.runtime.delivery.PlacementRetryGuard
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.transport.appserver.AppServerApprovalResponseDecision
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerInfoData
import ca.oculair.baken.data.transport.appserver.AppServerInputMessage
import ca.oculair.baken.data.transport.appserver.AppServerInputPayload
import ca.oculair.baken.data.transport.appserver.AppServerProtocol
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import ca.oculair.baken.data.transport.appserver.AppServerRequestFailedException
import ca.oculair.baken.data.transport.appserver.AppServerRequestTimeoutException
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.runtime.ConversationId
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import ca.oculair.baken.runtime.RuntimeEventSource
import ca.oculair.baken.runtime.RuntimeRunStatus
import ca.oculair.baken.runtime.ToolApprovalDecisionValue
import ca.oculair.baken.runtime.ToolPolicy
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.milliseconds

/**
 * The lease's release reason when this input failure ends the turn: a send that threw and an unconfirmed delivery
 * have their own, every other refusal is a rejected input.
 */
internal val InputAcceptance.Failure.releaseReason: String
    get() = when (this) {
        is InputAcceptance.SendFailed -> TurnReleaseReason.INPUT_SEND_FAILED
        InputAcceptance.Unconfirmed -> TurnReleaseReason.INPUT_UNCONFIRMED
        is InputAcceptance.Rejected,
        is InputAcceptance.HeldElsewhere,
        is InputAcceptance.ConnectionLost,
        is InputAcceptance.NotEnqueued,
        -> TurnReleaseReason.INPUT_REJECTED
    }

internal const val INPUT_REJECTED_FALLBACK_ERROR = "Input was rejected by the App Server"
internal const val INPUT_QUEUED_REASON = "Queued behind an active turn or pending approval"
internal const val INPUT_DEQUEUED_REASON = "Queued input started"
internal const val QUEUED_INPUT_CANCELLED_REASON = "Queued input was cancelled by the App Server"

/**
 * Sends [command] with [requestId] and waits for its `input_accepted`.
 *
 * Falls back to fire-and-forget [AppServerClient.input] of the ORIGINAL command
 * (no `request_id`) when the client does not support acknowledgement, so clients
 * and fakes that only implement `input` keep their exact wire shape.
 *
 * [deliveryGateMs], when set, bounds the wait for the ack below the request timeout; a closed
 * gate is [InputAcceptance.Unacknowledged] with [DELIVERY_GATE_CLOSED_REASON], which the caller
 * decides about (see [TurnInputSender]).
 */
internal suspend fun AppServerClient.sendInputAwaitingAcceptance(
    command: AppServerCommand.Input,
    requestId: String,
    deliveryGateMs: Long? = null,
    placementRetry: Boolean = false,
): InputAcceptance = try {
    val ack = awaitAckWithin(command.copy(requestId = requestId), deliveryGateMs)
    when {
        ack == null -> InputAcceptance.Unacknowledged(DELIVERY_GATE_CLOSED_REASON)
        command.payload !is AppServerInputPayload.CreateMessage -> ack.toInputAcceptance()
        ack.requestId == requestId && ack.runtime == command.runtime -> {
            if (ack.accepted && Telemetry.isTimelineOpenTraceEnabled()) {
                Telemetry.measure("InteractiveSend", "acknowledged") {}
            }
            ack.toInputAcceptance(ack.placementRefusal)
        }
        placementRetry -> InputAcceptance.Unconfirmed
        else -> ack.toInputAcceptance()
    }
} catch (unsupported: UnsupportedOperationException) {
    // A retry has already used its one send attempt. Never fall back to a third, unacknowledged write.
    if (placementRetry) {
        InputAcceptance.Unconfirmed
    } else {
        input(command)
        InputAcceptance.Unacknowledged("unsupported")
    }
} catch (timeout: AppServerRequestTimeoutException) {
    // The send already happened; only the ack is missing (e.g. a pre-0.32
    // server that ignores request_id). Do not fail a turn that may be running.
    InputAcceptance.Unacknowledged("ack_timeout")
} catch (failed: AppServerRequestFailedException) {
    InputAcceptance.ConnectionLost(
        failed.cause?.message ?: failed.message ?: "App Server connection lost",
    )
}

/** The ack for [command], or null when [gateMs] elapsed first. Without a gate it never returns null. */
private suspend fun AppServerClient.awaitAckWithin(
    command: AppServerCommand.Input,
    gateMs: Long?,
): AppServerInboundFrame.InputAccepted? {
    if (gateMs == null) return inputAwaitingAcceptance(command)
    return withTimeoutOrNull(gateMs.milliseconds) { inputAwaitingAcceptance(command) }
}

internal fun AppServerInboundFrame.InputAccepted.toInputAcceptance(
    placement: InputPlacementRefusal? = null,
): InputAcceptance = when {
    !accepted -> refusal(error?.takeIf { it.isNotBlank() } ?: INPUT_REJECTED_FALLBACK_ERROR, placement)
    queued -> InputAcceptance.Queued
    // "started", or an absent/unknown disposition on an accepted input: treat as
    // running so the watchdog keeps guarding it.
    else -> InputAcceptance.Started
}

/** A refusal that names a stable holder on another core is typed; every other one stays a plain rejection. */
private fun refusal(error: String, placement: InputPlacementRefusal?): InputAcceptance.Failure {
    val holder = placement?.heldBy ?: return InputAcceptance.Rejected(error, placement)
    return InputAcceptance.HeldElsewhere(error, holder, placement)
}

/**
 * Records `input.accepted` / `input.rejected` / `input.unacknowledged` telemetry and
 * returns the failure when the input will never run, else null.
 */
internal fun InputAcceptance.recordAndFailure(conversationId: ConversationId): InputAcceptance.Failure? = when (this) {
    InputAcceptance.Started -> recordAccepted(conversationId, "started")
    InputAcceptance.Queued -> recordAccepted(conversationId, "queued")
    is InputAcceptance.Failure -> recordRejected(conversationId, this)
    is InputAcceptance.Unacknowledged -> {
        Telemetry.event(
            TELEMETRY_TAG, "input.unacknowledged",
            "conversationId" attr conversationId.value,
            "reason" attr reason,
        )
        null
    }
}

private fun recordAccepted(conversationId: ConversationId, disposition: String): InputAcceptance.Failure? {
    Telemetry.event(
        TELEMETRY_TAG, "input.accepted",
        "conversationId" attr conversationId.value,
        "disposition" attr disposition,
    )
    return null
}

private fun recordRejected(
    conversationId: ConversationId,
    failure: InputAcceptance.Failure,
): InputAcceptance.Failure {
    Telemetry.event(
        TELEMETRY_TAG, "input.rejected",
        "conversationId" attr conversationId.value,
        "error" attr failure.failureReason,
        "kind" attr failure.kind,
        level = Telemetry.Level.WARN,
    )
    return failure
}

private const val TELEMETRY_TAG = "AppServerTurnEngine"

private fun TurnCommand.lifecycleDraft(
    status: RuntimeRunStatus,
    reason: String? = null,
    runId: RunId? = null,
): RuntimeEventDraft =
    RuntimeEventDraft(
        backendId = backendId,
        runtimeId = runtimeId,
        agentId = agentId,
        conversationId = conversationId,
        runId = runId,
        source = RuntimeEventSource.LocalRuntime,
        payload = RuntimeEventPayload.RunLifecycleChanged(status, reason = reason),
    )

/** The visible "queued" lifecycle: Running with a reason, which every chat surface already renders. */
internal fun TurnCommand.queuedInputDraft(): RuntimeEventDraft =
    lifecycleDraft(RuntimeRunStatus.Running, reason = INPUT_QUEUED_REASON)

/** Upstream `QueueRemovalTransition.disposition`. */
internal enum class QueueRemovalDisposition {
    /** Taken off the queue to START a turn. */
    Dequeued,

    /** Dropped without running (abort pause purge, WS failover cleanup, remove_queue_item). */
    Cancelled,
}

/**
 * Per-turn view of whether THIS lease's input is waiting in
 * the server queue.
 *
 * While queued the idle watchdog is paused — silence is expected until the turn
 * ahead finishes. The pause lifts on the only evidence that names THIS input: an
 * `update_queue` removal with disposition `dequeued` for [clientMessageId]. A
 * `stream_delta` is not evidence; it may belong to the turn ahead (see
 * [QueuedLeaseFrameGate]). A `cancelled` removal means the input will never run,
 * and the engine settles the lease Cancelled.
 *
 * The dequeue can race ahead of the ack (the collector processes frames while the
 * send coroutine is still resuming from `input_accepted`), so [markQueued] is a
 * no-op once the input is known to have started.
 */
internal class QueuedInputTracker(val clientMessageId: String?) {
    private val state = atomic(PENDING)

    /**  ( second race): released once `input_accepted` is resolved. */
    val acknowledgement = InputAcknowledgementLatch()

    val isQueued: Boolean get() = state.value == QUEUED

    /** A dequeue or a terminal that already passed the acknowledgement gate rules out another send. */
    val awaitingAcceptance: Boolean get() = state.value == PENDING && !acknowledgement.isOpen

    fun isWatchdogPaused(isConnectionSuperseded: Boolean): Boolean =
        isQueued && !isConnectionSuperseded

    /** Returns true when the lease actually entered the queued state. */
    fun markQueued(): Boolean = state.compareAndSet(PENDING, QUEUED)

    /** Returns true when this call ended a queued wait. */
    fun markStarted(): Boolean {
        while (true) {
            val current = state.value
            if (current == STARTED) return false
            if (state.compareAndSet(current, STARTED)) return current == QUEUED
        }
    }

    /** The removal transition for [clientMessageId] in [frame], if any. */
    fun removalIn(frame: AppServerInboundFrame.UpdateQueue): QueueRemovalDisposition? {
        val id = clientMessageId ?: return null
        val transition = frame.removed.lastOrNull { it.clientMessageId == id } ?: return null
        return when (transition.disposition) {
            "dequeued" -> QueueRemovalDisposition.Dequeued
            "cancelled" -> QueueRemovalDisposition.Cancelled
            else -> null
        }
    }

    private companion object {
        const val PENDING = 0
        const val QUEUED = 1
        const val STARTED = 2
    }
}

internal fun TurnCommand.startedDraft(dequeued: Boolean = false): RuntimeEventDraft =
    lifecycleDraft(RuntimeRunStatus.Started, reason = INPUT_DEQUEUED_REASON.takeIf { dequeued })

internal fun TurnCommand.completedDraft(runId: RunId?): RuntimeEventDraft =
    lifecycleDraft(RuntimeRunStatus.Completed, runId = runId)

internal fun TurnCommand.failedDraft(reason: String): RuntimeEventDraft =
    lifecycleDraft(RuntimeRunStatus.Failed, reason = reason)

internal fun TurnCommand.cancelledDraft(reason: String): RuntimeEventDraft =
    lifecycleDraft(RuntimeRunStatus.Cancelled, reason = reason)

internal suspend fun enterQueued(
    command: TurnCommand,
    lease: LeaseRef,
    emit: suspend (RuntimeEventDraft) -> Unit,
) {
    if (!lease.queuedInput.markQueued()) return
    lease.slot.updateLease { cur ->
        if (cur?.token == lease.token && cur.phase == TurnLeasePhase.Streaming) {
            cur.copy(phase = TurnLeasePhase.Queued)
        } else {
            cur
        }
    }
    Telemetry.event(
        "AppServerTurnEngine", "turn.queued",
        "key" attr lease.key.toString(),
        "leaseToken" attr lease.token,
        "clientMessageId" attr (lease.queuedInput.clientMessageId ?: "<none>"),
    )
    emit(command.queuedInputDraft())
}

internal fun leaveQueued(lease: LeaseRef, source: String) {
    var left = false
    lease.slot.updateLease { cur ->
        if (cur?.token == lease.token && cur.phase == TurnLeasePhase.Queued) {
            left = true
            // Every run-bearing frame was skipped while queued, so a run id promoted
            // here came from the turn ahead (frames that raced the queued ack).
            cur.copy(phase = TurnLeasePhase.Streaming, runId = null)
        } else {
            cur
        }
    }
    if (left) lease.slot.updateOwner { owner -> owner?.copy(runId = null) }
    recordDequeued(lease, source)
}

internal fun recordDequeued(lease: LeaseRef, source: String) {
    Telemetry.event(
        "AppServerTurnEngine", "turn.dequeued",
        "key" attr lease.key.toString(),
        "leaseToken" attr lease.token,
        "source" attr source,
    )
}

/**
 * While this lease's input is queued, frames on the scope belong to the turn
 * ahead; only `update_queue` concerns it.
 */
internal fun LeaseRef.holdsWhileQueued(received: AppServerReceivedFrame): Boolean =
    queuedInput.isQueued && received.frame !is AppServerInboundFrame.UpdateQueue

/** The server dropped this lease's queued input and its `update_queue` frame already reached viewers. */
internal fun QueueRemovalDisposition?.cancelsLeaseOnceProjected(projected: Boolean): Boolean =
    projected && this == QueueRemovalDisposition.Cancelled

/**
 * Tracks a queued input through `update_queue`. Returns the
 * removal disposition for this lease's input when [received] carries one.
 *
 * Only the `dequeued` removal of THIS input's client message id ends the queued
 * wait. A `stream_delta` is not start evidence: while this input is pending or
 * queued it may belong to the turn ahead. Servers that
 * answer `queued` (0.32+) also send `update_queue.removed`.
 *
 *  ( race 2): a terminal that beats this input's ack first waits for it.
 */
internal suspend fun observeQueueProgress(
    received: AppServerReceivedFrame,
    lease: LeaseRef,
    ownership: RunOwnership,
    onDequeued: suspend () -> Unit,
): QueueRemovalDisposition? {
    lease.queuedInput.acknowledgement.awaitBefore(received, ownership)
    val removal = (received.frame as? AppServerInboundFrame.UpdateQueue)?.let(lease.queuedInput::removalIn)
    if (removal == QueueRemovalDisposition.Dequeued) {
        // A dequeue can beat the queued acknowledgement, in which case there is no queued phase to leave.
        val wasQueued = lease.queuedInput.markStarted()
        if (wasQueued) leaveQueued(lease, "update_queue")
        lease.slot.runBinding.noteInputStarted(lease.token)
        if (wasQueued) onDequeued()
    }
    return removal
}

internal class TurnInputSender(
    private val client: AppServerClient,
    private val requestIdFactory: () -> String,
    private val approvalSender: ApprovalResponseSender,
    private val connectionGeneration: () -> Long,
    private val externalToolRegistry: ExternalToolRegistry? = null,
    /** Records a user input before it is sent, so its queue item is recognised. */
    private val noteSentInput: (TurnRuntimeKey, String?, TurnCommand) -> Unit = { _, _, _ -> },
    /** The 0.34 delivery fields and the re-send of an input a dropped link lost. */
    private val durable: DurableInputSending = DurableInputSending(),
    /** How long a user message waits for `input_accepted` before its delivery is unconfirmed. */
    private val deliveryGateMs: Long = INPUT_DELIVERY_GATE_MS,
) {
    /**
     * Sends [command]'s input. the lease's acknowledgement latch opens only
     * once this returns (after [enterQueued]), so a terminal the collector held for the ack sees the
     * Queued state and is recognised as the turn ahead's.
     */
    suspend fun sendInput(
        command: TurnCommand,
        scope: AppServerRuntimeScope,
        lease: LeaseRef,
        emit: suspend (RuntimeEventDraft) -> Unit,
    ): InputAcceptance.Failure? = try {
        sendAndAwaitAcceptance(command, scope, lease, emit)
    } finally {
        lease.queuedInput.acknowledgement.release()
    }

    private suspend fun sendAndAwaitAcceptance(
        command: TurnCommand,
        scope: AppServerRuntimeScope,
        lease: LeaseRef,
        emit: suspend (RuntimeEventDraft) -> Unit,
    ): InputAcceptance.Failure? {
        val input = command.toInputCommand(scope, externalToolRegistry)
        // letta-mobile-qygvv.5: approval responses await input_accepted too; a
        // rejected decision fails the turn instead of parking it.
        input.approvalResponseOrNull()?.let { approval ->
            val failure = approvalSender.sendAsTurnInput(scope, approval)
            reportInputAcknowledgement(failure?.toAcknowledgement() ?: TurnInputAcknowledgement.Started)
            return failure
        }
        if (command.input !is TurnInput.UserMessage) {
            client.input(input)
            reportInputAcknowledgement(TurnInputAcknowledgement.Started)
            return null
        }
        noteSentInput(lease.key, lease.queuedInput.clientMessageId, command)
        // The lease can survive a redial while the ack is pending. Only the sending host's handshake applies.
        val serverAtSend = client.serverInfo.value
        val fields = durable.delivery.fieldsFor(serverAtSend, command)
        val result = sendResumably(input.withDurableFields(fields), fields, lease)
        val acceptance = confirmedOrUnconfirmed(result, lease, serverAtSend)
        val failure = acceptance.recordAndFailure(command.conversationId)
        if (acceptance == InputAcceptance.Started) lease.slot.runBinding.noteInputStarted(lease.token)
        // letta-mobile-qygvv.12: before the queued draft, so a relaying node acks before it forwards.
        reportInputAcknowledgement(acceptance.toAcknowledgement())
        if (acceptance == InputAcceptance.Queued) enterQueued(command, lease, emit)
        return failure?.asUserMessageFailure()
    }

    /**
     * A closed delivery gate becomes [InputAcceptance.Unconfirmed] only when the host acknowledges
     * every input and this lease has seen no run of its own. An older host, or a turn that is
     * visibly running, keeps the pre-gate behaviour: the idle watchdog stays the backstop.
     */
    private fun confirmedOrUnconfirmed(
        acceptance: InputAcceptance,
        lease: LeaseRef,
        serverAtSend: AppServerInfoData?,
    ): InputAcceptance {
        val gateClosed = acceptance == InputAcceptance.Unacknowledged(DELIVERY_GATE_CLOSED_REASON)
        if (!gateClosed || lease.current?.runId != null) return acceptance
        if (!LettaCodeDeliveryGates.acknowledgesInputs(serverAtSend)) return acceptance
        return InputAcceptance.Unconfirmed
    }

    /** A user message the host refused reads as "failed to enqueue" (see [InputAcceptance.NotEnqueued]). */
    private fun InputAcceptance.Failure.asUserMessageFailure(): InputAcceptance.Failure =
        (this as? InputAcceptance.Rejected)?.let { InputAcceptance.NotEnqueued(it.error) } ?: this

    /**
     * Retry only a prompt the host explicitly declined before admission. A holder in a placement record is
     * a core key, so the retry can only use the authenticated client that refused this exact input.
     */
    private suspend fun LeaseRef.retryPlacement(
        input: AppServerCommand.Input,
        originalRequest: String,
        first: InputAcceptance.Rejected,
        stillPending: () -> Boolean,
    ): InputAcceptance {
        val next = awaitPlacementRetryId(first, originalRequest, stillPending) ?: return first
        if (!stillPending()) return first
        val retry = try {
            withContext(PlacementRetryGuard(slot.retryEnqueue, stillPending)) {
                client.sendInputAwaitingAcceptance(input, next, deliveryGateMs, placementRetry = true)
            }
        } catch (_: PlacementRetryDenied) {
            first
        }
        // This host already acknowledged the original request, even if it advertised no version.
        return if (retry is InputAcceptance.Unacknowledged && stillPending()) InputAcceptance.Unconfirmed else retry
    }

    private suspend fun LeaseRef.awaitPlacementRetryId(
        refusal: InputAcceptance.Rejected,
        originalRequest: String,
        stillPending: () -> Boolean,
    ): String? {
        val wait = refusal.placement?.retryAfterMs ?: return null
        if (currentCoroutineContext()[TurnInputAcknowledgementListener]?.relaysInput == true) return null
        if (!stillPending()) return null
        queuedInput.acknowledgement.deferPlacement(wait)
        currentCoroutineContext().ensureActive()
        return requestIdFactory().takeUnless { it.isBlank() || it == originalRequest }
    }

    /**
     * When the link drops before `input_accepted` and the host keeps input
     * identities ([DurableInputFields.isResumable]), the SAME input (same `client_message_id`) is
     * sent once more on the restored session. The host answers a duplicate with the first copy's
     * disposition instead of running it twice, so the turn resumes instead of failing.
     */
    private suspend fun sendResumably(
        input: AppServerCommand.Input,
        fields: DurableInputFields,
        lease: LeaseRef,
    ): InputAcceptance {
        val epoch = durable.resumption.epoch()
        val generation = connectionGeneration()
        val request = requestIdFactory()
        val first = client.sendInputAwaitingAcceptance(input, request, deliveryGateMs)
        if (first is InputAcceptance.Rejected) {
            return lease.retryPlacement(input, request, first) {
                connectionGeneration() == generation && durable.resumption.stillLinked(epoch) &&
                    lease.canRetryPlacement(input, generation)
            }
        }
        if (first !is InputAcceptance.ConnectionLost || !fields.isResumable) return first
        if (!durable.resumption.awaitRestoredAfter(epoch)) return first
        Telemetry.event(
            TELEMETRY_TAG, "input.resent",
            "key" attr lease.key.toString(),
            "clientMessageId" attr (lease.queuedInput.clientMessageId ?: "<none>"),
        )
        return client.sendInputAwaitingAcceptance(input, requestIdFactory(), deliveryGateMs)
    }
}

/** Bind a delayed send to the original prompt, lease token, runtime and connection. */
private fun LeaseRef.canRetryPlacement(input: AppServerCommand.Input, generation: Long): Boolean {
    val held = current ?: return false
    if (!matchesPlacementPrompt(held, input, generation)) return false
    if (!queuedInput.awaitingAcceptance || !held.awaitingFirstRun()) return false
    // An unanswered abort leaves the phase alone, but nothing may be sent while it is pending.
    return held.isLiveSender() && slot.boundaryGate.phase == BoundaryPhase.AwaitingEvidence && !slot.boundaryGate.isAbortRequested()
}

private fun LeaseRef.matchesPlacementPrompt(held: TurnLease, input: AppServerCommand.Input, generation: Long): Boolean {
    val id = queuedInput.clientMessageId?.takeIf(String::isNotBlank) ?: return false
    val payload = input.payload as? AppServerInputPayload.CreateMessage ?: return false
    if (!held.matchesPlacementScope(input.runtime) || slot.runtimeScope != input.runtime) return false
    return payload.messages.singleOrNull()?.clientMessageId == id && held.connectionGeneration == generation
}

private fun TurnLease.matchesPlacementScope(scope: AppServerRuntimeScope): Boolean {
    if (agentId != scope.agentId || conversationId != scope.conversationId) return false
    return conversationId != IdFormats.DEFAULT_CONVERSATION_ID
}

private fun TurnLease.awaitingFirstRun(): Boolean = runId == null && lastTerminal == null

private fun TurnLease.isLiveSender(): Boolean {
    if (phase != TurnLeasePhase.Streaming || ownerJob?.isActive != true) return false
    return releaseReason == null
}

internal fun TurnCommand.toInputCommand(
    scope: AppServerRuntimeScope,
    externalToolRegistry: ExternalToolRegistry?,
): AppServerCommand.Input =
    when (val turnInput = input) {
        is TurnInput.UserMessage -> AppServerCommand.Input(
            runtime = scope,
            payload = AppServerInputPayload.CreateMessage(
                messages = listOf(
                    AppServerInputMessage(
                        role = "user",
                        content = turnInput.contentPartsJson
                            ?.let { AppServerProtocol.json.parseToJsonElement(it) }
                            ?: JsonPrimitive(turnInput.text),
                        clientMessageId = turnInput.localMessageId,
                    ),
                ),
                clientToolAllowlist = toolPolicy.toWireAllowlist(externalToolRegistry),
            ),
        )
        is TurnInput.ToolApprovalResponse -> AppServerCommand.Input(
            runtime = scope,
            payload = AppServerInputPayload.ApprovalResponse(
                requestId = turnInput.decision.approvalId.value,
                decision = when (turnInput.decision.decision) {
                    ToolApprovalDecisionValue.Approved -> {
                        AppServerApprovalResponseDecision.Allow(
                            message = turnInput.decision.response,
                        )
                    }
                    ToolApprovalDecisionValue.Denied,
                    ToolApprovalDecisionValue.TimedOut,
                    -> AppServerApprovalResponseDecision.Deny(
                        message = turnInput.decision.response ?: "Denied by mobile client.",
                    )
                },
            ),
        )
    }

internal fun ToolPolicy.toWireAllowlist(registry: ExternalToolRegistry?): List<String>? {
    if (allowedTools.isEmpty()) return null
    return allowedTools
        .map { it.value }
        .plus(registry?.listAdvertisedTools().orEmpty().map { it.name })
        .plus(registry?.offeredTools().orEmpty().map { it.name })
        .distinct()
        .sorted()
}

/**
 * Runs [send] (the input send and its `input_accepted` wait), abandoning it
 * with a null result when [collector] ends first. A turn the collector already settled (terminal,
 * watchdog, superseded generation) must not stay parked on an ack that will never arrive.
 */
internal suspend fun <T : Any> untilCollectorEnds(collector: Job, send: suspend () -> T?): T? = coroutineScope {
    val ack = async { send() }
    select<T?> {
        ack.onAwait { it }
        collector.onJoin {
            ack.cancel()
            null
        }
    }
}

/**
 * Waits for [collector], or fails the turn at once on [inputFailure]. The input failure's release
 * reason is recorded BEFORE the collector is cancelled, so the cancellation that tears the
 * collector down is not mistaken for why the turn ended. After a plain join the collector has
 * already recorded its own reason (normal completion, watchdog timeout, ...).
 */
internal suspend fun joinCollectorOrHandleFailure(
    collector: Job,
    inputFailure: InputAcceptance.Failure?,
    release: TurnReleaseRecord,
    onFailure: suspend (String) -> Unit,
) {
    if (inputFailure != null) {
        // letta-mobile-qygvv.1: the server will never run this input — fail
        // now instead of waiting out the idle watchdog.
        release.record(inputFailure.releaseReason)
        collector.cancelAndJoin()
        onFailure(inputFailure.failureReason)
        return
    }
    collector.join()
}

/**
 * A turn ended from inside the frame loop without a server terminal: the
 * connection generation rolled, or the server dropped this lease's queued input.
 */
internal enum class AbruptTurnEnding(
    val status: RuntimeRunStatus,
    val reason: String,
    /** Set when the ending is also recorded as the owner's terminal. */
    val ownerTerminalSource: String?,
) {
    GenerationSuperseded(RuntimeRunStatus.Failed, "Connection generation superseded during turn", null),
    QueuedInputCancelled(RuntimeRunStatus.Cancelled, QUEUED_INPUT_CANCELLED_REASON, "update_queue_cancelled"),
    ;

    fun draftFor(command: TurnCommand): RuntimeEventDraft = command.lifecycleDraft(status, reason = reason)
}
