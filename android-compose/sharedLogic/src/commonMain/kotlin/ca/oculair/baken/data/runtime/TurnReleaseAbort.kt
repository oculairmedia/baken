package ca.oculair.baken.data.runtime

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.util.Telemetry
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A cancellation that ends a turn lease WITHOUT the server turn needing an
 * `abort_message`, because the server turn is already over, unreachable, or owned elsewhere.
 *
 * Any other cancellation of a lease that saw no server terminal (a user cancel, a host scope
 * closing) aborts the server turn, so the server and the client agree the turn is over.
 */
internal open class TurnReleaseCancellation(message: String) : CancellationException(message)

/** A host stops observing a turn that keeps running under another owner: do not abort it. */
internal class TurnHandoverCancellation(message: String = "turn handed over") : TurnReleaseCancellation(message)

/** The lease's connection generation is gone; the server cancels an unobserved turn on WS close. */
internal class ConnectionSupersededCancellation(message: String) : TurnReleaseCancellation(message)

/** The busy-path reconcile proved the server loop idle; there is no server turn to abort. */
internal class DeadOwnerReleasedCancellation :
    TurnReleaseCancellation("owner released: App Server loop is waiting on input")

internal fun Throwable.isTurnReleaseWithoutAbort(): Boolean {
    var cause: Throwable? = this
    var depth = 0
    while (cause != null && depth < MAX_CAUSE_DEPTH) {
        if (cause is TurnReleaseCancellation) return true
        cause = cause.cause
        depth += 1
    }
    return false
}

private const val MAX_CAUSE_DEPTH = 8

/** What the lease looked like at release, for the orphan-abort decision. */
internal data class LeaseReleaseFacts(
    val key: TurnRuntimeKey,
    val leaseToken: Long,
    val releaseReason: String,
    val releaseCause: Throwable?,
    /** The lease phase at release; a [TurnLeasePhase.Queued] lease has no server run of its own. */
    val phase: TurnLeasePhase,
    val runId: String?,
    val lastTerminal: String?,
    val lastTerminalSource: String?,
    val generationSuperseded: Boolean,
    val abortAlreadyRequested: Boolean,
)

/**
 * Never leave a server turn running with nobody observing it.
 *
 * When a lease ends without a server terminal (idle watchdog, stream error, or a cancellation
 * that is not a handover), the server may still be running the turn. Its approvals then block
 * the conversation queue and every later input queues behind it. This sends `abort_message` for
 * that runtime through the engine's keyed abort, BEFORE the lease is released, so no successor
 * input can queue behind the orphan (an abort also pauses the server queue until the next input).
 */
internal class OrphanedTurnAborter(
    private val abort: suspend (agentId: String, conversationId: String, runId: String?) ->
        AppServerInboundFrame.AbortMessageResponse,
    private val noteSettled: (TurnRuntimeKey, String?) -> Unit,
    private val timeoutMs: Long = ORPHAN_ABORT_TIMEOUT_MS,
) {
    fun shouldAbort(facts: LeaseReleaseFacts): Boolean =
        mayOutliveRelease(facts) && !facts.abortAlreadyRequested && namesOwnRun(facts)

    /**
     * True when the lease's server turn may keep running after release unless an abort of it is
     * confirmed: the lease ended without a server terminal, on the live connection, with a run of
     * its own (a [TurnLeasePhase.Queued] lease has none), and not because the turn is over,
     * unreachable or owned elsewhere.
     */
    fun mayOutliveRelease(facts: LeaseReleaseFacts): Boolean {
        if (facts.releaseReason !in ABORTING_REASONS) return false
        if (facts.generationSuperseded || facts.phase == TurnLeasePhase.Queued) return false
        if (facts.lastTerminal != null && facts.lastTerminalSource !in LOCAL_TERMINAL_SOURCES) return false
        return facts.releaseCause?.isTurnReleaseWithoutAbort() != true
    }

    /**
     * `abort_message` without a run id aborts WHATEVER run is active on the
     * runtime, which may be another viewer's turn, and it also pauses the server queue.
     *
     *  - A lease still [TurnLeasePhase.Queued] has no run of its own: the active run belongs to
     *    the turn ahead, so it is never aborted, with or without a run id.
     *  - A cancellation that never saw this lease's run cannot name it, so it does not abort.
     */
    private fun namesOwnRun(facts: LeaseReleaseFacts): Boolean {
        if (facts.phase == TurnLeasePhase.Queued) return false
        return facts.runId != null || facts.releaseReason !in NEEDS_OWN_RUN_REASONS
    }

    /**
     * Sends the abort when [shouldAbort]; never throws, bounded by [timeoutMs].
     *
     * Returns false when the server turn may still be running after release: it
     * [mayOutliveRelease] and no abort of it was confirmed (not sent, refused, timed out or
     * failed). A successful response confirms it either way: `aborted=false` means the server had
     * no such run active.
     */
    @Suppress("CancellationMustPropagate") // NonCancellable release cleanup: nothing may escape or the lease leaks.
    suspend fun abortIfOrphaned(facts: LeaseReleaseFacts): Boolean {
        if (!shouldAbort(facts)) return !mayOutliveRelease(facts)
        // A late terminal for the aborted run must not end the next turn on this key.
        noteSettled(facts.key, facts.runId)
        var confirmed = false
        val outcome = try {
            withTimeoutOrNull(timeoutMs.milliseconds) {
                abort(facts.key.agentId, facts.key.conversationId, facts.runId)
            }?.let { response ->
                confirmed = response.success
                if (response.success) "aborted=${response.aborted}" else "error=${response.error.orEmpty()}"
            } ?: "timeout"
        } catch (error: Throwable) {
            // Runs in the lease's NonCancellable release path: nothing may escape it, or the
            // lease would never be released.
            "failed=${error::class.simpleName}"
        }
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.orphanAbort",
            "key" attr facts.key.toString(),
            "leaseToken" attr facts.leaseToken,
            "releaseReason" attr facts.releaseReason,
            "runId" attr (facts.runId ?: "<none>"),
            "outcome" attr outcome,
            level = if (outcome.startsWith("aborted=")) Telemetry.Level.INFO else Telemetry.Level.WARN,
        )
        return confirmed
    }

    companion object {
        const val ORPHAN_ABORT_TIMEOUT_MS: Long = 5_000L
        private val ABORTING_REASONS = setOf(
            TurnReleaseReason.WATCHDOG_TIMEOUT,
            TurnReleaseReason.STREAM_ERROR,
            TurnReleaseReason.CANCELLATION,
            // letta-mobile-by4vm.7: before it had its own reason, a throwing input send was
            // released as a cancellation; it keeps that abort rule.
            TurnReleaseReason.INPUT_SEND_FAILED,
        )

        /** Reasons that abort only a run this lease saw (no run-id-less abort of someone else's). */
        private val NEEDS_OWN_RUN_REASONS = setOf(TurnReleaseReason.CANCELLATION, TurnReleaseReason.INPUT_SEND_FAILED)

        /** Terminals the engine synthesized itself; they are not evidence the server turn ended. */
        private val LOCAL_TERMINAL_SOURCES = setOf("idle_timeout", "input_rejected")
    }
}
