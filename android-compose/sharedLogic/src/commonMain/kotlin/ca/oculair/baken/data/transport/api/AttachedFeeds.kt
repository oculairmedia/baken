package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.transport.ConversationRouteKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** The session tap carries its scoped feed selection; turn observation stays on the original tap. */
internal class AttachedFeeds(
    private val primary: IChannelTransport,
    internal val events: RuntimeTurnEventSource,
    private val beforeAuthorityUpdate: () -> Unit = {},
) : RuntimeTurnEventSource by events {
    private val routes = MutableStateFlow<Map<ConversationRouteKey, IChannelTransport>>(emptyMap())

    fun feedTransport(key: ConversationRouteKey): Flow<IChannelTransport> =
        routes.map { it[key] ?: primary }

    private val lock = SynchronizedObject()
    private val generations = mutableMapOf<ConversationRouteKey, String>()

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
        synchronized(lock) { generations[key] = instance }
        val detach = attached.activeTurnEvents?.observeHostTurns { record ->
            accept(key, instance, record, stop)
        }
        try {
            synchronized(lock) {
                if (generations[key] == instance) routes.update { it + (key to attached) }
            }
            use()
        } finally {
            retire(key, instance)
            detach?.invoke()
        }
    }

    private fun accept(key: ConversationRouteKey, instance: String, record: HostTurnRecord, stop: suspend (HostTurnRecord) -> Boolean) {
        synchronized(lock) {
            if (record.agentId to record.conversationId != key || generations[key] != instance) return
            beforeAuthorityUpdate()
            val token = instance + record.logicalRunId.value
            val owner = Authority(record) { synchronized(lock) { generations[key] == instance } && stop(record) }
            authority.update { if (record.state == HostTurnState.Open) it + (token to owner) else it - token }
            events.reportHostTurns(listOf(record.retoken(token)))
        }
    }

    private fun retire(key: ConversationRouteKey, instance: String) = synchronized(lock) {
        if (generations[key] == instance) {
            generations.remove(key)
            routes.update { it - key }
        }
        val retired = authority.value.filterKeys { it.startsWith(instance) }
        authority.update { it - retired.keys }
        events.reportHostTurns(retired.map { (token, owner) ->
            owner.record.retoken(token).copy(state = HostTurnState.Unobserved)
        })
    }

    private fun HostTurnRecord.retoken(token: String): HostTurnRecord {
        val run = ca.oculair.baken.runtime.RunId(token)
        return copy(logicalRunId = run, serverRunId = run)
    }
}
