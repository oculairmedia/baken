package ca.oculair.baken.data.feed.channel

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.transport.api.IChannelTransport
import kotlinx.coroutines.flow.Flow

/** Optional scoped route for a chat already open when its verified holder changes. */
internal interface ConversationFeedRoute {
    fun feedTransport(agent: AgentId, conversation: ConversationId): Flow<IChannelTransport>
}
