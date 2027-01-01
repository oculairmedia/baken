package ca.oculair.baken.ui.shell.workspace.search

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.CurrentFocusRequest
import ca.oculair.baken.data.shell.FocusAvailability
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit

internal class MessageOpen(val token: CurrentFocusRequest, val chat: String, val identity: String)

internal class SearchWindow(private val state: ShellWorkspaceState) {
    var request by mutableStateOf<MessageOpen?>(null)
        private set

    fun open(navigator: ShellWorkspaceNavigator, hit: UnifiedSearchHit) {
        request = null
        navigator.openConversation(ConversationId(hit.id))
        val identity = hit.messageIdentity ?: return
        if (state.currentFocus.conversationId?.value == hit.id) request = MessageOpen(state.requestToken(), hit.id, identity)
    }

    fun expireInvalid() {
        val pending = request ?: return
        if (!state.accepts(pending.token) || state.conversationAvailability == FocusAvailability.Unavailable) request = null
    }

    suspend fun consume(chat: String, navigate: suspend (String) -> Boolean): String? {
        expireInvalid()
        val pending = request?.takeIf { it.chat == chat } ?: return null
        request = null
        return pending.identity.takeUnless { navigate(it) }
    }

    fun failed() { request = null }
}
