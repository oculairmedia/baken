package ca.oculair.baken.data.runtime

/** One collection per admitted lease. Tokens are fresh, even when server run IDs repeat. */
internal object TurnReducer {
    data class State(val token: Long, val outcome: TurnOutcome? = null)
    data class StopCollection(val token: Long, val atMs: Long)
    data class Step(val state: State, val effect: StopCollection? = null)

    fun reduce(state: State, token: Long, event: TurnOutcome, now: Long): Step =
        if (state.token != token || state.outcome != null) Step(state)
        else Step(state.copy(outcome = event), StopCollection(token, now))

    fun releaseReason(outcome: TurnOutcome): String = when (outcome) {
        TurnOutcome.Completed -> TurnReleaseReason.NORMAL_COMPLETION
        TurnOutcome.StreamEnded -> TurnReleaseReason.STREAM_ENDED
        TurnOutcome.IdleTimedOut -> TurnReleaseReason.WATCHDOG_TIMEOUT
    }

    fun danglingReason(outcome: TurnOutcome): String? =
        if (outcome == TurnOutcome.IdleTimedOut) "Tool execution interrupted by turn timeout" else null

    data class AbortEffects(val settle: Boolean, val clearApprovals: Boolean)

    fun abortEffects(runId: String?, success: Boolean, aborted: Boolean) = AbortEffects(
        settle = success && (runId == null || aborted),
        clearApprovals = success && aborted,
    )
}
