package ca.oculair.baken.data.chat.conversations

import ca.oculair.baken.data.chat.runtime.ChatGateway
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.conversationLookupError
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import ca.oculair.baken.util.runCatchingCancellable
import io.ktor.http.HttpStatusCode

/** Capture the workspace request before launching, then rebind to the token issued by completion. */
class UnlistedConversationLookup(
    private val source: ChatGateway,
    private val owner: ShellWorkspaceState?,
    private val sameSource: () -> Boolean,
    private val stillCurrent: () -> Boolean,
) {
    private val request = owner?.requestToken()

    private fun current() = sameSource() && stillCurrent()

    /** A stale lookup may neither publish a row nor report failure to a different owner. */
    suspend fun resolve(
        target: ConversationId,
        report: (String) -> Unit,
        publish: suspend (Conversation, () -> Boolean) -> Unit,
    ) {
        if (!current()) return
        val resolved = runCatchingCancellable { source.getConversation(target.value) }.getOrElse { error ->
            if (current()) reportFailure(error, report)
            return
        }
        if (!current() || !complete(target, resolved)) return
        val valid = reboundCheck()
        if (valid()) publish(resolved, valid)
    }

    private fun reboundCheck(): () -> Boolean {
        val workspace = owner ?: return ::current
        val rebound = workspace.requestToken()
        return { sameSource() && workspace.accepts(rebound) }
    }

    private fun complete(target: ConversationId, resolved: Conversation): Boolean {
        if (resolved.id != target || resolved.agentId.value.isBlank()) return false
        if (owner == null) return true
        return request != null && owner.completeFocus(request, resolved.id, resolved.agentId)
    }

    private fun reportFailure(error: Throwable, report: (String) -> Unit) {
        val missing = error is TimelineTransportHttpException && error.code == HttpStatusCode.NotFound.value
        val message = owner.conversationLookupError(request, missing) ?: return
        if (stillCurrent()) report(message)
    }
}
