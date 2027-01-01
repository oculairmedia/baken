package ca.oculair.baken.ui.shell.workspace.lookup

import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellChatPort
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.timeline.TimelineTransportHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

internal enum class ChatLookup { Loading, Opened, Missing, Failed }

internal suspend fun resolveExactChat(
    workspace: ShellWorkspaceState,
    port: ShellChatPort,
    read: suspend (ConversationId) -> Conversation,
): ChatLookup {
    val token = workspace.requestToken()
    val id = workspace.selectedConversationId ?: return ChatLookup.Failed
    val row = try {
        withTimeoutOrNull(15.seconds) { read(id) } ?: return ChatLookup.Failed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return failure.lookupFailure()
    }
    if (row.id != id || !workspace.completeFocus(token, id, row.agentId)) return ChatLookup.Failed
    port.selectConversation(id)
    return ChatLookup.Opened
}

private fun Exception.lookupFailure(): ChatLookup {
    val missing = (this as? TimelineTransportHttpException)?.code == 404 || message.orEmpty().contains("not found", ignoreCase = true)
    return if (missing) ChatLookup.Missing else ChatLookup.Failed
}

/** Web's selected-row read already fetched the record. Complete its matching exact route without a second RPC. */
internal fun completeListedFocus(workspace: ShellWorkspaceState, selected: ConversationId?, rows: List<Conversation>) {
    val focus = workspace.currentFocus
    val id = focus.conversationId ?: return
    if (focus.agentId != null || selected != id) return
    val row = rows.singleOrNull { it.id == id } ?: return
    workspace.completeFocus(workspace.requestToken(), id, row.agentId)
}
