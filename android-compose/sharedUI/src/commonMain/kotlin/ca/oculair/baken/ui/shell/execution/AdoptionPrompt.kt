package ca.oculair.baken.ui.shell.execution

import ca.oculair.baken.sharedui.resources.shell_execution_add
import ca.oculair.baken.sharedui.resources.shell_execution_confirm
import ca.oculair.baken.sharedui.resources.Res
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import ca.oculair.baken.ui.scroll.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.node.control.AgentAdoption
import ca.oculair.baken.ui.host.LettaConfirmPane
import ca.oculair.baken.ui.host.LettaConfirmRequest
import ca.oculair.baken.ui.host.LettaConfirmTags
import ca.oculair.baken.ui.theme.LettaDimens
import kotlinx.coroutines.launch

/** A host-scoped confirmation: replacing the picker or the offered holder discards consent. */
@Composable
internal fun AdoptionPrompt(action: AgentAdoption, agent: AgentId, close: (() -> Unit)?, modifier: Modifier): Boolean {
    val scope = rememberCoroutineScope()
    var failed by remember(action) { mutableStateOf(false) }
    var submitting by remember(action) { mutableStateOf(false) }
    val host = action.offered.collectAsState().value
    if (host == null && !submitting) return false
    var confirming by remember(action, host) { mutableStateOf(false) }
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(LettaDimens.Space.lg),
        verticalArrangement = Arrangement.spacedBy(LettaDimens.Space.md),
    ) {
        Header(close)
        Text(stringResource(Res.string.shell_execution_add))
        if (failed) Text("Could not confirm adoption. Check the agent and your host connection before trying again.")
        FilledTonalButton(
            onClick = { confirming = true }, enabled = !submitting,
            modifier = Modifier.testTag("execution-adopt"),
        ) { Text(if (submitting) "Adding agent..." else "Add this agent") }
    }
    if (confirming && host != null) {
        LettaConfirmPane(
            request = LettaConfirmRequest(
                title = stringResource(Res.string.shell_execution_confirm),
                message = "${agent.value} will be managed by host ${host.hex.take(8)}. Its state will replicate to storage devices. " +
                    "This remains in effect even if you never move the agent.",
                confirmLabel = "Add this agent",
                tags = LettaConfirmTags(confirm = "execution-adopt-confirm", dismiss = "execution-adopt-cancel"),
            ),
            onConfirm = {
                confirming = false
                submitting = true
                scope.launch {
                    failed = action.confirm(host).isFailure
                    submitting = false
                }
            },
            onDismiss = { confirming = false },
        )
    }
    return true
}
