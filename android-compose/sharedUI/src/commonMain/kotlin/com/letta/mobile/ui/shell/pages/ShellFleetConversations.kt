package com.letta.mobile.ui.shell.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.letta.mobile.data.chat.runtime.ChatConversationSummary
import com.letta.mobile.data.home.HomePageController
import com.letta.mobile.data.shell.ShellDestination
import com.letta.mobile.data.shell.ShellWorkspaceNavigator
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageActions
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageInput
import com.letta.mobile.ui.shell.pages.conversations.ConversationsPageMapping
import com.letta.mobile.ui.shell.shellConversationsPage
import com.letta.mobile.ui.shell.sidebar.ShellAgentPanelActions
import kotlin.time.Clock

/** Reuse Home's bounded fleet snapshot; browsing never fetches each agent's chats. */
@Composable
internal fun ShellFleetConversations(home: HomePageController, navigator: ShellWorkspaceNavigator, modifier: Modifier) {
    val homeState by home.state.collectAsState()
    val recent = homeState.fleet.recent
    val state = remember(recent) {
        val summaries = recent.map {
            ChatConversationSummary(it.conversationId, it.title, it.agentName, it.updatedAtLabel, it.preview, agentId = it.agentId)
        }
        ConversationsPageMapping.state(ConversationsPageInput(conversations = summaries), Clock.System.now())
    }
    val actions = ConversationsPageActions(
        conversations = ShellAgentPanelActions(onConversationSelected = navigator::openFleetConversation),
        browseOnly = true,
    )
    shellConversationsPage(state, actions).Content(ShellDestination.Chat(), modifier)
}
