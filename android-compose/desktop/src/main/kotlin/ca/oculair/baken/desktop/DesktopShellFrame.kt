package ca.oculair.baken.desktop

import ca.oculair.baken.desktop.chat.desktopSubagentViewSessions
import ca.oculair.baken.desktop.chat.subagentParent
import ca.oculair.baken.ui.chat.subagents.SubagentDualViewBinding
import ca.oculair.baken.ui.chat.subagents.SubagentViewStatuses
import ca.oculair.baken.ui.chat.subagents.rememberSubagentDualView
import ca.oculair.baken.data.session.agentRosterOrEmpty
import ca.oculair.baken.data.backend.SessionRoute
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ca.oculair.baken.avatar.core.model.MascotIdentity
import ca.oculair.baken.data.channel.ChannelsPageState
import ca.oculair.baken.data.composer.Mentionable
import ca.oculair.baken.data.lens.WorkPlayLens
import ca.oculair.baken.data.memory.graph.MemoryPageState
import ca.oculair.baken.data.tools.ToolLibraryState
import ca.oculair.baken.desktop.workspace.rememberDesktopFileMentions
import ca.oculair.baken.data.model.Agent
import ca.oculair.baken.data.model.SubagentEntry
import ca.oculair.baken.data.model.SubagentStatus
import ca.oculair.baken.data.presence.presenceByAgent
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.desktop.chat.ConversationArchiveFilter
import ca.oculair.baken.desktop.chat.DesktopChatSurfaceState
import ca.oculair.baken.desktop.chat.projectWorkspace
import ca.oculair.baken.desktop.chat.DesktopConversationSummary
import ca.oculair.baken.data.chat.runtime.ChatConnectionState
import ca.oculair.baken.desktop.home.toFleetConversation
import ca.oculair.baken.data.schedules.ScheduleLibraryState
import ca.oculair.baken.ui.mascot.LocalMascotRegistry
import ca.oculair.baken.ui.mascot.resolveMascotIdentities
import ca.oculair.baken.ui.shell.pages.ShellHomeConnection
import ca.oculair.baken.ui.shell.pages.ShellHomeFleet
import ca.oculair.baken.ui.shell.pages.ShellHomeFleetEffect
import ca.oculair.baken.ui.shell.pages.ShellHomeHost
import ca.oculair.baken.ui.shell.pages.ShellLibraryControllers
import ca.oculair.baken.ui.shell.pages.home.HomeConnectionState
import ca.oculair.baken.ui.shell.pages.home.HomePageOptions
import ca.oculair.baken.ui.shell.rail.ShellRailActivity

/** The agent the shell is focused on, and every agent's name and identity around it. */
internal data class DesktopAgentFocus(
    val rosterAgents: List<Agent>,
    /** Same-named agents are stacked in the rail (see [buildRailAgents]). */
    val railAgents: List<Pair<String, String>>,
    val railActivityByAgentId: Map<String, ShellRailActivity>,
    val selectedAgentId: String?,
    val selectedAgentName: String,
    val selectedAgentOrbIndex: Int,
    val identityByAgentId: Map<String, MascotIdentity>,
    /** The gradient orbs (until the rollout's P3 replaces them) keep taking a slot index. */
    val avatarStyleByAgentId: Map<String, Int>,
)

/** Who is working right now: thinking, streaming, or running as a subagent. */
internal data class DesktopShellActivity(
    val thinkingConversationId: String?,
    val thinkingAgentId: String?,
    val isThinkingSelected: Boolean,
    /** A reply is streaming for the selected conversation; outlives "thinking". */
    val isStreamingReplySelected: Boolean,
    val runningAgentIds: Set<String>,
)

/** The library controllers' current states, behind the sidebar destinations. */
internal data class DesktopLibraryStates(
    val memory: MemoryPageState,
    val schedules: ScheduleLibraryState,
    val channels: ChannelsPageState,
    val tools: ToolLibraryState,
)

/** The lists the sidebar, composer, palette and pickers draw from. */
internal data class DesktopShellLists(
    val activeSubagents: List<SubagentEntry>,
    val archiveFilter: ConversationArchiveFilter,
    /** Every conversation across the selected stack, newest first (see [filterStackConversations]). */
    val agentConversations: List<DesktopConversationSummary>,
    /** letta-mobile-zxk2n.5: the stack's archived conversations, whatever the filter (Archived chats dialog). */
    val archivedAgentConversations: List<DesktopConversationSummary> = emptyList(),
    val mentionables: List<Mentionable>,
    val search: UnifiedSearchSources,
    val subagentsWithHistory: List<SubagentEntry>,
)

/** letta-mobile-bglj6.1.10: the state the shell derives on each composition, for its pieces to draw. */
internal data class DesktopShellFrame(
    val chatState: DesktopChatSurfaceState,
    val focus: DesktopAgentFocus,
    val activity: DesktopShellActivity,
    val libraries: DesktopLibraryStates,
    val lists: DesktopShellLists,
    /** letta-mobile-ulcg6.1: the selected conversation's subagent dual view. */
    val subagentViews: SubagentDualViewBinding? = null,
)

@Composable
internal fun rememberDesktopShellFrame(context: DesktopShellContext, chatState: DesktopChatSurfaceState): DesktopShellFrame {
    val surface = chatState.projectWorkspace(context.navigator, context.core.chatController.isTargetCurrent())
    val focus = rememberDesktopAgentFocus(context, surface)
    val activity = rememberDesktopShellActivity(context, surface)
    val libraries = collectLibraryStates(context.panels.libraries)
    val lists = rememberDesktopShellLists(context, surface, focus, libraries.memory)
    return DesktopShellFrame(
        chatState = surface,
        focus = focus,
        activity = activity,
        libraries = libraries,
        lists = lists,
        subagentViews = rememberSubagentDualView(
            surface.subagentParent,
            desktopSubagentViewSessions(context.core.chatController),
            statuses = SubagentViewStatuses { lists.subagentsWithHistory },
        ),
    )
}

@Composable
private fun rememberDesktopAgentFocus(context: DesktopShellContext, chatState: DesktopChatSurfaceState): DesktopAgentFocus {
    val sessionGraph = context.core.sessionGraph.value
    // letta-mobile-by4vm.13: a session with no agents (no backend configured) shows an empty rail.
    val rosterAgents by remember(sessionGraph) { sessionGraph.agentRosterOrEmpty() }.collectAsState()
    LaunchedEffect(sessionGraph, chatState.connectionState) {
        if (!sessionGraph.capabilities.supports(SessionRoute.AGENTS)) return@LaunchedEffect
        runCatching {
            sessionGraph.agentRepository.refreshAgentsIfStale(
                maxAgeMs = DESKTOP_AGENT_NAME_REFRESH_MAX_AGE_MS,
            )
        }
    }
    val conversations = chatState.conversations
    val railAgents = remember(conversations, rosterAgents) { buildRailAgents(conversations, rosterAgents) }
    val selectedAgentId = context.navigator.currentFocus.agentId?.value
    // letta-mobile-ca0qw: the focused agent is the only one whose own conversations are listed; never the roster.
    val chatController = context.core.chatController
    LaunchedEffect(chatController, selectedAgentId, chatState.connectionState) { selectedAgentId?.let(chatController::focusAgent) }
    // Session overrides win over the cached/backend value so a just-saved icon shows instantly.
    // Every rail and roster agent's identity (metadata, then this machine's cache, else seeded),
    // re-derived on each roster reload so a freshly-saved icon shows on the orbs.
    val store = context.core.bootstrap.secureSettingsStore
    val identityByAgentId = remember(railAgents, rosterAgents) {
        resolveMascotIdentities(railAgents.map { it.first }, rosterAgents, store)
    } + context.avatarOverrides.value
    val avatarStyleByAgentId = identityByAgentId.mapValues { it.value.legacyOrbIndex() }
    // Every AgentOrb in the app reads identities from the registry; keep it current.
    val mascotRegistry = LocalMascotRegistry.current
    SideEffect { mascotRegistry.update(identityByAgentId) }
    return DesktopAgentFocus(
        rosterAgents = rosterAgents,
        railAgents = railAgents,
        railActivityByAgentId = rememberRailActivityByAgentId(conversations),
        selectedAgentId = selectedAgentId,
        selectedAgentName = selectedAgentName(railAgents, selectedAgentId, chatState),
        selectedAgentOrbIndex = avatarStyleByAgentId[selectedAgentId]
            ?: railAgents.indexOfFirst { it.first == selectedAgentId }.coerceAtLeast(0),
        identityByAgentId = identityByAgentId,
        avatarStyleByAgentId = avatarStyleByAgentId,
    )
}

private fun selectedAgentName(
    railAgents: List<Pair<String, String>>,
    selectedAgentId: String?,
    chatState: DesktopChatSurfaceState,
): String {
    val railName = railAgents.firstOrNull { it.first == selectedAgentId }?.second
    return railName ?: chatState.selectedConversation?.agentName ?: ca.oculair.baken.data.model.DisplayNames.PRODUCT
}

@Composable
private fun rememberDesktopShellActivity(context: DesktopShellContext, chatState: DesktopChatSurfaceState): DesktopShellActivity {
    val chatController = context.core.chatController
    val activeSubagents = context.core.chatController.perfSubagents.collectAsState().value
        .ifEmpty { context.panels.subagents.activeSubagents.value }
    // A conversation is "thinking" from the moment a prompt is sent until the
    // agent's reply starts landing (tracked by the controller - `isSending`
    // alone clears too early, while the reply streams over a separate channel).
    val thinkingConversationId by chatController.thinkingConversationId.collectAsState()
    // Reply is actively streaming for the selected conversation - outlives
    // "thinking" (which clears at the first token), so it gates the streamed-
    // text smoother in the message list. Derived by the shared
    // ChatStreamingPresencePolicy (the same rules Android uses).
    val replyPresence by chatController.replyPresence.collectAsState()
    // Presence -> the mascots' directors, read from the window's run registry exactly as Android's
    // ProvideMascotShell reads the app-wide one: the phase the turn is actually in, attributed to
    // the conversation it happened in (letta-mobile-8a3bz, -s4krx).
    val runs by chatController.runs.collectAsState()
    // letta-mobile-iczm7 / te3n1.1: subagents reach the run registry through the shared publisher
    // (DELEGATING, dreaming), the same path Android's chat takes.
    LaunchedEffect(chatController, activeSubagents) { chatController.publishSubagents(activeSubagents) }
    val mascotPresence = remember(runs) { runs.presenceByAgent() }
    val mascotRegistry = LocalMascotRegistry.current
    SideEffect { mascotRegistry.updatePresence(mascotPresence) }
    val thinkingAgentId = thinkingConversationId?.let { tid ->
        chatState.conversations.firstOrNull { it.id == tid }?.agentId
    }
    val streamingAgentId = if (replyPresence.isStreaming) {
        chatState.conversations.firstOrNull { it.id == chatState.selectedConversationId }?.agentId
    } else {
        null
    }
    val runningAgentIds = remember(thinkingAgentId, streamingAgentId, activeSubagents) {
        runningAgentIds(listOfNotNull(thinkingAgentId, streamingAgentId), activeSubagents)
    }
    return DesktopShellActivity(
        thinkingConversationId = thinkingConversationId,
        thinkingAgentId = thinkingAgentId,
        isThinkingSelected = thinkingConversationId != null &&
            thinkingConversationId == chatState.selectedConversationId,
        isStreamingReplySelected = replyPresence.isStreaming &&
            chatState.selectedConversationId == chatController.state.value.selectedConversationId,
        runningAgentIds = runningAgentIds,
    )
}

/** [foreground] agents (thinking, streaming), then every running subagent. */
private fun runningAgentIds(foreground: List<String>, activeSubagents: List<SubagentEntry>): Set<String> {
    return buildSet {
        addAll(foreground)
        activeSubagents
            .filter { it.status == SubagentStatus.RUNNING }
            .forEach { entry -> entry.subagentAgentId?.let(::add) }
    }
}

@Composable
private fun collectLibraryStates(libraries: ShellLibraryControllers): DesktopLibraryStates {
    val memory by libraries.memory.state.collectAsState()
    val schedules by libraries.schedules.state.collectAsState()
    val channels by libraries.channels.state.collectAsState()
    val tools by libraries.tools.state.collectAsState()
    return DesktopLibraryStates(memory = memory, schedules = schedules, channels = channels, tools = tools)
}

@Composable
private fun rememberDesktopShellLists(
    context: DesktopShellContext,
    chatState: DesktopChatSurfaceState,
    focus: DesktopAgentFocus,
    memoryState: MemoryPageState,
): DesktopShellLists {
    val chatController = context.core.chatController
    val activeSubagents = context.core.chatController.perfSubagents.collectAsState().value
        .ifEmpty { context.panels.subagents.activeSubagents.value }
    val archiveFilter by chatController.archiveFilter.collectAsState()
    val conversations = chatState.conversations
    val selectedConversationId = chatState.selectedConversationId
    val workingDirectory = chatController.workingDirectory.current.collectAsState().value?.path
    // letta-mobile-bzvro.26: `@` file suggestions from the conversation's workspace.
    val fileMentions = rememberDesktopFileMentions(context.core.chatScope, chatState.composerText, workingDirectory)
    // For a "Letta Code" subagent stack this is its same-PROVENANCE spawns (grouped by
    // authoritative parent identity via the shared model, so unrelated same-name agents are NOT
    // merged); for a normal agent it is its display-name convs, unchanged.
    val subagentsWithHistory = activeSubagents.takeIf { context.core.chatController.perfSubagents.value.isNotEmpty() }
        ?: context.panels.subagents.subagentsWithHistory.value
    val stack = FilterStackConversationsParams(
        conversations = conversations,
        activeSubagents = subagentsWithHistory,
        selectedAgentName = focus.selectedAgentName,
        selectedAgentId = focus.selectedAgentId,
        selectedConversationId = selectedConversationId,
        archiveFilter = archiveFilter,
    )
    val agentConversations = remember(stack) { filterStackConversations(stack) }
    val archivedAgentConversations = remember(stack.copy(archiveFilter = ConversationArchiveFilter.Archived)) {
        filterStackConversations(stack.copy(archiveFilter = ConversationArchiveFilter.Archived))
    }
    return DesktopShellLists(
        activeSubagents = activeSubagents,
        archiveFilter = archiveFilter,
        agentConversations = agentConversations,
        archivedAgentConversations = archivedAgentConversations,
        mentionables = remember(focus.railAgents, focus.selectedAgentId, memoryState, fileMentions) {
            buildMentionables(BuildMentionablesParams(focus.railAgents, memoryState.parity, focus.selectedAgentId)) + fileMentions
        },
        // The window's one unified search: the header, the command palette and the quick-query bar.
        search = rememberDesktopSearchSources(context, conversations, focus),
        subagentsWithHistory = subagentsWithHistory,
    )
}

/**
 * Home's host side (letta-mobile-ckmub.17.5). The fleet is folded from state the shell already holds
 * (conversations + roster + who is mid-run) and handed to the shared controller; Home waits behind the
 * connection hero until the backend is there. The rest of the page is the shared binding's.
 */
@Composable
internal fun rememberDesktopHomeHost(context: DesktopShellContext, frame: DesktopShellFrame): ShellHomeHost {
    val focus = frame.focus
    val conversations = frame.chatState.conversations
    val fleetConversations = remember(conversations) { conversations.map { it.toFleetConversation() } }
    ShellHomeFleetEffect(
        context.panels.libraries.home,
        ShellHomeFleet(
            conversations = fleetConversations,
            roster = focus.rosterAgents,
            runningAgentIds = frame.activity.runningAgentIds,
            // Broken backend pagination truncates the roster; counts then read as "N+" lower bounds.
            rosterTruncated = context.core.iroh.agentDirectory?.lastAgentListTruncated == true,
        ),
    )
    val homeOrbIndexes = remember(focus.railAgents, focus.avatarStyleByAgentId) {
        focus.railAgents.mapIndexed { index, (id, _) -> id to (focus.avatarStyleByAgentId[id] ?: index) }
            .toMap()
    }
    return ShellHomeHost(
        options = HomePageOptions(
            // The header's search field searches Home while it shows (letta-mobile-xuhmy).
            showSearch = false,
            orbIndexByAgentId = homeOrbIndexes,
            composerPlaceholder = WorkPlayLens.composerPlaceholder(context.navigator.workPlayMode, focus.selectedAgentName),
        ),
        connection = frame.chatState.homeConnection(context.core.chatController::retryConnection),
        onA2uiAction = context.onA2uiAction,
    )
}

/** The connection hero while the backend is not there yet (connecting, unconfigured, offline); null once it is. */
private fun DesktopChatSurfaceState.homeConnection(onRetry: () -> Unit): ShellHomeConnection? =
    if (connectionState in ConnectionPendingStates) {
        ShellHomeConnection(HomeConnectionState(chatScreenStatus, errorMessage, loading = isLoading), onRetry)
    } else {
        null
    }

internal fun DesktopChatSurfaceState.hasBackendConnection(): Boolean =
    connectionState !in ConnectionPendingStates && connectionState != ChatConnectionState.Demo

private val ConnectionPendingStates = setOf(
    ChatConnectionState.Loading,
    ChatConnectionState.ConfigNeeded,
    ChatConnectionState.Offline,
)
