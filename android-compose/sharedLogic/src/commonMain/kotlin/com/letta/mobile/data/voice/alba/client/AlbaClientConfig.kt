package com.letta.mobile.data.voice.alba.client

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long each kind of request may take. */
data class AlbaTimeouts(
    /** Opening a connection. */
    val connect: Duration = 5.seconds,
    /** A plain request (lease, partial, triage, live turn). */
    val request: Duration = 30.seconds,
    /** A job long-poll: the server's cap plus headroom. */
    val longPoll: Duration = 40.seconds,
    /** Silence between two chunks of a speech stream. */
    val streamIdle: Duration = 60.seconds,
)

/** The client's retry rules R21 and R22 of the product requirements. */
data class AlbaRetryPolicy(
    /** Triage attempts, all with the same request id (R21). */
    val triageAttempts: Int = 3,
    /** The delay before a triage retry grows by this much per attempt. */
    val triageStep: Duration = 300.milliseconds,
    /** Attempts for idempotent fetches: job polls and speech lines (R22). */
    val fetchAttempts: Int = 6,
    /** The delay before a fetch retry grows by this much per attempt. */
    val fetchStep: Duration = 400.milliseconds,
) {
    init {
        require(triageAttempts >= 1 && fetchAttempts >= 1) { "At least one attempt" }
    }
}
