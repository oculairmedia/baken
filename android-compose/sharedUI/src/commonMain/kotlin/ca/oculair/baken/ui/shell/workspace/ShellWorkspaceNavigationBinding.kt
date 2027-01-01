package ca.oculair.baken.ui.shell.workspace

import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.agents.RecentAgents
import ca.oculair.baken.data.agents.RecentAgentsInput
import ca.oculair.baken.data.agents.RecentAgentsPolicy
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.util.TimelineOpenTrace
import ca.oculair.baken.data.repository.api.SubagentParentScope
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellRoute
import ca.oculair.baken.data.shell.ShellSettingsSection
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.ui.shell.header.UnifiedSearchHit
import ca.oculair.baken.ui.shell.header.UnifiedSearchKind
import ca.oculair.baken.ui.shell.navDrawerActions
import ca.oculair.baken.ui.shell.navDrawerState
import ca.oculair.baken.ui.shell.ShellDrawerConversations
import ca.oculair.baken.ui.shell.ShellDrawerLibrary
import ca.oculair.baken.ui.shell.conversations.ShellTimelineConversationList
import ca.oculair.baken.ui.shell.rail.ShellLibraryRailState
import ca.oculair.baken.ui.shell.rail.ShellRailFocus
import kotlin.time.Instant
/**
 * The workspace's navigation over the workspace and its roster [agents] as
 * (id, name): the full roster for the expanded library, ordered most recently used first by the
 * [conversations] list's activity. The collapsed rail applies its bounded cut at render time so
 * the focused agent's panel and expanded library keep the complete roster.
 */
fun ShellWorkspaceState.workspaceNavigation(
    agents: List<Pair<String, String>>,
    now: Instant,
    identities: Map<String, MascotIdentity> = emptyMap(),
    conversations: ShellTimelineConversationList? = null,
): ShellWorkspaceNavigation =
    workspaceNavigation(
        agents = agents,
        now = now,
        conversations = conversations?.drawer(currentFocus.agentId) ?: ShellDrawerConversations(),
        library = ShellDrawerLibrary(
            identities = identities,
            pinnedAgentIds = conversations?.pinnedAgentIds.orEmpty(),
            agentLastActiveAt = conversations?.state?.conversations?.let(RecentAgents::lastActiveAtFromConversations).orEmpty(),
        ),
    )

/**
 * [workspaceNavigation] over a host's own list of the focused agent's [conversations] (Android's
 * conversation repository), with its marks and its [library] (identities, Chat options, canvases) in the panel.
 */
fun ShellWorkspaceState.workspaceNavigation(
    agents: List<Pair<String, String>>,
    now: Instant,
    conversations: ShellDrawerConversations,
    library: ShellDrawerLibrary = ShellDrawerLibrary(),
): ShellWorkspaceNavigation {
    val ordered = recentFirst(agents, library, now)
    val drawer = navDrawerState(ordered, now, conversations, library)
    val identities = library.identities
    return ShellWorkspaceNavigation(
        rail = ShellLibraryRailState(
            agents = ordered,
            focus = ShellRailFocus(
                selectedAgentId = currentFocus.agentId?.value,
                identityByAgentId = identities,
                pinnedAgentIds = library.pinnedAgentIds,
            ),
            expanded = railExpanded,
            homeSelected = drawer.rail.homeSelected,
        ),
        panel = drawer.panel.copy(agent = drawer.panel.agent.copy(identity = drawer.panel.agent.agentId?.let(identities::get))),
        openConversation = openConversation(),
        page = page,
        canGoBack = navigationHistory.canGoBack,
        canGoForward = navigationHistory.canGoForward,
    )
}

/** The focused conversation as the parent of its background tasks, or null while none is open. */
private fun ShellWorkspaceState.openConversation(): SubagentParentScope? {
    val agent = currentFocus.agentId ?: return null
    val conversation = currentFocus.conversationId ?: return null
    return SubagentParentScope(agent.value, conversation.value)
}

/**
 * The whole roster in shared recents order ([RecentAgents.cut]) with a cap equal to its size:
 * pinned agents first, then the most recently active, then the rest in roster order. The UI keeps
 * this full order for the expanded library and applies its eight-entry cap only when collapsed.
 */
internal fun recentFirst(agents: List<Pair<String, String>>, library: ShellDrawerLibrary, now: Instant): List<Pair<String, String>> =
    RecentAgents.cut(
        RecentAgentsInput(directory = agents, lastActiveAt = library.agentLastActiveAt, pinnedAgentIds = library.pinnedAgentIds),
        now,
        RecentAgentsPolicy(window = RecentAgentsPolicy.EVERY_AGENT_WINDOW, maxAgents = agents.size, fillToCap = true),
    ).agents

/**
 * The workspace's navigation verbs: the drawer's, with the rail's "+" opening the New conversation
 * picker and a pick from the expanded rail (the library) closing it, as on the desktop.
 */
fun ShellWorkspaceNavigator.workspaceNavigationActions(
    conversations: ShellTimelineConversationList? = null,
): ShellWorkspaceNavigationActions {
    val drawer = navDrawerActions(afterNavigate = {})
    return ShellWorkspaceNavigationActions(
        rail = drawer.rail.copy(
            onAgentSelected = { agentId ->
                state.railExpanded = false
                drawer.rail.onAgentSelected(agentId)
            },
            onNewSession = { state.overlays.newConversation = true },
        ),
        panel = (conversations?.panelActions(drawer.panel) ?: drawer.panel).tracingOpens(),
        onRailDismiss = { state.railExpanded = false },
        onBack = { back() },
        onForward = { forward() },
    )
}

/**
 * Opens a unified-search pick, from the header search, the command palette or a quick-query bar
 * alike: a message opens its conversation, a canvas goes to [openCanvas], a destination hit
 * names a page through [destinationOf] (by default its shell route), and a settings hit opens
 * Settings on its group's anchor.
 */
fun ShellWorkspaceNavigator.openSearchHit(
    hit: UnifiedSearchHit,
    openCanvas: (CanvasId) -> Unit = {},
    destinationOf: (String) -> ShellDestination? = ShellRoute::decode,
) {
    when (hit.kind) {
        UnifiedSearchKind.Messages, UnifiedSearchKind.Conversations -> openChatHit(hit)
        UnifiedSearchKind.Agents -> openAgent(AgentId(hit.id))
        UnifiedSearchKind.Canvases -> openCanvas(CanvasId(hit.id))
        UnifiedSearchKind.Destinations -> destinationOf(hit.id)?.let { navigate(it) }
        UnifiedSearchKind.Settings -> settingsAnchorOf(hit.id)?.let { navigate(ShellDestination.Settings(it)) }
    }
}

private fun ShellWorkspaceNavigator.openChatHit(hit: UnifiedSearchHit) {
    val chat = ConversationId(hit.id)
    val agent = hit.agentId?.let(::AgentId)
    state.targetMessage(null)
    if (agent == null) openConversation(chat) else openConversation(chat, agent)
    if (state.currentFocus.conversationId == chat) state.targetMessage(hit.messageIdentity)
}

/** The Settings anchor of the group [id] names (a settings row renders the group's own name). */
internal fun settingsAnchorOf(id: String): ShellSettingsSection? =
    ShellSettingsSection.entries.firstOrNull { it.name == id && it != ShellSettingsSection.Pairing }

/**
 * A pick from the conversation list is where a conversation open begins, so it starts the open's
 * latency trace ([TimelineOpenTrace]) before the shell navigates. Other ways in (a link, a restore)
 * start theirs when the chat model binds.
 */
private fun ShellAgentPanelActions.tracingOpens() = copy(
    onConversationSelected = { id ->
        TimelineOpenTrace.requested(ConversationId(id))
        onConversationSelected(id)
    },
)
