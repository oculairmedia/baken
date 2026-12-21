package ca.oculair.baken.desktop

import ca.oculair.baken.util.runCatchingCancellable

import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.vector.ImageVector
import ca.oculair.baken.data.canvas.CanvasDocument
import ca.oculair.baken.data.catalog.lineage.ConversationParent
import ca.oculair.baken.data.canvas.CanvasLibrary
import ca.oculair.baken.data.chat.runtime.ConversationDeleteBehavior
import ca.oculair.baken.data.chat.runtime.ConversationSummary
import ca.oculair.baken.data.chat.runtime.ConversationSummaryUpdate
import ca.oculair.baken.data.lens.LensDestination
import ca.oculair.baken.data.lens.WorkPlayLens
import ca.oculair.baken.data.lens.WorkPlayMode
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.shell.ShellWorkspaceState
import ca.oculair.baken.desktop.canvas.toCanvasArchiveFilter
import ca.oculair.baken.desktop.chat.ConversationArchiveFilter
import ca.oculair.baken.data.chat.conversations.ConversationOrigin
import ca.oculair.baken.desktop.chat.DesktopChatController
import ca.oculair.baken.desktop.chat.DesktopConversationMarks
import ca.oculair.baken.desktop.chat.DesktopTranscriptExport
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelActions
import ca.oculair.baken.ui.shell.sidebar.ShellAgentPanelState
import ca.oculair.baken.ui.shell.sidebar.ShellArchiveFilter
import ca.oculair.baken.ui.shell.sidebar.ShellChatOptionsActions
import ca.oculair.baken.ui.shell.sidebar.ShellChatOptionsState
import ca.oculair.baken.ui.shell.sidebar.ShellConversationMarkActions
import ca.oculair.baken.ui.shell.sidebar.ShellConversationMarks
import ca.oculair.baken.ui.shell.sidebar.ShellPanelAgent
import ca.oculair.baken.ui.shell.sidebar.ShellSidebarInput
import ca.oculair.baken.ui.shell.sidebar.ShellSidebarMapping
import ca.oculair.baken.ui.shell.sidebar.closeIfShowing
import ca.oculair.baken.ui.shell.sidebar.shellSectionIcon
import ca.oculair.baken.ui.window.DesktopFileDialogs
import ca.oculair.baken.ui.window.desktop.saveMarkdownTranscript
import kotlin.time.Clock


/**
 * letta-mobile-ckmub.3.10 (hard cut S7): the desktop's binding of the shared agent panel. The panel,
 * its rows and its dialogs are sharedUI ([ca.oculair.baken.ui.shell.sidebar.ShellAgentPanel]); this
 * only maps the window's state to [ShellSidebarInput] and the panel's asks to the controllers.
 */
internal data class DesktopSidebarMarks(
    val deletingIds: Set<String> = emptySet(),
    val pinnedIds: Set<String> = emptySet(),
    /** Each branch's parent, from the host's catalog session tree (catalog-v1 §6.4): "Forked from …" and divergences. */
    val parentIds: Map<String, ConversationParent> = emptyMap(),
    val settledIds: Set<String> = emptySet(),
    val markers: Map<String, String> = emptyMap(),
)

/** The window's sidebar inputs: what the shell frame does not already hold. */
internal data class DesktopSidebarInputs(
    val marks: DesktopSidebarMarks,
    val canvases: List<CanvasDocument>,
    val archivedCanvasIds: Set<CanvasId>,
    val activeCanvasId: CanvasId?,
    val chatOptions: ShellChatOptionsState?,
)

/** The shared panel's state for the window: the focused agent, its page, its stack's chats and every canvas. */
internal fun desktopSidebarPanelState(
    navigator: ShellWorkspaceState,
    frame: DesktopShellFrame,
    inputs: DesktopSidebarInputs,
): ShellAgentPanelState {
    val focus = frame.focus
    val destination = navigator.selectedDestination
    val mode = navigator.workPlayMode
    val archiveFilter = frame.lists.archiveFilter
    val input = desktopPanelPage(destination, mode).copy(
        agent = ShellPanelAgent(
            name = focus.selectedAgentName,
            orbIndex = focus.selectedAgentOrbIndex,
            agentId = focus.selectedAgentId,
            identity = focus.selectedAgentId?.let { focus.identityByAgentId[it] },
        ),
        archiveFilter = archiveFilter.toShellArchiveFilter(),
        conversations = frame.lists.agentConversations,
        archivedConversations = frame.lists.archivedAgentConversations,
        marks = ShellConversationMarks(
            selectedId = desktopOpenConversation(destination, navigator.selectedConversationId?.value),
            thinkingId = frame.activity.thinkingConversationId,
            deletingIds = inputs.marks.deletingIds,
            pinnedIds = inputs.marks.pinnedIds,
            parentIds = inputs.marks.parentIds,
            settledIds = inputs.marks.settledIds,
            markers = inputs.marks.markers,
        ),
        chatOptions = inputs.chatOptions,
        // The sidebar's Active / Archived / All applies to canvases as to chats.
        canvases = CanvasLibrary.filter(inputs.canvases, inputs.archivedCanvasIds, archiveFilter.toCanvasArchiveFilter()),
        activeCanvasId = inputs.activeCanvasId,
        archivedCanvasIds = inputs.archivedCanvasIds,
    )
    return ShellSidebarMapping.panelState(input, Clock.System.now())
}

/** Which page the panel marks for the open [destination]: Home, a section, or Settings. */
internal fun desktopPanelPage(destination: DesktopDestination, mode: WorkPlayMode): ShellSidebarInput = ShellSidebarInput(
    agent = ShellPanelAgent(name = ""),
    mode = mode,
    home = destination == DesktopDestination.Home,
    selectedSection = WorkPlayLens.navDestinations(mode).firstOrNull { lensNavTarget(mode, it).first == destination },
    settingsSelected = destination == DesktopDestination.Settings,
)

/** A conversation reads as open only while the conversation page shows. */
internal fun desktopOpenConversation(destination: DesktopDestination, selectedId: String?): String? =
    selectedId.takeIf { destination == DesktopDestination.Conversations }

/** What the shared panel's asks do on the desktop. */
internal fun desktopSidebarActions(
    context: DesktopShellContext,
    frame: androidx.compose.runtime.State<DesktopShellFrame>,
    deleteBehavior: ConversationDeleteBehavior,
    chatOptions: ShellChatOptionsActions,
): ShellAgentPanelActions {
    val chatController = context.core.chatController
    val management = chatController.conversationManagement
    val navigator = context.navigator
    val canvasShell = context.core.canvasShell
    return ShellAgentPanelActions(
        onOpenSection = { navigator.navigate(lensNavTarget(navigator.workPlayMode, it).first) },
        onOpenSettings = { navigator.navigate(DesktopDestination.Settings) },
        onNewChat = { context.openNewChatForFocusedAgent(frame.value.focus) },
        onEditAgent = { navigator.editAgentId = frame.value.focus.selectedAgentId?.let(::AgentId) },
        onArchiveFilterChange = { chatController.setArchiveFilter(it.toConversationArchiveFilter()) },
        onConversationSelected = { context.router.openConversation(ConversationId(it)) },
        onArchiveConversation = { id, archived -> chatController.conversationManagement.setArchived(ConversationId(id), archived) },
        onDeleteConversation = chatController::deleteConversation,
        deleteBehavior = deleteBehavior,
        onRenameConversation = { id, title ->
            management.rename(ConversationSummaryUpdate(ConversationId(id), ConversationSummary(title)))
        },
        onPinConversation = { id, pinned -> management.setPinned(ConversationId(id), pinned) },
        onForkConversation = management.takeIf { it.supportsBranching }?.let { branching ->
            { id, name ->
                val origin = ConversationOrigin(ConversationId(id), frame.value.focus.selectedAgentId?.let(::AgentId))
                branching.branches.forkConversation(origin, name)
            }
        },
        onOpenCanvas = { context.openCanvas(it) },
        onOpenCanvasInPane = canvasShell::open,
        onArchiveCanvas = canvasShell.library::setArchived,
        onNewCanvas = { canvasShell.createNew(frame.value.focus.selectedAgentId) },
        onCanvasMounted = canvasShell::closeIfShowing,
        conversationMarks = chatController.conversationMarks.rowActions(),
        chatOptions = chatOptions,
    )
}

/** Settle and marker for the sidebar's rows; null when this desktop keeps no marks. */
internal fun DesktopConversationMarks.rowActions(): ShellConversationMarkActions? =
    if (!enabled) null else ShellConversationMarkActions(onSettle = ::setSettled, onSetMarker = ::setMarker, markerChoices = markerChoices)

/** What the Chat options dialog changes on the desktop. */
internal fun DesktopShellContext.desktopChatOptionsActions(
    dialogs: DesktopFileDialogs, setFontScale: (Float) -> Unit,
): ShellChatOptionsActions {
    val controller = core.chatController
    val marks = controller.conversationMarks
    return ShellChatOptionsActions(
        onDisplayChange = marks::setDisplayOptions,
        onTextSizeChange = { size -> setFontScale(size.fontScale) },
        onAutoPinNewChatsChange = marks::setAutoPinNewChats,
        onDownloadTranscript = { core.chatScope.launch { downloadTranscript(controller, dialogs) } },
    )
}

private suspend fun downloadTranscript(controller: DesktopChatController, dialogs: DesktopFileDialogs) {
    val options = controller.conversationMarks.displayOptions.value
    val transcript = DesktopTranscriptExport.transcriptOf(controller.state.value, options) ?: return
    runCatchingCancellable { dialogs.saveMarkdownTranscript(transcript.fileName, transcript.markdown) }
        .onFailure { controller.conversationManagement.reportError("Couldn't save the transcript: ${it.message ?: it::class.simpleName}") }
}

internal fun ConversationArchiveFilter.toShellArchiveFilter(): ShellArchiveFilter = when (this) {
    ConversationArchiveFilter.Active -> ShellArchiveFilter.Active
    ConversationArchiveFilter.Archived -> ShellArchiveFilter.Archived
    ConversationArchiveFilter.All -> ShellArchiveFilter.All
}

internal fun ShellArchiveFilter.toConversationArchiveFilter(): ConversationArchiveFilter = when (this) {
    ShellArchiveFilter.Active -> ConversationArchiveFilter.Active
    ShellArchiveFilter.Archived -> ConversationArchiveFilter.Archived
    ShellArchiveFilter.All -> ConversationArchiveFilter.All
}

/** Maps a lens nav item to its concrete desktop destination + icon for the mode. */
internal fun lensNavTarget(
    mode: WorkPlayMode,
    destination: LensDestination,
): Pair<DesktopDestination, ImageVector> = when (destination) {
    LensDestination.Memory -> DesktopDestination.Memory
    LensDestination.Schedules -> DesktopDestination.Schedules
    LensDestination.Channels -> DesktopDestination.Channels
    LensDestination.Skills -> DesktopDestination.Agents
    LensDestination.Conversations -> DesktopDestination.Conversations
} to shellSectionIcon(mode, destination)
