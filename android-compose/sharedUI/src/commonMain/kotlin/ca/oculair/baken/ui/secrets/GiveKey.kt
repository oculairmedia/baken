package ca.oculair.baken.ui.secrets

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.secrets.request.SecretRequestRecord
import ca.oculair.baken.data.secrets.request.VaultFieldName
import ca.oculair.baken.data.secrets.wire.SecretRequestRouteWire
import ca.oculair.baken.data.serialization.LettaJson
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.sharedui.resources.Res
import ca.oculair.baken.sharedui.resources.secret_choose_agent
import ca.oculair.baken.sharedui.resources.secret_give
import ca.oculair.baken.sharedui.resources.secret_give_cancel
import ca.oculair.baken.sharedui.resources.secret_give_failure
import ca.oculair.baken.sharedui.resources.secret_give_name
import ca.oculair.baken.sharedui.resources.secret_request_open
import ca.oculair.baken.ui.theme.LettaDimens
import ca.oculair.baken.util.runCatchingCancellable
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.compose.resources.stringResource

/** The same session that owns the form, never a separately resolved transport. */
internal val LocalGiveChannel = compositionLocalOf<IChannelTransport?> { null }

/** Agent ids and display names in the shell's current roster. */
internal val LocalGiveAgents = compositionLocalOf<List<Pair<String, String>>> { emptyList() }

/** Collect metadata only. The value always goes through the guarded request form. */
@Composable
internal fun giveKeyAction(): (() -> Unit)? {
    val host = LocalSecretRequestHost.current ?: return null
    val channel = LocalGiveChannel.current ?: return null
    val agents = LocalGiveAgents.current
    if (SecretRequestRouteWire.CAPABILITY !in channel.hostCapabilities || agents.isEmpty()) return null
    var open by remember(host) { mutableStateOf(false) }
    var request by remember(host) { mutableStateOf<SecretRequestRecord?>(null) }
    if (open) GiveMetadata(channel, agents, { open = false }) { request = it; open = false }
    request?.let { SecretRequestFormPane(it, host) { request = null } }
    return { open = true }
}

@Composable
private fun GiveMetadata(
    channel: IChannelTransport,
    agents: List<Pair<String, String>>,
    close: () -> Unit,
    ready: (SecretRequestRecord) -> Unit,
) {
    var agent by remember(channel) { mutableStateOf("") }
    var name by remember(channel) { mutableStateOf("") }
    var sending by remember(channel) { mutableStateOf(false) }
    var failed by remember(channel) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val selected = agents.firstOrNull { it.first == agent }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(Res.string.secret_give)) },
        text = {
            Column(Modifier.heightIn(max = LettaDimens.Pane.formBodyMaxHeight).verticalScroll(rememberScrollState())) {
                if (selected == null) {
                    Text(stringResource(Res.string.secret_choose_agent))
                    agents.forEach { (id, label) -> TextButton(onClick = { agent = id }) { Text("$label ($id)") } }
                } else {
                    TextButton(onClick = { agent = "" }, enabled = !sending) { Text("${selected.second} ($agent)") }
                    OutlinedTextField(name, { name = it }, singleLine = true, enabled = !sending,
                        label = { Text(stringResource(Res.string.secret_give_name)) })
                }
                if (failed) Text(stringResource(Res.string.secret_give_failure))
            }
        },
        confirmButton = {
            TextButton(enabled = !sending && selected != null && VaultFieldName(name).isWellFormed, onClick = {
                sending = true
                scope.launch {
                    prepare(channel, agent, name)?.let(ready) ?: run { failed = true }
                    sending = false
                }
            }) { Text(stringResource(Res.string.secret_request_open)) }
        },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(Res.string.secret_give_cancel)) } },
    )
}

private suspend fun prepare(channel: IChannelTransport, agent: String, name: String): SecretRequestRecord? {
    val body = buildJsonObject { put("agentId", agent); put(SecretRequestRouteWire.FIELD_NAME, name) }
    return runCatchingCancellable {
        val reply = channel.adminRpc("secret.request.give", "", body.toString())
        if (!reply.success) return@runCatchingCancellable null
        LettaJson.wire.decodeFromJsonElement(SecretRequestRecord.serializer(), reply.result ?: return@runCatchingCancellable null)
    }.getOrNull()?.takeIf { it.details.requestingAgent.value == agent && it.details.target.field.value == name }
}
