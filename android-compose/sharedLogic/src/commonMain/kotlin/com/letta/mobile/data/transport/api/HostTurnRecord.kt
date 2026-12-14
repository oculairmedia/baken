package com.letta.mobile.data.transport.api

/** Where the host's record has one turn: running, ended (and how), or no longer watched. */
enum class HostTurnState {
    /** The host runs the turn. */
    Open,

    /** The turn ended normally. */
    Finished,

    /** The turn was cancelled. */
    Cancelled,

    /** The turn ended in a failure. */
    Failed,

    /** The host stopped watching the turn (it restarted or lost it): not the turn's end. */
    Unobserved,
}

/**
 * The host's record of one turn of [conversationId], keyed by the journal's turn id ([logicalRunId]), with the exact
 * [serverRunId] an abort names. A viewer learns this from the host's journal or, without a live feed, the host's
 * exact running-turn replay when the viewer joins mid-turn.
 */
data class HostTurnRecord(
    /** The conversation's agent. */
    val agentId: com.letta.mobile.data.model.AgentId,
    /** The conversation, by the id this client views it by. */
    val conversationId: com.letta.mobile.data.model.ConversationId,
    /**
     * The journal's turn id: the client message id of the prompt that opened the turn, which is the sending client's logical
     * run for it, else a host-minted `turn-<uuid>`. A server run id can recur after a host restart; this never names two turns.
     */
    val logicalRunId: com.letta.mobile.runtime.RunId,
    /** The turn's newest server run: the run an abort of this turn names. */
    val serverRunId: com.letta.mobile.runtime.RunId,
    /** Where the host's record has the turn. */
    val state: HostTurnState,
)
