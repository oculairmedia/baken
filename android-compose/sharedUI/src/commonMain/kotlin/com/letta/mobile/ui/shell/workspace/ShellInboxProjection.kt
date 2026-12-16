package com.letta.mobile.ui.shell.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.letta.mobile.data.chat.conversations.ConversationLaneSession
import com.letta.mobile.data.chat.conversations.ConversationReadCursors
import com.letta.mobile.data.chat.conversations.InboxConversationProjection
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.model.UiMessage
import kotlinx.coroutines.launch

/** Updates the focused agent's inbox badge through the shared timeline path on every host. */
@Composable
internal fun rememberInboxNavigation(state: LettaShellWorkspaceState, session: ConversationLaneSession?): LettaShellWorkspaceState {
    val panel = state.navigation.panel
    val inbox = panel.conversations.firstOrNull { it.isInbox } ?: return state
    val agent = panel.agent.agentId?.let(::AgentId) ?: return state
    session ?: return state
    return key(session.backend, session.generation, inbox.id, agent) {
        observeInboxNavigation(state, session, agent)
    }
}

@Composable
private fun observeInboxNavigation(
    state: LettaShellWorkspaceState,
    session: ConversationLaneSession,
    agent: AgentId,
): LettaShellWorkspaceState {
    val panel = state.navigation.panel
    val inbox = panel.conversations.first { it.isInbox }
    val conversation = ConversationId(inbox.id)
    val reads = remember { ConversationReadCursors(session.settings, session.backend) }
    val messages by produceState<List<UiMessage>>(emptyList()) {
        val projection = InboxConversationProjection(session, conversation, agent, this)
        try {
            launch { projection.messages.collect { value = it } }
            projection.refreshWhileActive(this)
        } finally {
            projection.close()
        }
    }
    var unread by remember { mutableIntStateOf(inbox.unreadCount) }
    LaunchedEffect(reads, conversation, messages, inbox.selected) {
        if (inbox.selected) reads.markRead(conversation, messages)
        unread = reads.unread(conversation, messages)
    }
    val rows = panel.conversations.map { if (it.id == inbox.id) it.copy(unreadCount = unread) else it }
    return state.copy(navigation = state.navigation.copy(panel = panel.copy(conversations = rows)))
}
