package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.CurrentFocusRequest
import ca.oculair.baken.data.shell.FocusAvailability
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources

import kotlinx.coroutines.launch

internal val LocalSearchWindow = compositionLocalOf<SearchWindow?> { null }

// Navigator extensions run outside composition. Register only mounted recipients on the UI thread.
private val recipients = mutableMapOf<ShellWorkspaceState, SearchWindow>()

@Composable
fun bindWindowSearch(sources: UnifiedSearchSources, navigator: ShellWorkspaceNavigator): UnifiedSearchSources {
    val state = navigator.state
    val window = remember(state) { SearchWindow(state) }
    DisposableEffect(state) {
        recipients[state] = window
        onDispose { if (recipients[state] === window) recipients.remove(state) }
    }
    val request = window.request
    LaunchedEffect(request, state.focusRevision, state.sourceGeneration, state.conversationAvailability) {
        window.expireInvalid()
    }
    return sources.also { it.window = window }
}

internal fun ShellWorkspaceNavigator.openMessage(hit: UnifiedSearchHit) {
    recipients[state]?.open(this, hit) ?: openConversation(ConversationId(hit.id))
}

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

@Composable
internal fun searchNotice(state: ConversationState, presentation: CanonicalTimelinePresentation): String? {
    val window = LocalSearchWindow.current ?: return presentation.missingTarget
    var missing by remember(presentation) { mutableStateOf<String?>(null) }
    val request = window.request
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(state, presentation, request) {
        when (state) {
            is ConversationState.Error -> window.failed()
            is ConversationState.Ready -> if (request?.chat == state.conversationId) {
                scope.launch { missing = window.consume(state.conversationId) { presentation.navigate(it) } }
            }
            else -> Unit
        }
    }
    return missing ?: presentation.missingTarget
}
