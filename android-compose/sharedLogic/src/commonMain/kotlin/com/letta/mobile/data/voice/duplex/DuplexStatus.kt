package com.letta.mobile.data.voice.duplex

/** Where an Alba duplex session stands, for the voice card. Carries no audio. */
sealed interface DuplexStatus {
    /** Connecting to the server and waiting for its handshake. */
    data object Connecting : DuplexStatus

    /** In a call; [view] is what it shows. */
    data class Live(
        /** Alba's latest words and the last lookup stage. */
        val view: DuplexCallView,
    ) : DuplexStatus

    /** Alba could not start for [reason]; the session uses the cascade instead. */
    data class FellBack(
        /** Why. */
        val reason: DuplexStartFailure,
    ) : DuplexStatus

    /** The server ended the call. */
    data object Ended : DuplexStatus
}
