package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Keeps a QUEUED lease from adopting the turn ahead of it.
 *
 * While this lease's input waits in the server queue its own run does not exist yet, so every
 * run-bearing frame on the runtime belongs to another turn (another viewer's, or one parked on an
 * approval). Letting those frames through used to end the queued wait, promote the other turn's
 * run id, and complete this lease on the other turn's terminal, after which the server ran the
 * queued input with nobody observing it.
 *
 * While [QueuedInputTracker.isQueued]: `stream_delta`, `turn_finished` and `update_loop_status`
 * are skipped for this lease, and their run ids (plus any run id promoted from frames that raced
 * ahead of the `queued` ack) are remembered as foreign. After the `update_queue` dequeue, late
 * frames of a foreign run are still skipped, so the turn ahead's trailing `turn_finished` cannot
 * complete this lease either.
 *
 * Only the lease's collector calls [skip], so the foreign set needs no synchronization. Binding a
 * run to this input by `client_message_id` (0.32.17 `client_message_ids_by_run_id`) is left to the
 * turn-run binding ([bindRun]), which decides "is this run mine": a [RunOwnership.Own] frame is
 * never skipped here, and a [RunOwnership.Foreign] one never reaches this gate. This gate only
 * decides "am I still queued" for the frames the binding cannot place.
 */
internal class QueuedLeaseFrameGate(private val queuedInput: QueuedInputTracker) {
    private val foreignRunIds = mutableSetOf<String>()

    /** Whether [received] must not reach this lease's boundary, run-id promotion or projection. */
    fun skip(received: AppServerReceivedFrame, leaseRunId: String?, ownership: RunOwnership): Boolean {
        if (ownership == RunOwnership.Own) return false
        if (leaseRunId == null && queuedInput.acknowledgement.isRefusedTail(received)) return true
        val frame = received.frame
        if (queuedInput.isQueued) {
            if (!frame.isRunScoped()) return false
            // Anything promoted before the queued ack came from the turn ahead.
            leaseRunId?.takeIf { it.isNotBlank() }?.let(foreignRunIds::add)
            received.runIdOrNull()?.let(foreignRunIds::add)
            return true
        }
        val runId = received.runIdOrNull() ?: return false
        return runId in foreignRunIds
    }

    private fun AppServerInboundFrame.isRunScoped(): Boolean =
        this is AppServerInboundFrame.StreamDelta ||
            this is AppServerInboundFrame.TurnFinished ||
            this is AppServerInboundFrame.UpdateLoopStatus

    private fun AppServerReceivedFrame.runIdOrNull(): String? = when (val frame = frame) {
        is AppServerInboundFrame.TurnFinished -> frame.runId?.takeIf { it.isNotBlank() }
        else -> frameRunIdOrNull()
    }
}

/**
 *  (the second race): opens once this lease's `input_accepted` is
 * resolved, whatever it said.
 *
 * The collector runs while the send coroutine still awaits the ack. A terminal of the turn ahead
 * that reaches the collector first used to complete this lease, because the input was not known
 * to be Queued yet. [awaitBefore] holds such a frame until the ack is resolved, so the Queued
 * gate ([QueuedLeaseFrameGate]) can recognise it as foreign.
 */
internal class InputAcknowledgementLatch {
    // A placement refusal resolves the first request. No request is outstanding during its retry delay.
    private val attempt = atomic<CompletableDeferred<Unit>?>(CompletableDeferred())

    // Only the lease's serial collector reads and writes this, between awaitBefore and the frame gate.
    private var refusedTail: AppServerReceivedFrame? = null

    val isOpen: Boolean get() = attempt.value?.isCompleted == true

    fun release() {
        attempt.value?.complete(Unit)
    }

    /** Wake a terminal already waiting on the refused request. Give the next send its own lost-ack timeout. */
    suspend fun deferPlacement(waitMs: Long) {
        attempt.getAndSet(null)?.complete(Unit)
        try {
            delay(waitMs.milliseconds)
        } finally {
            attempt.value = CompletableDeferred()
        }
    }

    /** Keep live activity as evidence. Only a terminal or idle tail without an owned run can be discarded. */
    fun isRefusedTail(received: AppServerReceivedFrame): Boolean {
        if (refusedTail !== received) return false
        val status = (received.frame as? AppServerInboundFrame.UpdateLoopStatus)?.loopStatus ?: return true
        return status.status == TurnBoundaryGate.LOOP_WAITING_ON_INPUT && status.activeRunIds.isEmpty()
    }

    /**
     * Holds a frame that could end the turn until the ack is resolved. Frames of this input's own
     * run never wait. A lost ack opens the latch after [PRE_ACK_TERMINAL_WAIT_MS], once, so the
     * turn's own terminal still ends it (the behaviour before acknowledgement existed).
     */
    suspend fun awaitBefore(received: AppServerReceivedFrame, ownership: RunOwnership) {
        refusedTail = null
        val current = attempt.value
        if (ownership == RunOwnership.Own || current?.isCompleted == true) return
        if (!received.canEndTurn()) return
        if (current == null) {
            refusedTail = received
            return
        }
        withTimeoutOrNull(PRE_ACK_TERMINAL_WAIT_MS.milliseconds) { current.await() } ?: current.complete(Unit)
        if (current !== attempt.value) refusedTail = received
    }

    private fun AppServerReceivedFrame.canEndTurn(): Boolean = when (frame) {
        is AppServerInboundFrame.TurnFinished -> true
        is AppServerInboundFrame.UpdateLoopStatus -> frame.loopStatus.status != TurnBoundaryGate.LOOP_UNKNOWN
        is AppServerInboundFrame.StreamDelta -> lifecycleStatusFromTerminal() != null
        else -> false
    }

    internal companion object {
        /** The ack precedes the terminal on the wire; this only bounds a lost ack. */
        const val PRE_ACK_TERMINAL_WAIT_MS = 250L
    }
}
