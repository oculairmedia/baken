package com.letta.mobile.data.runtime.delivery

/**
 * What the App Server said about one `create_message` input.
 *
 * The server acknowledges an `input` with `input_accepted` only when it carried a
 * `request_id`. Without the ack the engine could not tell a queued input (the
 * runtime is still streaming, has a pending approval, …) or a rejected one
 * ("Runtime is no longer active") from a turn that is simply slow, so both hung
 * silently until the 300s idle watchdog fired.
 */
internal sealed interface InputAcceptance {
    /** The input started a turn right away. */
    data object Started : InputAcceptance

    /** The input was queued behind an active turn or a pending approval. */
    data object Queued : InputAcceptance

    /** The input will never run; [failureReason] is what the turn fails with. */
    sealed interface Failure : InputAcceptance {
        val failureReason: String
        val kind: String
    }

    /** `accepted=false`: the input will never run. */
    data class Rejected(val error: String, val placement: InputPlacementRefusal? = null) : Failure {
        override val failureReason: String get() = error
        override val kind: String get() = "rejected"
    }

    /**
     * `accepted=false` with a stable placement on another core (node-protocol-v1 N-4.6a, placement-v1 P-63):
     * the input never ran here and belongs to [holder]. This engine routes nowhere; the session layer that
     * owns several authenticated hosts decides whether one of them is that holder. The turn's text stays the
     * enqueue failure a person already reads, and [placement] keeps the contract fields a relay forwards.
     */
    data class HeldElsewhere(val error: String, val holder: ForeignHolder, val placement: InputPlacementRefusal) : Failure {
        override val failureReason: String get() = "$INPUT_NOT_ENQUEUED_MARKER$error"
        override val kind: String get() = "held_elsewhere"
    }

    /**
     * The transport lost the connection generation before the ack arrived. The
     * input may or may not have reached the server, but no frame for it can reach
     * this lease any more.
     */
    data class ConnectionLost(val error: String) : Failure {
        override val failureReason: String get() = INPUT_CONNECTION_LOST_REASON
        override val kind: String get() = "connection_lost"
    }

    /**
     * Sending the input threw before any acknowledgement could be read. The
     * input may or may not have reached the server, so the turn fails and the orphan-abort rules
     * for a cancelled lease apply (an abort only when this lease's own run was seen).
     */
    data class SendFailed(val error: String) : Failure {
        override val failureReason: String get() = "App Server input could not be sent: $error"
        override val kind: String get() = "send_failed"
    }

    /**
     * A user message the host refused to enqueue (`accepted=false`). It carries the same [error]
     * as [Rejected]; only the turn's failure text differs, so the person reads "failed to enqueue"
     * and copies their message instead of seeing a generic dead turn. The acknowledgement a relay
     * forwards keeps the raw [Rejected] error.
     */
    data class NotEnqueued(val error: String) : Failure {
        override val failureReason: String get() = "$INPUT_NOT_ENQUEUED_MARKER$error"
        override val kind: String get() = "not_enqueued"
    }

    /**
     * The delivery gate ([INPUT_DELIVERY_GATE_MS]) closed with no `input_accepted` from a host that
     * acknowledges every input, and no run of this lease was seen. The input may or may not have
     * reached the host, so the turn stops being live without an abort and the person is told to
     * refresh before sending again.
     */
    data object Unconfirmed : Failure {
        override val failureReason: String get() = INPUT_DELIVERY_UNCONFIRMED_REASON
        override val kind: String get() = "unconfirmed"
    }

    /**
     * No ack to act on: the client cannot correlate `input_accepted` (a fake or a
     * pre-0.32 bridge) or the ack timed out. The turn proceeds exactly as it did
     * before acknowledgement existed — the idle watchdog stays the backstop.
     */
    data class Unacknowledged(val reason: String) : InputAcceptance
}

/**
 * How long a user message may wait for `input_accepted` before its delivery is unconfirmed.
 * Matches the reference desktop client's acceptance timeout.
 */
internal const val INPUT_DELIVERY_GATE_MS: Long = 15_000L

/** [InputAcceptance.Unacknowledged.reason] when the delivery gate, not the request timeout, closed. */
internal const val DELIVERY_GATE_CLOSED_REASON = "delivery_gate"

/** The failure text of [InputAcceptance.ConnectionLost]. */
internal const val INPUT_CONNECTION_LOST_REASON = "App Server connection lost before the input was accepted"
