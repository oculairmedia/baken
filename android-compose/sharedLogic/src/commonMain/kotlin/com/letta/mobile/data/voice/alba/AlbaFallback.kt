package com.letta.mobile.data.voice.alba

/**
 * Why the Alba voice mode gave up and the app should return to the cascade voice mode (requirement
 * R2). A page shows a short notice for the reason and starts the cascade; nothing else in Alba
 * continues after one of these.
 */
enum class AlbaFallbackReason {
    /** The sidecar could not be reached (lease, triage or the WebSocket). */
    SIDECAR_UNREACHABLE,

    /** Triage answered with an upstream failure (HTTP 502, `route: "error"`) after its retries. */
    TRIAGE_FAILED,

    /** The call's WebSocket failed or closed before the handshake. */
    CALL_FAILED_BEFORE_HANDSHAKE,

    /** The duplex server did not complete the handshake in time (on `alba-int` a busy server waits). */
    HANDSHAKE_TIMEOUT,

    /** The call was closed with 4409 (another device owns the conversation) and the lease could not be re-selected. */
    CALL_FENCED,

    /** The duplex server answered `busy`: another call is active. */
    CALL_BUSY,
}

/** The signal that Alba is over and the cascade should take the conversation. */
data class AlbaFallback(
    /** Why. */
    val reason: AlbaFallbackReason,
)
