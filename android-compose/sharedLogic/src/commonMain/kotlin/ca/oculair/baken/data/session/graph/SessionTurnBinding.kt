package ca.oculair.baken.data.session.graph

/**
 * Feeds [session] from [source]: this client's own turn stream, and the host's record of the turns it runs, which is how a
 * client that attaches mid-turn (or whose stream was lost) shows the turn as running and can stop it. Returns the action that
 * detaches both; detaching never stops a turn.
 */
fun bindSessionTurns(
    session: ca.oculair.baken.data.presence.ActiveTurnSession,
    source: ca.oculair.baken.data.transport.api.RuntimeTurnEventSource,
): () -> Unit {
    val stream = source.observeTurns { draft, logical, server ->
        val conversation = draft.conversationId ?: return@observeTurns
        val agent = draft.agentId ?: return@observeTurns
        session.onEvent(ca.oculair.baken.data.presence.ActiveTurnRuntimeEvent(
            ca.oculair.baken.data.model.ConversationId(conversation.value), agent, draft.payload, logical, server,
        ))
    }
    val host = source.observeHostTurns { record ->
        session.onHostTurn(record.conversationId, record.agentId, ca.oculair.baken.data.presence.ActiveTurnHostReport(
            record.logicalRunId, record.serverRunId, record.state.endedAs(),
        ))
    }
    return {
        stream()
        host()
    }
}

/** Abort only the server run still bound to the captured logical turn in this session. */
internal suspend fun abortSessionTurn(
    session: ca.oculair.baken.data.presence.ActiveTurnSession,
    source: ca.oculair.baken.data.transport.api.RuntimeTurnEventSource,
    agent: ca.oculair.baken.data.model.AgentId,
    conversation: ca.oculair.baken.data.model.ConversationId,
    turn: ca.oculair.baken.data.presence.ActiveTurnIdentity,
): Boolean {
    val server = session.serverRunId(conversation, turn) ?: return false
    return source.abortExact(agent, ca.oculair.baken.runtime.ConversationId(conversation.value), ca.oculair.baken.runtime.RunId(server))
}

/** How the owner closes a turn the host's record no longer shows running; null while it runs. */
private fun ca.oculair.baken.data.transport.api.HostTurnState.endedAs(): ca.oculair.baken.data.presence.ActiveTurnTerminalKind? =
    when (this) {
        ca.oculair.baken.data.transport.api.HostTurnState.Open -> null
        ca.oculair.baken.data.transport.api.HostTurnState.Finished -> ca.oculair.baken.data.presence.ActiveTurnTerminalKind.Finished
        ca.oculair.baken.data.transport.api.HostTurnState.Cancelled -> ca.oculair.baken.data.presence.ActiveTurnTerminalKind.Cancelled
        ca.oculair.baken.data.transport.api.HostTurnState.Failed -> ca.oculair.baken.data.presence.ActiveTurnTerminalKind.Failed
        ca.oculair.baken.data.transport.api.HostTurnState.Unobserved -> ca.oculair.baken.data.presence.ActiveTurnTerminalKind.Detached
    }
