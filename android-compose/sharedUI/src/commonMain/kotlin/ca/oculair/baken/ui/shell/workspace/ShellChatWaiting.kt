package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.ui.shell.workspace.lookup.ChatLookup
import ca.oculair.baken.ui.shell.workspace.lookup.resolveExactChat
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.repository.api.IConversationRepository
import ca.oculair.baken.data.shell.ShellChatPort
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.chat_lookup_list
import ca.oculair.baken.sharedui.resources.chat_lookup_failed
import ca.oculair.baken.sharedui.resources.chat_lookup_missing
import ca.oculair.baken.sharedui.resources.chat_lookup_retry
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.ui.settings.BackendConnectionNotice
import ca.oculair.baken.ui.settings.BackendConnectionNoticeActions
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.components.foundation.LettaSpinner

/** A conversation that has not opened: whether it is on its way, the connection, and why it failed. */
@Immutable
data class ShellChatWaiting(
    val connection: BackendConnectionStatus,
    val opening: Boolean = false,
    val error: String? = null,
)

/** The page in place of a conversation that has not opened: a spinner while it opens, else the connection notice. */
@Composable
fun ShellChatWaitingPage(waiting: ShellChatWaiting, actions: BackendConnectionNoticeActions, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (waiting.opening) {
            LettaSpinner(size = LettaDimens.Control.spinnerLg)
        } else {
            BackendConnectionNotice(
                status = waiting.connection,
                error = waiting.error ?: (waiting.connection as? BackendConnectionStatus.Failed)?.message,
                actions = actions,
            )
        }
    }
}

/** Resolve an exact route independently of the connection status; retry only this chat. */
@Composable
fun ShellChatLookup(workspace: ShellWorkspaceState, port: ShellChatPort, repository: IConversationRepository, modifier: Modifier) {
    var attempt by remember { mutableStateOf(0) }
    val result by produceState(ChatLookup.Loading, workspace.sourceGeneration, workspace.focusRevision, attempt) {
        value = ChatLookup.Loading
        value = resolveExactChat(workspace, port, repository::getConversation)
    }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when (result) {
            ChatLookup.Loading -> LettaSpinner(size = LettaDimens.Control.spinnerLg)
            ChatLookup.Opened -> Unit
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(if (result == ChatLookup.Missing) Res.string.chat_lookup_missing else Res.string.chat_lookup_failed))
                if (result == ChatLookup.Missing) {
                    TextButton(onClick = { workspace.navigate(ca.oculair.baken.data.shell.ShellDestination.Chat()) }) {
                        Text(stringResource(Res.string.chat_lookup_list))
                    }
                } else {
                    TextButton(onClick = { attempt++ }) { Text(stringResource(Res.string.chat_lookup_retry)) }
                }
            }
        }
    }
}
