package ca.oculair.baken.ui.chat.surface.timeline

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import ca.oculair.baken.data.chat.projection.ChatRenderItem
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.timeline.CanonicalTimelinePresentation
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.pending_dismiss_rejected
import ca.oculair.baken.sharedui.resources.pending_retry_rejected
import ca.oculair.baken.sharedui.resources.pending_retry_unconfirmed
import ca.oculair.baken.sharedui.resources.rows_dismiss
import ca.oculair.baken.sharedui.resources.run_error_action_retry
import ca.oculair.baken.ui.chat.HostQueueActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** A client that sends at once refuses while it cannot tell whether the host already has the prompt. */
@Composable
private fun retryRejectedText(presentation: CanonicalTimelinePresentation): String = stringResource(
    if (presentation.retriesInPlace) Res.string.pending_retry_unconfirmed else Res.string.pending_retry_rejected,
)

/** The same failed-prompt controls for the full timeline and docked overlay. */
@Composable
internal fun PendingPromptActions(item: ChatRenderItem, presentation: CanonicalTimelinePresentation) {
    // Retry changes the row to Sending before its sender finishes. Keep the action's scope
    // mounted through that state change so hiding the buttons cannot cancel the send.
    val actions = rememberCoroutineScope()
    val message = (item as? ChatRenderItem.Single)?.message ?: return
    val identity = message.clientMessageId ?: return
    presentation.hostQueue?.let { HostQueueActions(it.queue, identity, it::sendNow, it::cancel) }
    var rejected by remember(identity) { mutableStateOf<String?>(null) }
    var busy by remember(identity) { mutableStateOf(false) }
    val retryRejected = retryRejectedText(presentation)
    val dismissRejected = stringResource(Res.string.pending_dismiss_rejected)
    if (!message.isSendFailed) return
    fun perform(message: String, action: suspend () -> Boolean) {
        busy = true
        rejected = null
        actions.launch {
            try {
                if (!action()) rejected = message
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                rejected = message
            } finally {
                busy = false
            }
        }
    }
    Column {
        Row {
            TextButton(enabled = !busy, onClick = { perform(retryRejected) { presentation.retry(MessageId(identity)) } }) {
                Text(stringResource(Res.string.run_error_action_retry))
            }
            TextButton(enabled = !busy, onClick = { perform(dismissRejected) { presentation.dismiss(MessageId(identity)) } }) {
                Text(stringResource(Res.string.rows_dismiss))
            }
        }
        rejected?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
}
