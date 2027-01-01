package ca.oculair.baken.ui.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import ca.oculair.baken.sharedui.resources.Res
import kotlinx.coroutines.flow.Flow
import org.jetbrains.compose.resources.stringResource
import ca.oculair.baken.sharedui.resources.rows_host_waiting
import ca.oculair.baken.sharedui.resources.rows_host_resume
import ca.oculair.baken.sharedui.resources.rows_host_remove
import ca.oculair.baken.data.chat.send.ConversationSendQueue
import ca.oculair.baken.data.chat.send.QueuedSendId

/** Leave the prompt in the transcript while the remote host holds it. */
@Composable
internal fun HostQueueActions(
    queue: Flow<ConversationSendQueue>,
    key: String,
    onSendNow: (QueuedSendId) -> Unit,
    onRemove: (QueuedSendId) -> Unit,
) {
    val identity = QueuedSendId(key)
    val snapshot by queue.collectAsState(ConversationSendQueue())
    if (snapshot.positionOf(identity) == null) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(Res.string.rows_host_waiting), style = MaterialTheme.typography.bodySmall)
        if (snapshot.paused) {
            TextButton(onClick = { onSendNow(identity) }) { Text(stringResource(Res.string.rows_host_resume)) }
        }
        TextButton(onClick = { onRemove(identity) }) { Text(stringResource(Res.string.rows_host_remove)) }
    }
}
