package ca.oculair.baken.ui.shell.pages

import ca.oculair.baken.ui.shell.pages.home.RecentPageEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.home.HomePageController
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageActions
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageInput
import ca.oculair.baken.ui.shell.pages.conversations.ConversationsPageMapping
import ca.oculair.baken.ui.shell.shellConversationsPage
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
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
    val owners = remember(recent) { recent.associate { it.conversationId to it.agentId } }
    val actions = ConversationsPageActions(
        conversations = ShellAgentPanelActions(onConversationSelected = { navigator.openFleetConversation(it, owners[it]) }),
        browseOnly = true,
        pageEnd = { RecentPageEnd(home, recent.size) },
    )
    shellConversationsPage(state, actions).Content(ShellDestination.Chat(), modifier)
}
