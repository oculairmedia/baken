package ca.oculair.baken.data.chat.send

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.WsTimelineEvent
import ca.oculair.baken.util.Telemetry

/** The turn/run a stop-reason or usage tail frame belongs to. */
internal data class TurnTail(val turnId: String?, val runId: String?)

/**
 * A stop/usage tail for a turn the coordinator already RETIRED (its TurnDone won
 * the race — e.g. the Iroh observer fallback claimed the terminal before the
 * engine's own settle flushed). It must still reach the timeline projection so
 * the run folds with its stop reason and usage, but it never touches live turn
 * state.
 */
internal fun forwardRetiredTurnTail(
    batcher: RuntimeEventBatcher,
    event: WsTimelineEvent,
    tail: TurnTail,
    conversationId: String?,
) {
    batcher.enqueue(event, conversationId)
    Telemetry.event(
        "AdminChatVM", "ws.event.retiredTurnTailForwarded",
        "eventType" attr (event::class.simpleName ?: ""),
        "turnId" attr (tail.turnId ?: ""),
        "runId" attr (tail.runId ?: ""),
        "conversationId" attr (conversationId ?: ""),
    )
}
