package com.letta.mobile.data.session.graph

/**
 * Feeds [session] from [source]: this client's own turn stream, and the host's record of the turns it runs, which is how a
 * client that attaches mid-turn (or whose stream was lost) shows the turn as running and can stop it. Returns the action that
 * detaches both; detaching never stops a turn.
 */
fun bindSessionTurns(
    session: com.letta.mobile.data.presence.ActiveTurnSession,
    source: com.letta.mobile.data.transport.api.RuntimeTurnEventSource,
): () -> Unit {
    val stream = source.observeTurns { draft, logical, server ->
        val conversation = draft.conversationId ?: return@observeTurns
        val agent = draft.agentId ?: return@observeTurns
        session.onEvent(com.letta.mobile.data.presence.ActiveTurnRuntimeEvent(
            com.letta.mobile.data.model.ConversationId(conversation.value), agent, draft.payload, logical, server,
        ))
    }
    val host = source.observeHostTurns { record ->
        session.onHostTurn(record.conversationId, record.agentId, com.letta.mobile.data.presence.ActiveTurnHostReport(
            record.logicalRunId, record.serverRunId, record.state.endedAs(),
        ))
    }
    return {
        stream()
        host()
    }
}

/** Abort only the server run still bound to the captured logical turn in this session. */
suspend fun abortSessionTurn(
    session: com.letta.mobile.data.presence.ActiveTurnSession,
    source: com.letta.mobile.data.transport.api.RuntimeTurnEventSource,
    agent: com.letta.mobile.data.model.AgentId,
    conversation: com.letta.mobile.data.model.ConversationId,
    turn: com.letta.mobile.data.presence.ActiveTurnIdentity,
): Boolean {
    val server = session.serverRunId(conversation, turn) ?: return false
    return source.abortExact(agent, com.letta.mobile.runtime.ConversationId(conversation.value), com.letta.mobile.runtime.RunId(server))
}

/** How the owner closes a turn the host's record no longer shows running; null while it runs. */
private fun com.letta.mobile.data.transport.api.HostTurnState.endedAs(): com.letta.mobile.data.presence.ActiveTurnTerminalKind? =
    when (this) {
        com.letta.mobile.data.transport.api.HostTurnState.Open -> null
        com.letta.mobile.data.transport.api.HostTurnState.Finished -> com.letta.mobile.data.presence.ActiveTurnTerminalKind.Finished
        com.letta.mobile.data.transport.api.HostTurnState.Cancelled -> com.letta.mobile.data.presence.ActiveTurnTerminalKind.Cancelled
        com.letta.mobile.data.transport.api.HostTurnState.Failed -> com.letta.mobile.data.presence.ActiveTurnTerminalKind.Failed
        com.letta.mobile.data.transport.api.HostTurnState.Unobserved -> com.letta.mobile.data.presence.ActiveTurnTerminalKind.Detached
    }
