package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.transport.ConversationRouteKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** The session tap carries its scoped feed selection; turn observation stays on the original tap. */
internal class AttachedFeeds(
    private val primary: IChannelTransport,
    private val events: RuntimeTurnEventSource,
) : RuntimeTurnEventSource by events {
    private val routes = MutableStateFlow<Map<ConversationRouteKey, IChannelTransport>>(emptyMap())

    fun feedTransport(key: ConversationRouteKey): Flow<IChannelTransport> =
        routes.map { it[key] ?: primary }

    private class Authority(val record: HostTurnRecord, val stop: suspend () -> Boolean)
    private val authority = MutableStateFlow<Map<String, Authority>>(emptyMap())

    override suspend fun abortExact(agent: ca.oculair.baken.data.model.AgentId,
        conversation: ca.oculair.baken.runtime.ConversationId, run: ca.oculair.baken.runtime.RunId): Boolean {
        if (!run.value.startsWith("attached:")) return events.abortExact(agent, conversation, run)
        val owner = authority.value[run.value] ?: return false
        return owner.record.agentId == agent && owner.record.conversationId.value == conversation.value && owner.stop()
    }

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    suspend fun whileAttached(
        key: ConversationRouteKey,
        attached: IChannelTransport,
        stop: suspend (HostTurnRecord) -> Boolean,
        use: suspend () -> Unit,
    ) {
        val instance = "attached:${kotlin.uuid.Uuid.random()}:"
        routes.update { it + (key to attached) }
        val detach = attached.activeTurnEvents?.observeHostTurns { record ->
            if (record.agentId to record.conversationId != key || routes.value[key] !== attached) return@observeHostTurns
            val token = instance + record.logicalRunId.value
            val owner = Authority(record) { routes.value[key] === attached && stop(record) }
            authority.update { if (record.state == HostTurnState.Open) it + (token to owner) else it - token }
            events.reportHostTurns(listOf(record.copy(logicalRunId = ca.oculair.baken.runtime.RunId(token),
                serverRunId = ca.oculair.baken.runtime.RunId(token))))
        }
        try {
            use()
        } finally {
            routes.update { if (it[key] === attached) it - key else it }
            detach?.invoke()
            authority.update { owners -> owners.filterKeys { !it.startsWith(instance) } }
        }
    }
}
