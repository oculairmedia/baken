package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.runtime.collection.TurnReducer

import kotlinx.atomicfu.atomic

/**
 * How a turn's frame collection ended, returned by the collector instead of
 * thrown out of it.
 *
 * It replaces the `TurnCompleted` / `TurnIdleTimedOut` singleton Throwables. Those crossed coroutine
 * boundaries (a settle job or the watchdog is a sibling of the frame loop), so structured
 * concurrency delivered them wrapped in a CancellationException and every abnormal-end catch had to
 * walk the cause chain to tell a clean completion from a real cancel. Being process-wide singletons,
 * each also accumulated `addSuppressed` entries for the life of the process.
 */
internal sealed interface TurnOutcome {
    /** A terminal went out: the server's, the settle window's, a session cut-off's or a local ending's. */
    data object Completed : TurnOutcome

    /** The idle watchdog fired; the caller publishes the Failed terminal. */
    data object IdleTimedOut : TurnOutcome

    /** The inbound stream finished with no terminal and no error. */
    data object StreamEnded : TurnOutcome
}

/**
 * The single outcome of one turn's collection. The first [complete] wins and runs [stopCollecting]
 * (which cancels the frame loop's own job), so whichever coroutine ends the turn (the frame loop,
 * the settle window, the reconnect countdown or the watchdog) stops collection the same way,
 * without throwing.
 */
internal class TurnCompletion(
    private val token: Long = 0,
    private val stopCollecting: () -> Unit,
) {
    private val state = atomic(TurnReducer.State<TurnOutcome>(token))
    val outcome: TurnOutcome? get() = state.value.outcome
    val isSettled: Boolean get() = outcome != null

    fun complete(outcome: TurnOutcome) {
        val before = state.value
        // No timestamp is available on stream closure. Avoid sampling the clock on the CAS path.
        val step = TurnReducer.reduce(before, token, outcome, now = 0L)
        if (step.effect != null && state.compareAndSet(before, step.state)) stopCollecting()
    }
}

internal fun TurnOutcome.releaseReason(): String = when (this) {
        TurnOutcome.Completed -> TurnReleaseReason.NORMAL_COMPLETION
        TurnOutcome.StreamEnded -> TurnReleaseReason.STREAM_ENDED
        TurnOutcome.IdleTimedOut -> TurnReleaseReason.WATCHDOG_TIMEOUT
    }

internal fun TurnOutcome.danglingReason(): String? =
        if (this == TurnOutcome.IdleTimedOut) "Tool execution interrupted by turn timeout" else null
