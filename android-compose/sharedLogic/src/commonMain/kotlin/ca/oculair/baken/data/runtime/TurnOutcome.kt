package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnMachine.Event

import ca.oculair.baken.data.turn.TurnOutcome

import ca.oculair.baken.data.turn.TurnMachine.Effect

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


/**
 * The single outcome of one turn's collection. The first [complete] wins and runs [stopCollecting]
 * (which cancels the frame loop's own job), so whichever coroutine ends the turn (the frame loop,
 * the settle window, the reconnect countdown or the watchdog) stops collection the same way,
 * without throwing.
 */
internal class TurnCompletion(
    private val token: Long = 0,
    private val slot: TurnLeaseSlot? = null,
    private val stopCollecting: () -> Unit,
) {
    private val standalone = atomic<TurnOutcome?>(null)
    val outcome: TurnOutcome? get() = slot?.state?.takeIf { it.token == token }?.outcome ?: standalone.value
    val isSettled: Boolean get() = outcome != null

    fun complete(outcome: TurnOutcome) {
        val won = if (slot != null) Effect.StopCollection in slot.apply(Event.Completed(token, outcome)).effects
        else standalone.compareAndSet(null, outcome)
        if (won) stopCollecting()
    }
}

internal fun TurnOutcome.danglingReason(): String? =
        if (this == TurnOutcome.IdleTimedOut) "Tool execution interrupted by turn timeout" else null
