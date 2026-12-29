package ca.oculair.baken.ui.chat.surface

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.chat.branch.ConversationHolder
import ca.oculair.baken.data.chat.branch.HolderPrompt
import ca.oculair.baken.ui.chat.session.ChatActions

@Composable
internal fun rememberConversationHolder(session: ChatSurfaceSession, conversation: String?): ConversationHolder? {
    val agent = session.agentId?.takeIf { session.canSendStarterPrompts } ?: return null
    val id = conversation ?: return null
    val route = LocalChatHolder.current ?: return null
    return key(route, agent, id, session.port) {
        val scope = rememberCoroutineScope()
        remember { route.holder(AgentId(agent), ConversationId(id), scope) }
    }
}

@Composable
internal fun holderActions(session: ChatSurfaceSession, holder: ConversationHolder?): ChatActions {
    val actions = session.port.actions
    val binding = holder ?: return actions
    val state by binding.state.collectAsState()
    val prompt = state ?: return actions
    LaunchedEffect(binding, prompt.refusedDraft) {
        val draft = prompt.refusedDraft ?: return@LaunchedEffect
        if (session.composer.text.isEmpty()) actions.updateComposerText(draft)
    }
    Column {
        HolderOptions(prompt, binding)
        if (prompt.selected != null) {
            TextButton(
                enabled = !prompt.busy && session.composer.canSend && !session.uiState.isRunInFlight,
                onClick = { submitDraft(session, binding) },
            ) { Text("Send draft to verified holder") }
        }
    }
    return remember(session, binding) {
        object : ChatActions by actions {
            override fun send(appContext: String) = submitDraft(session, binding, appContext)
        }
    }
}

private fun submitDraft(session: ChatSurfaceSession, holder: ConversationHolder, appContext: String): Boolean {
    val draft = session.composer
    val actions = session.port.actions
    var accepted = false
    when {
        holder.state.value?.selected == null -> actions.reportComposerError("Choose the paired holder before sending.")
        draft.attachments.isNotEmpty() -> actions.reportComposerError("Only text can be sent from this attachment.")
        draft.canSend && !session.uiState.isRunInFlight -> holder.send(ca.oculair.baken.ui.chat.render.withAppContext(draft.text, appContext)) {
            accepted = true
            if (session.port.composer.value.text == draft.text) actions.updateComposerText("")
        }
    }
    return accepted
}

@Composable
private fun HolderOptions(prompt: HolderPrompt, holder: ConversationHolder) {
    if (prompt.error) Text("Could not verify delivery. Check the conversation before resending.")
    val endpoint = prompt.selected
    when {
        endpoint != null -> TextButton(enabled = !prompt.busy, onClick = holder::detach) {
            Text("Attached to ${endpoint.take(12)} for this chat. Detach")
        }
        prompt.busy -> Text("Verifying the paired device...")
        prompt.endpoints.isEmpty() -> Text("Pair both devices in this session to attach this chat. Your draft stays here.")
        else -> {
            Text("This agent runs elsewhere. Choose a paired device to verify. Nothing will be sent.")
            prompt.endpoints.forEach { id ->
                TextButton(onClick = { holder.select(id) }) { Text("Verify $id") }
            }
        }
    }
}
