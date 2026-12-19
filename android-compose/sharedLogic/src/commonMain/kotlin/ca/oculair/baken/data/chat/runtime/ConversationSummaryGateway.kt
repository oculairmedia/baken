package ca.oculair.baken.data.chat.runtime

import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import kotlin.jvm.JvmInline

/** Optional transport capability for persisting a generated conversation title. */
interface ConversationSummaryGateway {
    suspend fun setConversationSummary(update: ConversationSummaryUpdate): Conversation
}

data class ConversationSummaryUpdate(
    val conversationId: ConversationId,
    val summary: ConversationSummary,
)

@JvmInline
value class ConversationSummary(val value: String)
