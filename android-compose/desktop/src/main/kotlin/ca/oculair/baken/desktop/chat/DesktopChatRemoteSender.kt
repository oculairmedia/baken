package ca.oculair.baken.desktop.chat

import ca.oculair.baken.data.chat.runtime.SendId
import ca.oculair.baken.data.model.MessageContentPart
import kotlinx.coroutines.CancellationException

/** How an attempt ended; the terminal the controller publishes for it must say the same. */
internal enum class RemoteSendOutcome { Completed, Failed, Cancelled }

internal data class RemoteSendAttempt(
    val loop: DesktopTimelineLoop,
    val text: String,
    val attachments: List<MessageContentPart.Image>,
    val conversationId: String?,
    val titleToPersist: String?,
    val localMessageId: LocalMessageId,
    val id: SendId,
) {
    fun turnIdentity() = ca.oculair.baken.data.presence.ActiveTurnIdentity(localMessageId.value, "runtime:${localMessageId.value}")

    var appended = false
    lateinit var accepted: () -> Unit
    var refusal: String? = null
}

/** Drive one attempt through its captured loop, not the currently selected chat. */
internal class DesktopChatRemoteSender(
    private val onSendFailed: (attempt: RemoteSendAttempt, errorMessage: String) -> Unit,
    private val persistConversationTitle: (conversationId: String, title: String) -> Unit,
    private val onAttemptCompleted: (attempt: RemoteSendAttempt, outcome: RemoteSendOutcome) -> Unit,
) {
    suspend fun runRemoteSendAttempt(attempt: RemoteSendAttempt) {
        var outcome = RemoteSendOutcome.Completed
        try {
            attempt.loop.send(
                DesktopTimelineSendRequest(
                    content = MessageBody(attempt.text),
                    attachments = attempt.attachments,
                    localMessageId = attempt.localMessageId,
                    onAppended = attempt.accepted,
                ),
            )
            attempt.accepted()
            val conversationId = attempt.conversationId
            val title = attempt.titleToPersist
            if (conversationId != null && title != null) {
                persistConversationTitle(conversationId, title)
            }
        } catch (cancelled: CancellationException) {
            outcome = RemoteSendOutcome.Cancelled
            throw cancelled
        } catch (t: Throwable) {
            outcome = RemoteSendOutcome.Failed
            onSendFailed(
                attempt,
                t.message ?: t::class.simpleName ?: "Send failed",
            )
        } finally {
            onAttemptCompleted(attempt, outcome)
        }
    }
}
