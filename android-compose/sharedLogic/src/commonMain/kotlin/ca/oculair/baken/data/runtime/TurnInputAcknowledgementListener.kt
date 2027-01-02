package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase

import ca.oculair.baken.data.runtime.delivery.ForeignHolder
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.runtime.RunId
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.RuntimeEventPayload
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the engine concluded about one turn's input, in App Server
 * `input_accepted` terms. [disposition] is `started` or `queued` when [accepted]; [error] is the
 * failure text when it is not.
 */
data class TurnInputAcknowledgement(
    val accepted: Boolean,
    val disposition: String?,
    val error: String? = null,
) {
    /** Structured placement fields for a relay to return under its own request ID and scope. */
    internal var placementFields: JsonObject? = null

    /** The stable holder on another core a refusal named; null for every other outcome. Never a dial address. */
    internal var heldElsewhere: ForeignHolder? = null

    companion object {
        const val STARTED = "started"
        const val QUEUED = "queued"

        val Started = TurnInputAcknowledgement(accepted = true, disposition = STARTED)
        val Queued = TurnInputAcknowledgement(accepted = true, disposition = QUEUED)

        fun rejected(error: String) = TurnInputAcknowledgement(accepted = false, disposition = null, error = error)
    }
}

/**
 * Observes the engine's input acceptance for the turn collected in this
 * coroutine context. The Iroh node runs its clients' turns itself, so it has no upstream
 * `input_accepted` to forward; it installs this element around `runTurn(...).collect` and answers
 * its client from what the engine learned. Absent (every other caller) it is a no-op.
 */
class TurnInputAcknowledgementListener(
    private val onAcknowledged: suspend (TurnInputAcknowledgement) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** A relay forwards placement hints to the originating client, which owns the one retry budget. */
    internal var relaysInput: Boolean = false

    // The processor stamps a copy of the draft, retaining its lifecycle payload. Match by
    // identity so a discarded or speculative draft cannot lend its provenance to another.
    private val terminal = atomic<Pair<RuntimeEventPayload, AppServerInboundFrame>?>(null)
    private val abortedRun = atomic<String?>(null)

    internal fun observeMappedTerminal(frame: AppServerInboundFrame, drafts: List<RuntimeEventDraft>) {
        if (frame !is AppServerInboundFrame.StreamDelta && frame !is AppServerInboundFrame.TurnFinished) return
        val lifecycle = drafts.lastOrNull()?.payload as? RuntimeEventPayload.RunLifecycleChanged ?: return
        terminal.value = lifecycle to frame
    }

    internal fun terminalFor(payload: RuntimeEventPayload?): AppServerInboundFrame? =
        terminal.value?.takeIf { it.first === payload }?.second

    internal val confirmedAbort: RunId? get() = abortedRun.value?.let(::RunId)

    /** A response names the request, but only its command names the run. */
    internal fun observeAbort(command: AppServerCommand.AbortMessage, response: AppServerInboundFrame.AbortMessageResponse) {
        val run = command.runId
        if (run.isNullOrBlank()) return
        if (!response.success || !response.aborted) return
        if (response.answers(command)) abortedRun.value = run
    }

    suspend fun acknowledge(ack: TurnInputAcknowledgement) = onAcknowledged(ack)

    companion object Key : CoroutineContext.Key<TurnInputAcknowledgementListener>
}

private fun AppServerInboundFrame.AbortMessageResponse.answers(command: AppServerCommand.AbortMessage): Boolean {
    if (requestId.isBlank()) return false
    return requestId == command.requestId && runtime == command.runtime
}

/** Both sides of an abort RPC must name the same live lease, run and connection. */
internal fun TurnLease.stillOwnsAbort(slot: TurnLeaseSlot?, requestedRun: String?, generation: Long): Boolean {
    val current = slot?.lease ?: return false
    if (requestedRun.isNullOrBlank() || runId != requestedRun) return false
    if (phase != TurnLeasePhase.Streaming) return false
    return current.sameAbortOwner(this) && !current.isBehind(generation)
}

private fun TurnLease.sameAbortOwner(original: TurnLease): Boolean {
    if (token != original.token || connectionGeneration != original.connectionGeneration) return false
    return runId == original.runId && phase == original.phase
}

/** The acknowledgement a relayed client should see for this engine-side [InputAcceptance]. */
internal fun InputAcceptance.toAcknowledgement(): TurnInputAcknowledgement = when (this) {
    InputAcceptance.Started -> TurnInputAcknowledgement.Started
    InputAcceptance.Queued -> TurnInputAcknowledgement.Queued
    is InputAcceptance.Rejected -> TurnInputAcknowledgement.rejected(error).also { it.placementFields = placement?.fields }
    is InputAcceptance.HeldElsewhere -> TurnInputAcknowledgement.rejected(error).also {
        it.placementFields = placement.fields
        it.heldElsewhere = holder
    }
    is InputAcceptance.Failure -> TurnInputAcknowledgement.rejected(failureReason)
    // The input was sent; only the upstream ack is missing, and the turn runs as it did pre-ack.
    is InputAcceptance.Unacknowledged -> TurnInputAcknowledgement.Started
}

/** Reports [ack] to the collecting context's listener, if one is installed. */
internal suspend fun reportInputAcknowledgement(ack: TurnInputAcknowledgement) {
    currentCoroutineContext()[TurnInputAcknowledgementListener]?.acknowledge(ack)
}
