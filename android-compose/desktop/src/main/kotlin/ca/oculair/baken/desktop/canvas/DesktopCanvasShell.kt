package ca.oculair.baken.desktop.canvas

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import ca.oculair.baken.data.canvas.CanvasSession
import ca.oculair.baken.data.canvas.CanvasSessionRegistry
import ca.oculair.baken.ui.canvas.notes.notebookCanvasViewers
import ca.oculair.baken.ui.canvas.plugin.CanvasDocumentViewerRegistry
import ca.oculair.baken.data.canvas.CanvasDocumentStore
import ca.oculair.baken.data.canvas.library.CanvasBoardSessions
import ca.oculair.baken.data.canvas.library.CanvasLibraryController
import ca.oculair.baken.data.model.CanvasId
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.desktop.OpenDesktopCanvasParams
import ca.oculair.baken.desktop.openDesktopCanvasSession
import ca.oculair.baken.ui.canvas.boards.CanvasPageBoard
import ca.oculair.baken.ui.shell.workspace.ShellCanvasOwner
import kotlinx.coroutines.CoroutineScope

/**
 * The shell's canvas wiring in one place: the store, the library the sidebar lists, the canvas open
 * ([activeSession], which every pane reads and changes only through these verbs) and its views.
 */
internal class DesktopCanvasShell(
    val store: CanvasDocumentStore,
    val library: CanvasLibraryController,
    private val scope: CoroutineScope,
    /** The window's live boards, where its mounts register and its canvas_* tools look them up. */
    val sessions: CanvasSessionRegistry = CanvasSessionRegistry(),
    val viewers: CanvasDocumentViewerRegistry = notebookCanvasViewers(DesktopNotebookCanvasStore.notebooks),
    /** One live session per board for the page and every canvas module; the page holds what it opens. */
    val boards: CanvasBoardSessions = CanvasBoardSessions(store, DesktopCanvasHostSync.options, sessions),
) : ca.oculair.baken.ui.shell.sidebar.ShellCanvasPane {
    private val page = CanvasPageBoard(boards)
    val picker = ca.oculair.baken.data.canvas.mount.client.ConversationCanvasPicker(DesktopCanvasMountClient.mounts) // this window's
    override var activeSession: CanvasSession? by page

    override fun open(id: CanvasId) = library.open(id, boards, page::take)

    fun createNew(agentId: String?) = library.createNew(agentId?.let(::AgentId)) { activeSession = it }

    /** The conversation's own canvas, created on first open. */
    fun openForConversation(owner: ShellCanvasOwner) = openDesktopCanvasSession(
        OpenDesktopCanvasParams(
            scope = scope,
            store = store,
            conversationId = owner.conversationId,
            agentId = owner.agentId,
            agentName = owner.agentName,
            onSessionReady = { activeSession = it },
        ),
    )

    override fun close() {
        activeSession = null
    }
}

@Composable
internal fun rememberDesktopCanvasShell(scope: CoroutineScope): DesktopCanvasShell {
    val store = remember { DesktopNotebookCanvasStore.documents }
    val library = rememberDesktopCanvasLibrary(store, scope)
    val shell = remember(store, library, scope) { DesktopCanvasShell(store, library, scope) }
    DesktopCanvasCrashReproHook(shell)
    // Opening, creating or closing a canvas can change what the library lists.
    LaunchedEffect(shell.activeSession) { library.refresh() }
    return shell
}
