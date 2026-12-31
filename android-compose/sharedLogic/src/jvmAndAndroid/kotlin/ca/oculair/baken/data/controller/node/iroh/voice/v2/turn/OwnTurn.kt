package ca.oculair.baken.data.controller.node.iroh.voice.v2.turn

import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Which of a conversation's frames belong to ONE voice turn: the input sent under [request] with the client message id
 * [clientMessageId]. Several turns share a conversation's frames (a finished call's journal entry is a turn of the very
 * conversation a redialled call delegates into, and the person may type), and only this turn's may answer or end it.
 *
 * letta-code 0.34.70 says whose a turn is: `input_accepted` (by `request_id`) says whether the input started now or was
 * queued, `update_queue` removals say when a queued one left the queue (by `client_message_id`),
 * `update_loop_status.loop_status.client_message_ids_by_run_id` says which `client_message_id`s each run consumed, and it is
 * sent before a run's first delta; every delta and `turn_finished` carries its `run_id`. So:
 * - before this input is running (not yet acknowledged, or queued) every run is another turn's, unless the server maps it to
 *   [clientMessageId];
 * - once it runs, a run the server maps to [clientMessageId] is this turn's, a run it maps elsewhere is not, and a run it has
 *   not mapped (a server too old to say) is this turn's unless it was already seen as another's.
 *
 * Single reader: only the turn's listener calls [claims] and [wasCancelledBy], in socket order.
 */
internal class OwnTurn(private val request: String, val clientMessageId: String) {
    private val foreign = mutableSetOf<String>()
    private var acknowledged = false

    /** This turn's run, once the server named it. */
    @Volatile var runId: String? = null
        private set

    /** Whether this turn's input left the queue (or never entered it) and is the conversation's running turn. */
    @Volatile var started = false
        private set

    /** This input's queue item id while it waits in the queue, so giving up can take it out. */
    @Volatile var queueItem: String? = null
        private set

    /** Whether [frame] is this turn's: its reply text or its end. Bookkeeping frames are read here and never claimed. */
    fun exclude(run: String?) { if (run != null) foreign += run }

    fun claims(frame: AppServerInboundFrame): Boolean = when (frame) {
        is AppServerInboundFrame.InputAccepted -> { acknowledge(frame); false }
        is AppServerInboundFrame.UpdateQueue -> { dequeue(frame); false }
        is AppServerInboundFrame.UpdateLoopStatus -> { bind(frame); false }
        is AppServerInboundFrame.StreamDelta -> owns(runOf(frame.delta))
        is AppServerInboundFrame.TurnFinished -> owns(frame.runId?.takeIf(String::isNotBlank))
        else -> false
    }

    /** Whether [frame] says the server dropped this turn's input from the queue without running it. */
    fun wasCancelledBy(frame: AppServerInboundFrame): Boolean =
        frame is AppServerInboundFrame.UpdateQueue &&
            frame.removed.any { it.clientMessageId == clientMessageId && it.disposition == CANCELLED }

    private fun acknowledge(frame: AppServerInboundFrame.InputAccepted) {
        if (frame.requestId != request || acknowledged) return
        acknowledged = true
        if (frame.accepted && !frame.queued) started = true
    }

    private fun dequeue(frame: AppServerInboundFrame.UpdateQueue) {
        frame.items.firstOrNull { it.clientMessageId == clientMessageId }?.let { queueItem = it.id }
        if (frame.removed.any { it.clientMessageId == clientMessageId && it.disposition == DEQUEUED }) {
            started = true
            queueItem = null
        }
    }

    private fun bind(frame: AppServerInboundFrame.UpdateLoopStatus) {
        for ((run, ids) in frame.loopStatus.clientMessageIdsByRunId) {
            if (run.isBlank()) continue
            if (clientMessageId in ids) {
                // A run that consumed this input is this turn running, whichever of the queue's frames comes first.
                runId = run
                started = true
                queueItem = null
            } else {
                foreign += run
            }
        }
    }

    private fun owns(run: String?): Boolean {
        if (!started) {
            run?.let(foreign::add)
            return false
        }
        val mine = runId
        return when {
            run == null -> true
            mine != null -> run == mine
            run in foreign -> false
            else -> { runId = run; true }
        }
    }

    private fun runOf(delta: JsonElement): String? =
        ((delta as? JsonObject)?.get(RUN_ID) as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)

    private companion object {
        const val RUN_ID = "run_id"
        const val DEQUEUED = "dequeued"
        const val CANCELLED = "cancelled"
    }
}
