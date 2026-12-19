package ca.oculair.baken.data.chat.send

import ca.oculair.baken.util.attr
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.util.Telemetry

/** Local ownership retirement under the coordinator mutex, before releasing its pending queue.
 * Lock order remains lifecycle mutex -> registry index -> identity. No scope or copied index.
 */
internal class TurnSettlementOwnership(
    private val registry: ConversationTurnRegistry,
    private val queuedSends: ChatSendQueue,
) {
    fun retainSettledOtid(otid: QueuedSendId) = registry.retainSettledOtid(otid)

    /** The existing stale-terminal fallback must not be used for a live terminal. */
    fun staleConversation(owner: ConversationTurnState?): ConversationId? =
        ((owner ?: registry.fallbackState())?.conversationId ?: registry.lastActiveConversationId)?.let(::ConversationId)

    /**
     * Clears ONE conversation's turn state. Callers must pass the entry they own —
     * the old unkeyed version wiped every conversation's identity, which is how
     * conversation A's terminal froze conversation B's in-flight send.
     */
    fun clear(state: ConversationTurnState, reason: String) {
        // SENSING (letta-mobile-or40x): an entry dropped before its terminal.
        if (state.isTracking && !state.reachedTerminal) {
            Telemetry.event(
                "AdminChatVM", "ws.turnState.clearedBeforeTerminal",
                "conversationId" attr state.conversationId,
                "reason" attr reason,
                "turnId" attr (state.turnId ?: ""),
                "runId" attr (state.runId ?: ""),
                "otid" attr (state.otid ?: ""),
            )
        }
        state.ownRun.end()
        state.retainSettledRun()
        state.otid?.let { retainSettledOtid(QueuedSendId(it)) }
        state.otid = null
        state.inFlightSend?.let { queuedSends.clearQueuedOnServer(it.conversationId) }
        state.inFlightSend = null
        state.identity.clear()
        state.localConversationId = null
        state.serverConversationId = null
        state.turnId = null
        state.runId = null
        state.resetDeliveryEvidence()
    }
}
