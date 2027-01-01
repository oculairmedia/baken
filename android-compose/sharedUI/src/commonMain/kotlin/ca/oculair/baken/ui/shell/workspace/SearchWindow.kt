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
import ca.oculair.baken.ui.shell.header.SearchWindow
import ca.oculair.baken.ui.shell.header.MessageOpen
import ca.oculair.baken.data.shell.FocusAvailability
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.ui.chat.render.ConversationState
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources

import kotlinx.coroutines.launch

internal val LocalSearchWindow = compositionLocalOf<SearchWindow?> { null }

/** The sharedLogic navigator cannot own Compose state; only mounted windows register UI-thread recipients. */
private val recipients = mutableMapOf<ShellWorkspaceState, SearchWindow>()

internal fun registerWindow(state: ShellWorkspaceState, window: SearchWindow): () -> Unit {
    recipients[state] = window
    return {
        if (recipients[state] === window) {
            recipients.remove(state)
            window.failed()
        }
    }
}

/** Scope search navigation to the window owning this navigator. */
@Composable
fun bindWindowSearch(sources: UnifiedSearchSources, navigator: ShellWorkspaceNavigator): UnifiedSearchSources {
    val state = navigator.state
    val window = remember(state) { SearchWindow() }
    DisposableEffect(state) {
        onDispose(registerWindow(state, window))
    }
    val request = window.request
    LaunchedEffect(request, state.focusRevision, state.sourceGeneration, state.conversationAvailability) {
        window.expireInvalid()
    }
    return sources.also { it.window = window }
}

internal fun SearchWindow.open(navigator: ShellWorkspaceNavigator, hit: UnifiedSearchHit) {
    request = null
    navigator.openConversation(ConversationId(hit.id))
    val identity = hit.messageIdentity ?: return
    val state = navigator.state
    if (state.currentFocus.conversationId?.value != hit.id) return
    val token = state.requestToken()
    request = MessageOpen(hit.id, identity) {
        state.accepts(token) && state.conversationAvailability != FocusAvailability.Unavailable
    }
}

internal fun ShellWorkspaceNavigator.openMessage(hit: UnifiedSearchHit) {
    recipients[state]?.open(this, hit) ?: openConversation(ConversationId(hit.id))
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
