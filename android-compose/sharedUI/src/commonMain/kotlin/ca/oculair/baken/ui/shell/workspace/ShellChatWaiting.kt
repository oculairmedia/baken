package ca.oculair.baken.ui.shell.workspace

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
