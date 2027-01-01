package ca.oculair.baken.ui.shell.workspace.search

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import ca.oculair.baken.data.chat.runtime.ChatConversationSummary
import ca.oculair.baken.data.chat.runtime.toChatConversationSummaries
import ca.oculair.baken.data.search.MessageSearchSource
import ca.oculair.baken.ui.shell.header.CatalogMessages
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.search.host.hostSearch
import ca.oculair.baken.data.session.SessionRepositoryGraphProvider
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.transport.api.IChannelTransport
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.ui.shell.header.indexedNewestFirst
import ca.oculair.baken.ui.shell.workspace.fleetSearchSources

/** The connection owns query pages; catalog refreshes only update the local reader. */
@Composable
fun UnifiedSearchSources.connected(transport: IChannelTransport?): UnifiedSearchSources {
    val latest = rememberUpdatedState(conversations)
    val recent = messageSearch
    val source = remember(transport, recent) {
        if (recent != null) transport.hostSearch(recent) else transport?.hostSearch { indexedNewestFirst(latest.value) }
    }
    return copy(messageSearch = source)
}

/** Bind both Android search surfaces to the active session. */
@Composable
fun sessionFleet(
    agents: List<Agent>,
    fleet: List<Conversation>,
    workspace: ShellWorkspaceState,
    sessions: SessionRepositoryGraphProvider<*>,
): UnifiedSearchSources {
    val graph = sessions.currentGraph.collectAsState().value
    return fleetSearchSources(agents, fleet, workspace.focusedAgentId).connected(graph.channelTransport)
}

/** Browser catalog before the host adds its settings and preparation actions. */
fun connectedCatalog(
    transport: IChannelTransport,
    conversations: List<Conversation>,
    names: Map<String, String>,
): UnifiedSearchSources {
    val catalog = conversations.toChatConversationSummaries(names)
    return UnifiedSearchSources(conversations = catalog, messageSearch = BrowserMessages(transport, catalog))
}

private data class BrowserMessages(
    val transport: IChannelTransport,
    val catalog: List<ChatConversationSummary>,
) : CatalogMessages, MessageSearchSource by transport.hostSearch({ indexedNewestFirst(catalog) }) {
    @Composable
    override fun bind(conversations: List<ChatConversationSummary>): MessageSearchSource =
        checkNotNull(UnifiedSearchSources(conversations = conversations).connected(transport).messageSearch)
}
