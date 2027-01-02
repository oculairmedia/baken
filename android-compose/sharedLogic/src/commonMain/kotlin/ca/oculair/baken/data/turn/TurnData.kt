package ca.oculair.baken.data.turn

internal data class TurnScope(val agentId: String, val conversationId: String, val actingUserId: String? = null)

internal data class ReleaseEvidence(
    val releaseReason: String,
    val handover: Boolean,
    val phase: TurnLeasePhase,
    val runId: String?,
    val lastTerminal: String?,
    val lastTerminalSource: String?,
    val generationSuperseded: Boolean,
    val abortAlreadyRequested: Boolean,
)

internal enum class OwnerLiveness { Dead, Alive, Inconclusive }

enum class TurnLeasePhase {
    Preparing,
    Starting,
    /**
     * `input_accepted{disposition: queued}` — the input waits
     * behind an active turn or pending approval. The idle watchdog is paused until
     * the first stream frame (or `update_queue` dequeue) shows the turn started.
     */
    Queued,
    Streaming,
    Retiring,
    Terminal,
}

internal object TurnReleaseReason {
    /** The turn reached a terminal (server, settle window, session cut-off or an abrupt local ending). */
    const val NORMAL_COMPLETION = "normal_completion"

    /** The idle watchdog fired: no frame for the idle window. */
    const val WATCHDOG_TIMEOUT = "watchdog_timeout"

    /** The turn's coroutine was cancelled (user cancel, handover, host scope closing). */
    const val CANCELLATION = "cancellation"

    /** The frame collector failed. */
    const val STREAM_ERROR = "stream_error"

    /** The App Server refused the input, or the connection dropped before its ack. */
    const val INPUT_REJECTED = "input_rejected"

    /** Sending the input threw before any acknowledgement could be read. */
    const val INPUT_SEND_FAILED = "input_send_failed"

    /**
     * The delivery gate closed: a host that acknowledges inputs sent no `input_accepted` and no
     * run of this lease was seen. The input may still have reached the host, so the release never
     * aborts; the person refreshes to check instead.
     */
    const val INPUT_UNCONFIRMED = "input_unconfirmed"

    /** Preflight (permission mode) or `runtime_start` failed: no input was ever sent. */
    const val START_FAILED = "start_failed"

    /** The inbound stream finished without a terminal and without an error. */
    const val STREAM_ENDED = "stream_ended"
}

internal sealed interface TurnOutcome {
    /** A terminal went out: the server's, the settle window's, a session cut-off's or a local ending's. */
    data object Completed : TurnOutcome

    /** The idle watchdog fired; the caller publishes the Failed terminal. */
    data object IdleTimedOut : TurnOutcome

    /** The inbound stream finished with no terminal and no error. */
    data object StreamEnded : TurnOutcome
}

internal fun TurnOutcome.releaseReason(): String = when (this) {
        TurnOutcome.Completed -> TurnReleaseReason.NORMAL_COMPLETION
        TurnOutcome.StreamEnded -> TurnReleaseReason.STREAM_ENDED
        TurnOutcome.IdleTimedOut -> TurnReleaseReason.WATCHDOG_TIMEOUT
    }
