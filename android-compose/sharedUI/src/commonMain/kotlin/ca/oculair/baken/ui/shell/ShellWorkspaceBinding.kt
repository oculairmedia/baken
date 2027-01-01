package ca.oculair.baken.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.agents.RecentAgentsPolicy
import ca.oculair.baken.data.canvas.CanvasDocument
import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.Conversation
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.CurrentFocusSnapshot
import ca.oculair.baken.data.serialization.LettaJson
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import ca.oculair.baken.data.shell.ShellRoute
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.data.shell.lensSection
import ca.oculair.baken.data.shell.toShellDestination
import ca.oculair.baken.ui.shell.rail.ShellAgentRailActions
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
import ca.oculair.baken.ui.shell.sidebar.ShellChatOptionsState
import kotlin.time.Instant

/**
 * The shell's one [ShellWorkspaceState], kept across a saved-state round
 * trip as its page's canonical route and the rail's width (never the pairing secret or the tabs).
 */
@Composable
fun rememberShellWorkspaceState(initialPage: ShellDestination): ShellWorkspaceState =
    rememberSaveable(saver = ShellWorkspaceSaver) { ShellWorkspaceState(initialPage) }

/**
 * Saved as the rail's width mark, then the destination's route with the focus filled in
 * (`+home`, `-chat?agent=a&conversation=c`). The destination, not the bare page, carries the agent
 * and conversation the user is in, so a recreation (rotation, a fold) comes back to them rather
 * than to the roster's first agent.
 */
internal val ShellWorkspaceSaver = Saver<ShellWorkspaceState, String>(
    save = { state ->
        val snapshot = state.snapshotOrPending()
        if (snapshot != null) {
            SNAPSHOT_PREFIX + LettaJson.persisted.encodeToString(snapshot)
        } else {
            (if (state.railExpanded) RAIL_EXPANDED else RAIL_COLLAPSED) + state.route
        }
    },
    restore = { saved ->
        if (saved.startsWith(SNAPSHOT_PREFIX)) {
            val json = saved.removePrefix(SNAPSHOT_PREFIX)
            val snapshot = try {
                LettaJson.persisted.decodeFromString<CurrentFocusSnapshot>(json)
            } catch (_: Exception) { null }
            if (snapshot != null) {
                ShellWorkspaceState(ShellDestination.Home).apply {
                    holdPending(snapshot)
                }
            } else {
                ShellWorkspaceState(ShellDestination.Home)
            }
        } else {
            val page = ShellRoute.decode(saved.drop(1)) ?: ShellDestination.Home
            ShellWorkspaceState(page).apply { railExpanded = saved.startsWith(RAIL_EXPANDED) }
        }
    },
)

private const val SNAPSHOT_PREFIX = "@"

private const val RAIL_EXPANDED = "+"
private const val RAIL_COLLAPSED = "-"

/** Legacy host chat emission, retained while host bindings migrate to request tokens. */
data class ShellChatSelection(
    /** The session the chat runs over. Source binding is the host's responsibility. */
    val session: String,
    val conversation: ConversationId?,
    val agent: AgentId?,
    /** The host's reported conversations; this legacy emission does not prune workspace tabs. */
    val reported: Set<ConversationId>?,
)

/** Legacy chat emissions carry no request token and cannot change workspace selection. */
@Suppress("UNUSED_PARAMETER")
@Composable
fun SyncShellWorkspace(workspace: ShellWorkspaceState, selection: ShellChatSelection) = Unit

/**
 * The shared navigation drawer's input over the workspace and its roster [agents] as (id, name):
 * the focused agent heads the panel, the rest are on the rail. A focus the roster does not name yet
 * (no roster, or the connection failed) keeps its id with a blank name, so the panel heads nothing. With no activity signal to cut a
 * recents strip by, the whole roster shows, scrolling.
 */
private fun ShellWorkspaceState.navDrawerInput(
    agents: List<Pair<String, String>>,
    conversations: ShellDrawerConversations = ShellDrawerConversations(),
    library: ShellDrawerLibrary = ShellDrawerLibrary(),
): ShellNavDrawerInput {
    val focus = currentFocus
    val focusedIndex = agents.indexOfFirst { it.first == focus.agentId?.value }
    return ShellNavDrawerInput(
        agent = ShellPanelAgent(
            name = agents.getOrNull(focusedIndex)?.second.orEmpty(),
            orbIndex = focusedIndex.coerceAtLeast(0),
            agentId = focus.agentId?.value,
        ),
        agents = agents,
        recentAgentsPolicy = RecentAgentsPolicy(maxAgents = agents.size.coerceAtLeast(1), fillToCap = true),
        openConversationId = focus.conversationId?.value,
        conversations = conversations.conversations,
        archiveFilter = conversations.archiveFilter,
        pinnedConversationIds = conversations.pinnedIds,
        conversationParents = conversations.parentIds,
        settledConversationIds = conversations.settledIds,
        conversationMarkers = conversations.markers,
        chatOptions = library.chatOptions,
        canvases = library.canvases,
        archivedCanvasIds = library.archivedCanvasIds,
        pinnedAgentIds = library.pinnedAgentIds,
        agentLastActiveAt = library.agentLastActiveAt,
        identities = library.identities,
    )
}

/** The drawer's state for the workspace: Home, Settings and the open section draw selected. */
internal fun ShellWorkspaceState.navDrawerState(
    agents: List<Pair<String, String>>,
    now: Instant,
    conversations: ShellDrawerConversations = ShellDrawerConversations(),
    library: ShellDrawerLibrary = ShellDrawerLibrary(),
): ShellNavDrawerState {
    val base = ShellNavDrawerMapping.state(navDrawerInput(agents, conversations, library), now)
    val home = page == ShellDestination.Home
    return base.copy(
        rail = base.rail.copy(homeSelected = home, expanded = railExpanded),
        panel = base.panel.copy(
            mode = workPlayMode,
            home = home,
            selectedSection = page.lensSection,
            settingsSelected = page is ShellDestination.Settings,
        ),
    )
}

/** Where the drawer's controls go; [afterNavigate] closes a modal drawer. */
internal fun ShellWorkspaceNavigator.navDrawerActions(afterNavigate: () -> Unit): ShellNavDrawerActions {
    val drawerOwner = state.focusedAgentId
    fun go(destination: ShellDestination) {
        navigate(destination)
        afterNavigate()
    }
    fun newChat() {
        openNewChat(state.focusedAgentId)
        afterNavigate()
    }
    return ShellNavDrawerActions(
        rail = ShellAgentRailActions(
            onAgentSelected = { agentId ->
                openAgent(AgentId(agentId))
                afterNavigate()
            },
            onHome = { go(ShellDestination.Home) },
            onNewSession = ::newChat,
            onAgentSettings = { agentId -> go(ShellDestination.AgentEditor(agentId)) },
        ),
        panel = ShellAgentPanelActions(
            onOpenSection = { section -> go(section.toShellDestination(state.focusedAgentId?.value)) },
            onOpenSettings = { go(ShellDestination.Settings()) },
            onNewChat = ::newChat,
            onEditAgent = { state.focusedAgentId?.let { go(ShellDestination.AgentEditor(it.value)) } },
            onConversationSelected = { id ->
                if (drawerOwner != null) openConversation(ConversationId(id), drawerOwner) else openConversation(ConversationId(id))
                afterNavigate()
            },
        ),
    )
}

/** The chat's conversations as the drawer lists them: the focused agent's, under the archive filter, with pins and forks. */
data class ShellDrawerConversations(
    val conversations: List<Conversation> = emptyList(),
    val archiveFilter: ShellArchiveFilter = ShellArchiveFilter.Active,
    val pinnedIds: Set<String> = emptySet(),
    /** Each branch's parent in the catalog session tree (a divergence's with its provenance). */
    val parentIds: Map<String, ConversationParent> = emptyMap(),
    /** Settled conversations (listed last) and each conversation's marker. */
    val settledIds: Set<String> = emptySet(),
    val markers: Map<String, String> = emptyMap(),
)

/** What else the rail and panel show: mascot identities, the Chat options, the canvas library and the agents pinned to Home. */
data class ShellDrawerLibrary(
    /** Mascot identities by agent id (the rail's orbs and the panel's hero). */
    val identities: Map<String, MascotIdentity> = emptyMap(),
    /** The Chat options dialog's state; null leaves it out of the agent menu. */
    val chatOptions: ShellChatOptionsState? = null,
    val canvases: List<CanvasDocument> = emptyList(),
    val archivedCanvasIds: Set<CanvasId> = emptySet(),
    val pinnedAgentIds: Set<String> = emptySet(),
    /** Each agent's latest activity (its newest conversation or run); the rail lists the most recent first. */
    val agentLastActiveAt: Map<String, Instant> = emptyMap(),
)
