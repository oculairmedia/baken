package ca.oculair.baken.data.timeline

import ca.oculair.baken.data.media.OriginalImage
import ca.oculair.baken.data.media.UiMediaAttachment
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.LettaMessage
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.model.MessageCreateRequest
import kotlinx.coroutines.flow.Flow

interface TimelineTransport {
    /**
     * The full-size picture [ref] names in [conversation], whose history row carries a small preview only. Null when the host
     * cannot send it: the caller then keeps showing the preview.
     */
    suspend fun originalImage(conversation: String, ref: OriginalImage): UiMediaAttachment? = null

    suspend fun sendConversationMessage(
        conversationId: ConversationId,
        request: MessageCreateRequest,
    ): Flow<LettaMessage>

    suspend fun streamConversation(conversationId: ConversationId): Flow<TimelineStreamFrame>

    suspend fun listConversationMessages(
        conversationId: ConversationId,
        limit: Int? = null,
        after: String? = null,
        order: String? = null,
    ): List<LettaMessage>

    /**
     * One page strictly older than [before], newest first. Null means this transport has no such
     * route; the page loader then refuses the request rather than falling back to a tail read,
     * which would silently re-serve the newest page as "older history".
     */
    suspend fun listConversationMessagesBefore(
        conversationId: ConversationId,
        limit: Int,
        before: String,
        order: String,
    ): List<LettaMessage>? = null

    suspend fun listConversationMessagePage(
        request: TimelineRemotePageRequest,
        progress: TimelinePageProgress? = null,
    ): TimelineRemotePageResult {
        return request.retrySmallerPages { window ->
            val page = TimelineRemotePageAdapter.load(window) { limit, before, after, order ->
                if (before != null) {
                    listConversationMessagesBefore(ConversationId(request.scope.conversationId), limit, before, order)
                        ?: throw TimelineRemotePageException.InvalidRequest(
                            "this transport does not implement before-continuation pages",
                        )
                } else {
                    listConversationMessages(ConversationId(request.scope.conversationId), limit, after, order)
                }
            }
            progress?.let { TimelineRemotePageProgressClassifier.classify(window, page, it) } ?: page
        }
    }

    suspend fun listAgentMessages(
        agentId: AgentId,
        limit: Int? = null,
        order: String? = null,
        conversationId: ConversationId? = null,
    ): List<LettaMessage>

    /**
     *  (P2b pointer diet): fetch the full body of a single
     * tool-return message whose `message.list` representation was projected
     * to a preview. Returns null when the transport never projects list
     * responses (plain HTTP) and therefore has nothing to hydrate.
     */
    suspend fun getToolReturn(
        conversationId: ConversationId,
        messageId: MessageId,
    ): LettaMessage? = null
}

class TimelineTransportHttpException(
    val code: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class TimelineNoActiveRunException(val conversationId: String) :
    Exception("No active runs for conversation $conversationId")

sealed interface TimelineStreamFrame {
    data object Heartbeat : TimelineStreamFrame
    data object Done : TimelineStreamFrame
    data class Message(val message: LettaMessage) : TimelineStreamFrame
    data class RawEvent(
        val event: String?,
        val data: String,
        val id: String?,
    ) : TimelineStreamFrame
}

/** A failed page has not advanced the cursor. Preserve both ownership and the byte cap. */
suspend fun TimelineRemotePageRequest.retrySmallerPages(
    read: suspend (TimelineRemotePageRequest) -> TimelineRemotePageResult,
): TimelineRemotePageResult {
    var window = this
    while (true) {
        try {
            return read(window)
        } catch (_: TimelineRemotePageException.BudgetExceeded) {
            val limit = window.budget.maxMetadataRows / 2
            if (limit == 0) throw TimelineRemotePageException.BudgetExceeded("Older messages are too large to load.")
            window = window.copy(budget = window.budget.copy(maxMetadataRows = limit))
        }
    }
}
