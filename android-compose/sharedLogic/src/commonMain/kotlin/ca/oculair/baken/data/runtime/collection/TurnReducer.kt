package ca.oculair.baken.data.runtime.collection

/** One collection per admitted lease. Tokens are fresh, even when server run IDs repeat. */
internal object TurnReducer {
    data class State<T>(val token: Long, val outcome: T? = null)
    data class StopCollection(val token: Long, val atMs: Long)
    data class Step<T>(val state: State<T>, val effect: StopCollection? = null)

    fun <T : Any> reduce(state: State<T>, token: Long, event: T, now: Long): Step<T> =
        if (state.token != token || state.outcome != null) Step(state)
        else Step(state.copy(outcome = event), StopCollection(token, now))

    data class AbortEffects(val settle: Boolean, val clearApprovals: Boolean)

    fun abortEffects(named: Boolean, success: Boolean, aborted: Boolean) = AbortEffects(
        settle = success && (!named || aborted),
        clearApprovals = success && aborted,
    )
}
