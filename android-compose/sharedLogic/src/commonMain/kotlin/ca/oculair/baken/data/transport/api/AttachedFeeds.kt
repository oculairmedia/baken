package ca.oculair.baken.data.transport.api

import ca.oculair.baken.data.transport.ConversationRouteKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** The session tap carries its scoped feed selection; turn observation stays on the original tap. */
internal class AttachedFeeds(
    private val primary: IChannelTransport,
    events: RuntimeTurnEventSource,
) : RuntimeTurnEventSource by events {
    private val routes = MutableStateFlow<Map<ConversationRouteKey, IChannelTransport>>(emptyMap())

    fun feedTransport(key: ConversationRouteKey): Flow<IChannelTransport> =
        routes.map { it[key] ?: primary }

    suspend fun whileAttached(
        key: ConversationRouteKey,
        attached: IChannelTransport,
        use: suspend () -> Unit,
    ) {
        routes.update { it + (key to attached) }
        try {
            use()
        } finally {
            routes.update { if (it[key] === attached) it - key else it }
        }
    }
}
