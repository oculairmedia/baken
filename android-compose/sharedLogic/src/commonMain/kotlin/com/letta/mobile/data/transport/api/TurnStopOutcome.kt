package com.letta.mobile.data.transport.api

import com.letta.mobile.util.telemetryAttributes

/**
 * How a Stop of one conversation's active turn ended, as [IChannelTransport.cancel] reports it.
 *
 * Only [Stopped] is the server's word that the run stopped (`abort_message_response` with
 * `success` and `aborted`). Everything else leaves the turn to its own terminal or to the
 * transport's bounded synthetic one, and the caller falls back to clearing the run locally.
 */
sealed interface TurnStopOutcome {
    /** True when the turn will not keep running on the server because of this Stop. */
    val stopped: Boolean

    /** The server confirmed it aborted the turn's own run. */
    data object Stopped : TurnStopOutcome {
        override val stopped: Boolean = true
    }

    /**
     * The turn's input was still waiting in the server queue, so there was no run to abort; ending
     * the turn takes its input off the queue.
     */
    data object Withdrawn : TurnStopOutcome {
        override val stopped: Boolean = true
    }

    /**
     * The Stop did not stop a run.
     *
     */
    data class NotStopped(
        /** One of the companion's reason codes (stable telemetry values). */
        val reason: String,
        /** The server's error text when the abort itself failed; null when there was nothing to abort. */
        val error: String? = null,
    ) : TurnStopOutcome {
        override val stopped: Boolean = false
    }

    /** Reason codes for [NotStopped]; stable telemetry values. */
    companion object {
        /** The conversation had no active turn on this transport. */
        const val NO_ACTIVE_TURN = "noActiveTurn"

        /** The server answered but had no run of this turn to abort. */
        const val NOT_ABORTED = "notAborted"

        /** The server refused the abort (`success = false`). */
        const val REFUSED = "refused"

        /** The abort could not be sent or its answer could not be read. */
        const val ABORT_FAILED = "abortFailed"

        /** The turn's server run id did not arrive before the deadline, so no abort was sent. */
        const val NO_RUN_ID = "noRunId"

        /** The turn ended before its server run id arrived, so there was nothing left to abort. */
        const val TURN_ENDED = "turnEnded"

        /** The abort went out but the server did not answer before the deadline. */
        const val UNANSWERED = "unanswered"

        /** A newer turn replaced the stopped one before the abort went out; nothing was sent. */
        const val REPLACED = "replaced"

        /** The transport closed before the Stop finished. */
        const val CLOSED = "closed"
    }
}

/**
 * Whether this Stop stopped the run, logging a [TurnStopOutcome.NotStopped] as the WARN event
 * `interrupt.abortNotConfirmed` under [tag] with [attributes], its reason and its error.
 */
fun TurnStopOutcome.stoppedOrReport(tag: String, attributes: List<Pair<String, String?>>): Boolean {
    if (this is TurnStopOutcome.NotStopped) {
        com.letta.mobile.util.Telemetry.event(
            tag, "interrupt.abortNotConfirmed",
            attrs = (attributes + listOf("reason" to reason, "error" to error)).telemetryAttributes(),
            level = com.letta.mobile.util.Telemetry.Level.WARN,
        )
    }
    return stopped
}
