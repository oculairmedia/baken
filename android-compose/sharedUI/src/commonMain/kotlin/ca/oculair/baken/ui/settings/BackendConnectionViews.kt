package ca.oculair.baken.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import ca.oculair.baken.data.model.BackendConnectionStatus
import ca.oculair.baken.ui.components.foundation.LettaChip
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.ui.theme.tokens.LettaStatusTone
import ca.oculair.baken.ui.components.foundation.LettaStatusLabel

internal object BackendConnectionTags {
    const val STATUS = "backend-connection-status"
    const val NOTICE = "backend-connection-notice"
}

/** The status line's words. */
internal val BackendConnectionStatus.label: String
    get() = when (this) {
        BackendConnectionStatus.Unconfigured -> "Not configured"
        BackendConnectionStatus.Connecting -> "Connecting"
        is BackendConnectionStatus.Connected -> "Connected via $transport"
        is BackendConnectionStatus.Failed -> "Connection failed"
    }

/** What to do next, for a page that has no conversation to show yet. */
private fun BackendConnectionStatus.hint(): String = when (this) {
    is BackendConnectionStatus.Connected -> "Pick an agent to start a conversation."
    BackendConnectionStatus.Connecting -> "Connecting to the App Server…"
    is BackendConnectionStatus.Failed -> "Could not reach the App Server. Check the backend settings."
    BackendConnectionStatus.Unconfigured -> "Configure a backend before starting a conversation."
}

private val BackendConnectionStatus.tone: LettaStatusTone
    get() = when (this) {
        BackendConnectionStatus.Unconfigured -> LettaStatusTone.Idle
        BackendConnectionStatus.Connecting -> LettaStatusTone.Running
        is BackendConnectionStatus.Connected -> LettaStatusTone.Success
        is BackendConnectionStatus.Failed -> LettaStatusTone.Error
    }

/** The connection's [label] after a dot in its status tone. */
@Composable
fun BackendConnectionStatusRow(status: BackendConnectionStatus, modifier: Modifier = Modifier) {
    LettaStatusLabel(text = status.label, tone = status.tone, modifier = modifier.testTag(BackendConnectionTags.STATUS))
}

/** Where the notice's buttons go; a null action leaves its button out. [onRetry] reconnects. */
data class BackendConnectionNoticeActions(
    val onOpenSettings: (() -> Unit)? = null,
    val onShowAgents: (() -> Unit)? = null,
    val onRetry: (() -> Unit)? = null,
)

/**
 * What a page shows before a conversation opens: the connection, what to do
 * next, the last [error], and the way to the settings or the agent list.
 */
@Composable
internal fun BackendConnectionNotice(
    status: BackendConnectionStatus,
    error: String?,
    actions: BackendConnectionNoticeActions,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.widthIn(max = LettaDimens.Pane.noticeMaxWidth)
            .padding(LettaDimens.Space.xl).testTag(BackendConnectionTags.NOTICE),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm),
    ) {
        BackendConnectionStatusRow(status)
        Text(status.hint(), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(LettaDimens.Space.sm)) {
            actions.onRetry?.let { LettaChip("Retry", onClick = it) }
            actions.onShowAgents?.let { LettaChip("Agents", onClick = it) }
            actions.onOpenSettings?.let { LettaChip("Open settings", onClick = it) }
        }
    }
}

