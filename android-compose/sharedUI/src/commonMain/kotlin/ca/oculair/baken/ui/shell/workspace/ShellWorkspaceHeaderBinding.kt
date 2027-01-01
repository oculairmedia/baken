package ca.oculair.baken.ui.shell.workspace

import androidx.compose.runtime.Composable
import ca.oculair.baken.data.desktopshell.ShellLayoutEvent
import ca.oculair.baken.data.home.HomePageActions
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.shell.ShellDestination
import ca.oculair.baken.data.shell.ShellWorkspaceNavigator
import ca.oculair.baken.data.shell.pinConversationTab
import ca.oculair.baken.data.shell.reorderConversationTab
import ca.oculair.baken.data.shell.toShellDestination
import ca.oculair.baken.data.shell.unpinConversationTab
import ca.oculair.baken.ui.components.tabs.LettaTab
import ca.oculair.baken.ui.components.tabs.LettaTabStripActions
import ca.oculair.baken.ui.shell.header.ShellSearchContext
import ca.oculair.baken.ui.shell.header.UnifiedSearchSources
import ca.oculair.baken.ui.shell.header.rememberShellSearchSlot

/** What the header's search looks through, and Home's own search while Home shows. */
class ShellWorkspaceSearch(
    val home: HomePageActions?,
    val sources: UnifiedSearchSources,
)

/**
 * What a host whose navigation is the shared [ShellWorkspaceNavigator] gives the header: the
 * sidebar's [layout], the header [search], and how an open tab is titled ([tabFor] a conversation
 * id; null keeps the tab with a generic title until the conversation is known).
 */
class ShellWorkspaceHeaderBinding(
    val navigator: ShellWorkspaceNavigator,
    val layout: ShellLayoutController,
    val search: ShellWorkspaceSearch,
    val tabFor: (String) -> LettaTab?,
)

/** The workspace header over the shared navigator: sidebar toggle and overflow, search, and the tab strip. */
@Composable
fun rememberShellWorkspaceHeader(binding: ShellWorkspaceHeaderBinding): ShellWorkspaceHeaderState {
    val navigator = binding.navigator
    val state = navigator.state
    val layout = binding.layout
    return ShellWorkspaceHeaderState(
        sidebar = ShellSidebarControl(
            collapsed = !layout.state.isSidebarVisible,
            onToggle = { layout.dispatch(ShellLayoutEvent.ToggleSidebar) },
            overflow = navigator.sidebarOverflow(),
        ),
        search = rememberShellSearchSlot(
            home = binding.search.home,
            context = ShellSearchContext(onHome = state.page == ShellDestination.Home, inChat = state.page is ShellDestination.Chat),
            sources = bindWindowSearch(binding.search.sources, navigator),
            onOpen = { hit -> navigator.openSearchHit(hit) },
        ),
        tabs = ShellConversationTabs(
            tabs = state.tabs.openConversationIds.map { id ->
                (binding.tabFor(id) ?: LettaTab(id, "Chat")).copy(isTransient = id == state.tabs.transientConversationId)
            },
            activeKey = state.currentFocus.conversationId?.value,
            actions = navigator.tabStripActions(),
        ),
    )
}

/** The collapsed sidebar's overflow over the shared navigator: a new chat, the agent's sections, Settings. */
private fun ShellWorkspaceNavigator.sidebarOverflow(): ShellSidebarOverflow = ShellSidebarOverflow(
    mode = state.workPlayMode,
    onNewChat = { openNewChat(state.focusedAgentId) },
    onDestination = { section -> navigate(section.toShellDestination(state.focusedAgentId?.value)) },
    onSettings = { navigate(ShellDestination.Settings()) },
)

/** The tab strip's verbs; its browser-style "+" is a new chat with the focused agent. */
fun ShellWorkspaceNavigator.tabStripActions(): LettaTabStripActions = LettaTabStripActions(
    onSelect = { openConversation(ConversationId(it)) },
    onClose = { closeConversationTab(ConversationId(it)) },
    onReorder = { id, index -> reorderConversationTab(ConversationId(id), index) },
    onPin = { pinConversationTab(ConversationId(it)) },
    onUnpin = { unpinConversationTab(ConversationId(it)) },
    onNew = { openNewChat(state.focusedAgentId) },
)
