package ca.oculair.baken.data.feed.client

import ca.oculair.baken.data.feed.wire.ConversationFeedWire
import ca.oculair.baken.data.feed.wire.FeedDelta
import ca.oculair.baken.data.runtime.admitsParentStreamDelta
import ca.oculair.baken.data.transport.api.HostTurnState
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.AppServerStopReason
import ca.oculair.baken.data.transport.appserver.AppServerTurnBoundary
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** A missing or malformed close flag cannot establish that the host observed a terminal. */
internal fun JsonObject?.terminalObserved(): Boolean = this?.get("terminal_observed") == JsonPrimitive(true)

/** One turn's state for the session: [turn] is the journal's turn id, [run] the server run an abort names. */
internal data class FeedTurnReport(val turn: String, val run: String, val state: HostTurnState)

/**
 * The turns one conversation's journal shows the host running, folded from the entries a [FeedTimelineSource] applies, and what
 * the session's turn owner is told after each read: every running turn whose run is known, and each turn it was told is running
 * that has since closed. A turn is running from its `turn_open` (or its first parent `stream_delta`, when a snapshot's horizon
 * dropped the open) until its `turn_closed`; its run is the newest parent `run_id` it carried.
 */
internal class FeedOpenTurns(private val scope: AppServerRuntimeScope) {
    private val running = LinkedHashMap<String, RunningTurn>()
    private val ended = LinkedHashMap<String, HostTurnState>()
    /** Turns already closed in this journal; a later entry of one never reopens it. */
    private val closed = LinkedHashSet<String>()
    /** The run each turn was last reported running under. */
    private val reported = LinkedHashMap<String, String>()
    private var replacing = false

    /** The host started the journal over: a turn reported running that the new journal does not show running is unobserved. */
    fun reset() {
        running.clear()
        ended.clear()
        closed.clear()
        replacing = true
    }

    fun apply(entry: FeedDelta) {
        if (entry.turn in closed) return
        when (entry.kind) {
            ConversationFeedWire.KIND_TURN_OPEN -> track(entry.turn)
            ConversationFeedWire.KIND_STREAM_DELTA -> entry.payload
                ?.takeIf { admitsParentStreamDelta(it, scope) }
                ?.let { track(entry.turn).observe(it) }
            ConversationFeedWire.KIND_TURN_CLOSED -> close(entry.turn, entry.payload)
        }
    }

    /**
     * What to tell the session now. [complete] is false while the read has more pages: until the whole read is in, a page may
     * end between an old turn's deltas and its close, so nothing is told; a snapshot's turns are judged once it is read.
     */
    fun clearReports() = reported.clear()

    fun report(complete: Boolean): List<FeedTurnReport> {
        if (!complete) return emptyList()
        // Ends first: the owner frees a closed turn before it is told of the next one.
        val reports = mutableListOf<FeedTurnReport>()
        ended.forEach { (turn, state) -> reported.remove(turn)?.let { run -> reports += FeedTurnReport(turn, run, state) } }
        ended.clear()
        if (replacing) {
            replacing = false
            reported.forEach { (turn, run) -> if (turn !in running) reports += FeedTurnReport(turn, run, HostTurnState.Unobserved) }
            reported.keys.retainAll(running.keys)
        }
        running.forEach { (turn, state) ->
            state.run?.let { run ->
                reported[turn] = run
                reports += FeedTurnReport(turn, run, HostTurnState.Open)
            }
        }
        return reports
    }

    private fun track(turn: String): RunningTurn {
        val state = running.getOrPut(turn) { RunningTurn() }
        while (running.size > FeedRowProjector.MAX_OPEN_TURNS) running.remove(running.keys.first())
        return state
    }

    private fun close(turn: String, payload: JsonObject?) {
        val state = running.remove(turn) ?: RunningTurn()
        closed += turn
        while (closed.size > MAX_CLOSED_TURNS) closed.remove(closed.first())
        ended[turn] = state.endedAs(payload.terminalObserved())
    }

    private class RunningTurn {
        var run: String? = null
            private set
        private var stopReason: String? = null
        private var errored = false

        fun observe(payload: JsonObject) {
            payload.text(RUN_ID)?.takeIf(String::isNotBlank)?.let { run = it }
            when (payload.text(MESSAGE_TYPE)) {
                STOP_REASON -> payload.text(STOP_REASON)?.takeIf(AppServerStopReason::isTerminal)?.let { stopReason = it }
                // Only an explicit is_terminal false is a notice the loop recovers from.
                ERROR_MESSAGE, LOOP_ERROR -> if (payload.text(IS_TERMINAL) != "false") errored = true
            }
        }

        fun endedAs(terminalObserved: Boolean): HostTurnState = when {
            !terminalObserved -> HostTurnState.Unobserved
            else -> when (AppServerStopReason.boundaryOf(stopReason)) {
                AppServerTurnBoundary.Cancelled -> HostTurnState.Cancelled
                AppServerTurnBoundary.Failed -> HostTurnState.Failed
                else -> if (stopReason == null && errored) HostTurnState.Failed else HostTurnState.Finished
            }
        }

        private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
    }

    private companion object {
        const val RUN_ID = "run_id"
        const val MESSAGE_TYPE = "message_type"
        const val STOP_REASON = "stop_reason"
        const val ERROR_MESSAGE = "error_message"
        const val LOOP_ERROR = "loop_error"
        const val IS_TERMINAL = "is_terminal"

        /** Most closed turns remembered against a late entry; the oldest is forgotten past it. */
        const val MAX_CLOSED_TURNS = 64
    }
}
